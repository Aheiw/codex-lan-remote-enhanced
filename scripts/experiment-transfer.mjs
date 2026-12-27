// node scripts/experiment-transfer.mjs [--mib 1] [--ack-ms 0] [--rounds 1]
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { EventEmitter, once } from 'node:events';
import { createReadStream, createWriteStream } from 'node:fs';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import http2 from 'node:http2';
import https from 'node:https';
import { isBuiltin } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { setTimeout as delay } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { parseArgs, promisify } from 'node:util';
import { createGateway } from '../server/gateway.mjs';
import { UploadStore } from '../server/upload-store.mjs';
import { BLOCK, changedBlocks, fileBlocks, payloadLength, reconstruct, signatures } from './experiment-transfer-delta.mjs';

const HOST = '127.0.0.1';
const MiB = 1024 * 1024, MAX_BATCH = 32 * MiB;
const cases = [
  { name: 'h1-fixed' }, { name: 'h2-fixed', h2: true },
  { name: 'h1-4m', initial: 4 * MiB }, { name: 'h2-4m', h2: true, initial: 4 * MiB },
  { name: 'h1-adaptive', initial: 4 * MiB, adaptive: true },
  { name: 'h1-delta-sparse', base: 'sparse' }, { name: 'h1-delta-dense', base: 'dense' },
];

export function options(args) {
  const { values } = parseArgs({ args, options: {
    mib: { type: 'string', default: '1' }, 'ack-ms': { type: 'string', default: '0' }, rounds: { type: 'string', default: '1' },
  } });
  function number(key, min, max) {
    const value = values[key];
    if (!/^\d+$/.test(value) || Number(value) < min || Number(value) > max) throw new Error(`--${key}: ${min}..${max}`);
    return Number(value);
  }
  return { mib: number('mib', 1, 64), ackMs: number('ack-ms', 0, 500), rounds: number('rounds', 1, 9) };
}

export function nextBatch(bytes, elapsedMs, cap) {
  // Adjust only after a complete ACK; never change the store's 1 MiB checkpoint size.
  const factor = elapsedMs < 125 ? 2 : elapsedMs > 500 ? 0.5 : 1;
  return Math.min(cap, MAX_BATCH, Math.max(MiB, bytes * factor));
}

async function identity(dir) {
  const keytool = process.env.CODEX_LAN_TEST_KEYTOOL || 'keytool';
  const pfx = join(dir, 'lab.p12'), passphrase = 'synthetic-only';
  const run = (...args) => promisify(execFile)(keytool, [
    '-J-Xms8m', '-J-Xmx32m', '-J-XX:+UseSerialGC', '-keystore', pfx, '-alias', 'lab',
    '-storetype', 'PKCS12', '-storepass', passphrase, ...args,
  ], { windowsHide: true, timeout: 20000 });
  await run('-genkeypair', '-keyalg', 'EC', '-groupname', 'secp256r1', '-validity', '2',
    '-dname', 'CN=localhost', '-ext', `SAN=dns:localhost,ip:${HOST}`);
  const { stdout: ca } = await run('-exportcert', '-rfc');
  return { ca, tls: { pfx: await readFile(pfx), passphrase, minVersion: 'TLSv1.2' } };
}

function* fixture(kind, total) {
  for (let pos = 0; pos < total; pos += BLOCK) {
    const block = Buffer.allocUnsafe(BLOCK);
    for (let i = 0; i < BLOCK; i += 4) block.writeUInt32LE(Math.imul((pos + i) / 4, 2654435761) >>> 0, i);
    if (kind === 'dense' || (kind === 'sparse' && (pos / BLOCK) % 8 === 0)) block[0] ^= 1;
    yield block;
  }
}

async function digest(path) {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(path)) hash.update(chunk);
  return hash.digest('hex');
}

// Only the experimental adapter understands baseHashes and x-lab-map. Authentication,
// writer leases, checkpoints, the final disk hash and publication still use the gateway/store.
export function labStore({ store, total, ackMs }, owner, base) {
  function checkScope(info) {
    if (!info.authorized() || info.session !== owner || info.threadId !== 'lab') {
      throw Object.assign(new Error('Wrong synthetic base scope'), { status: 403 });
    }
  }
  return { async chunk(stream, info) {
    checkScope(info);
    let result;
    const map = stream?.headers?.['x-lab-map'];
    if (map !== undefined) {
      assert.ok(base && info.batch && info.total === total && info.offset >= 0 && info.offset < total && info.offset % MAX_BATCH === 0);
      const length = Math.min(MAX_BATCH, total - info.offset);
      assert.equal(info.length, payloadLength(map, length));
      const full = reconstruct(base, info.offset, length, map, stream);
      result = await store.chunk(full, { ...info, length });
    } else {
      result = await store.chunk(stream, info);
      if (!stream && base) result.baseHashes = await signatures(base, total);
    }
    if (ackMs) await delay(ackMs);
    checkScope(info);
    return result;
  } };
}

// Use the same gateway request handler under both ALPN selections. Its normal HTTPS
// server never binds, and this listener exposes just one synthetic upload path.
async function withTransport(context, scenario, run) {
  const { tls, ca, files } = context;
  const token = randomBytes(32).toString('hex');
  const owner = createHash('sha256').update(token).digest('hex');
  const bridge = new EventEmitter();
  bridge.snapshot = () => [{ id: 'lab', writable: true }];
  const gateway = createGateway({ tls, bridge, devices: [{ tokenHash: owner }],
    uploadStore: labStore(context, owner, files[scenario.base]) });
  const path = '/v1/upload/chunk?threadId=lab&name=fixture.bin&key=synthetic-transfer-01';
  const [handle] = gateway.server.listeners('request');
  const server = http2.createSecureServer({ ...tls, allowHTTP1: true }, (req, res) => {
    if (req.url !== path || !['GET', 'POST'].includes(req.method)) return res.writeHead(404).end();
    return handle(req, res);
  });
  const h2 = scenario.h2 === true;
  const alpn = h2 ? 'h2' : 'http/1.1';
  let handshakes = 0, client;
  server.on('secureConnection', () => handshakes++);
  try {
    server.listen(0, HOST);
    await once(server, 'listening');
    const port = server.address().port;
    const trust = { ca, servername: 'localhost', rejectUnauthorized: true, ALPNProtocols: [alpn] };
    client = h2 ? http2.connect(`https://${HOST}:${port}`, trust)
      : new https.Agent({ ...trust, keepAlive: true, maxSockets: 1 });
    const session = new AbortController();
    if (h2) {
      client.on('error', error => session.abort(error));
      await once(client, 'connect');
    }

    async function request(headers, body) {
      const method = body ? 'POST' : 'GET';
      const signal = AbortSignal.any([session.signal, AbortSignal.timeout(30000)]);
      const req = h2 ? client.request({ ':method': method, ':path': path, ...headers }, { signal })
        : https.request({ hostname: HOST, port, agent: client, path, headers, method, signal });
      const response = once(req, 'response');
      if (body) await Promise.all([pipeline(body, req), response]);
      else if (!h2) req.end();
      const [meta] = await response;
      const socket = h2 ? client.socket : meta.socket;
      assert.equal(socket.authorized, true);
      assert.equal(socket.alpnProtocol, alpn);
      const parts = [];
      let bytes = 0;
      for await (const chunk of h2 ? req : meta) {
        bytes += chunk.length;
        assert.ok(bytes <= 65536);
        parts.push(chunk);
      }
      assert.equal(bytes, Number((h2 ? meta : meta.headers)['content-length']));
      return { status: h2 ? meta[':status'] : meta.statusCode, bytes, value: JSON.parse(Buffer.concat(parts)) };
    }

    // This also warms exactly one verified TLS connection outside every timed sample.
    assert.equal((await request({})).status, 401);
    let requests = 0, replyBytes = 0;
    const result = await run(async (headers, body) => {
      const reply = await request({ ...headers, authorization: `Bearer ${token}` }, body);
      assert.equal(reply.status, 200);
      requests++;
      replyBytes += reply.bytes;
      return reply.value;
    }, owner);
    assert.equal(handshakes, 1);
    return { alpn, requests, handshakes, replyBytes, ...result };
  } finally {
    client?.destroy();
    if (server.listening) await new Promise(resolve => server.close(resolve));
    gateway.server.close();
  }
}

async function measure(context, scenario) {
  const { total, files, sha256, store } = context;
  return withTransport(context, scenario, async (send, owner) => {
    const started = performance.now();
    const status = await send();
    assert.equal(status.done, false);
    assert.equal(status.offset, 0);
    assert.equal(status.batchBytes, MAX_BATCH);
    let changes;
    if (scenario.base) {
      changes = changedBlocks(status.baseHashes, await signatures(files.target, total));
    }
    let batch = scenario.initial ?? status.batchBytes, offset = 0, payloadBytes = 0, mapBytes = 0, receipt;
    const batches = [];
    while (offset < total) {
      const length = Math.min(batch, total - offset);
      const bits = changes?.slice(offset / BLOCK, (offset + length) / BLOCK);
      // If no block matches, use a normal full batch rather than sending a redundant map.
      const map = bits?.includes('0') ? bits : undefined;
      const bytes = map ? payloadLength(map, length) : length;
      const before = performance.now();
      receipt = await send({
        'content-type': 'application/octet-stream', 'content-length': String(bytes),
        'upload-batch': '1', 'upload-offset': String(offset), 'upload-length': String(total), 'upload-sha256': sha256,
        ...(map ? { 'x-lab-map': map } : {}),
      }, fileBlocks(files.target, offset, length, map));
      const elapsed = performance.now() - before;
      offset += length;
      assert.equal(receipt.offset, offset);
      assert.equal(receipt.done, offset === total);
      if (scenario.adaptive) batch = nextBatch(batch, elapsed, status.batchBytes);
      batches.push(length);
      payloadBytes += bytes;
      mapBytes += map?.length ?? 0;
    }
    const ms = +(performance.now() - started).toFixed(3);
    const { baseHashes, ...plain } = status;
    const manifestBytes = baseHashes ? Buffer.byteLength(JSON.stringify(status)) - Buffer.byteLength(JSON.stringify(plain)) : 0;
    const sparse = scenario.base === 'sparse';
    assert.equal(payloadBytes, sparse ? Math.ceil(total / BLOCK / 8) * BLOCK : total);
    assert.equal(mapBytes, sparse ? total / BLOCK : 0);
    assert.equal(receipt.file.size, total);
    assert.equal(store.records.size, 1);
    const [record] = await store.resolve([receipt.file.id], owner, 'lab');
    assert.equal(record.digest, sha256);
    assert.equal(await digest(record.path), sha256);
    assert.equal((await store.discard(record.id, owner, 'lab')).removed, true);
    return { ms, batches, payloadBytes, manifestBytes, mapBytes, verified: true };
  });
}

export function summarize(samples) {
  const results = {};
  for (const name of new Set(samples.map(row => row.name))) {
    const rows = samples.filter(row => row.name === name);
    const median = field => {
      const values = rows.map(row => row[field]).sort((a, b) => a - b);
      const middle = Math.floor(values.length / 2);
      return values.length % 2 ? values[middle] : (values[middle - 1] + values[middle]) / 2;
    };
    results[name] = Object.fromEntries(['ms', 'requests', 'payloadBytes', 'manifestBytes', 'mapBytes', 'replyBytes'].map(k => [k, median(k)]));
  }
  return results;
}

async function experiment(config) {
  const dir = await mkdtemp(join(tmpdir(), 'lan-transfer-lab-'));
  try {
    const total = config.mib * MiB, files = {};
    const credentials = await identity(dir);
    for (const kind of ['target', 'sparse', 'dense']) {
      files[kind] = join(dir, kind);
      await pipeline(fixture(kind, total), createWriteStream(files[kind], { flags: 'wx', mode: 0o600 }));
    }
    const store = new UploadStore(join(dir, 'store'));
    await store.ready;
    const sha256 = await digest(files.target);
    const context = { ...credentials, ...config, total, files, store, sha256 };
    const samples = [];
    for (let round = 1; round <= config.rounds; round++) {
      const order = round % 2 ? cases : [...cases].reverse();
      for (const scenario of order) {
        const row = await measure(context, scenario);
        samples.push({ round, name: scenario.name, ...row });
      }
    }
    return { node: process.version, nghttp2: process.versions.nghttp2, ...config, blockBytes: BLOCK, sha256,
      unmeasured: { webSocket: { client: typeof WebSocket === 'function' }, quic: { builtin: isBuiltin('node:quic') } },
      medians: summarize(samples), samples };
  } finally { await rm(dir, { recursive: true, force: true }); }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  console.log(JSON.stringify(await experiment(options(process.argv.slice(2))), null, 2));
}
