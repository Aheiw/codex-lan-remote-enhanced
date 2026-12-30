// node scripts/benchmark-transfer.mjs <Java classpath> <desktop source root> [upload ACK delay ms] [MiB] [download|idle|recovery|cut|concurrent]
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { createHash, X509Certificate } from 'node:crypto';
import { EventEmitter, once } from 'node:events';
import { createReadStream } from 'node:fs';
import { mkdtemp, open, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { promisify } from 'node:util';

const [, , cp, root, delay = '80', size = '32', mode = 'all', downloadTrace] = process.argv;
assert.ok(['all', 'download', 'idle', 'recovery', 'cut', 'concurrent'].includes(mode));
const transfer = mode === 'all';
if (downloadTrace !== undefined) assert.ok(downloadTrace === 'progress-v1' && (transfer || mode === 'download'));
const ackMs = Number(delay), mib = Number(size);
assert.ok(cp && root && Number.isInteger(ackMs) && ackMs >= 0 && ackMs <= 500);
assert.ok(Number.isInteger(mib) && mib > 0 && mib <= 128);
if (mode === 'concurrent') assert.ok(mib >= 8 && mib <= 32, 'Use a single negotiated batch of 8 to 32 MiB');
const load = name => import(pathToFileURL(resolve(root, 'server', name + '.mjs')));
const { createGateway } = await load('gateway');
const { UploadStore } = await load('upload-store');
const run = promisify(execFile);
const dir = await mkdtemp(join(tmpdir(), 'lan-transfer-'));
const hash = data => createHash('sha256').update(data).digest('hex');
let gateway;
try {
  const pfx = join(dir, 'test.p12'), cert = join(dir, 'test.crt');
  const keytool = process.env.CODEX_LAN_TEST_KEYTOOL || 'keytool';
  const flags = ['-alias', 'test', '-keystore', pfx, '-storepass', 'benchmark-only'];
  await run(keytool, ['-genkeypair', ...flags, '-storetype', 'PKCS12', '-keyalg', 'RSA', '-validity', '2',
    '-dname', 'CN=localhost', '-ext', 'SAN=ip:127.0.0.1'], { windowsHide: true });
  await run(keytool, ['-exportcert', ...flags, '-file', cert], { windowsHide: true });
  const pin = hash(new X509Certificate(await readFile(cert)).raw);
  const file = join(dir, 'input.zip'), data = Buffer.alloc(1048576);
  for (let i = 0; i < data.length; i += 4) data.writeUInt32LE(Math.imul(i, 2654435761) >>> 0, i);
  const output = await open(file, 'wx'), source = createHash('sha256');
  try {
    for (let i = 0; i < mib; i++) {
      data.writeUInt32LE(i);
      source.update(data);
      await output.writeFile(data);
    }
  } finally { await output.close(); }
  const digest = source.digest('hex');
  const bridge = new EventEmitter(), uploadStore = new UploadStore(join(dir, 'store'));
  const reference = { id: 'example', path: file, name: 'input.zip' };
  bridge.snapshot = () => [{ id: 'bench', writable: true, turns: [{ timeline: [{ files: [reference] }] }] }];
  const sizes = {};
  let advance, cuts = 0;
  if (mode === 'recovery' || mode === 'cut') {
    const catalog = Array.from({length:300}, (_, i) => ({id:`c${i}`, name:`project-${i}`, updatedAt:1234567890+i}));
    const turns = Array.from({length:5}, (_, i) => {
      const text = Array.from({length:200}, (_, j) => `line ${i}-${j}: ${hash(`${i}/${j}`)}`).join('\n');
      return Object.freeze({id:`t${i}`, status:'completed', agentMessages:[text], timeline:[{type:'message',text}]});
    });
    bridge.catalog = async () => catalog;
    bridge.snapshot = () => [{id:'c0',ready:true,turns}];
    if (mode === 'cut') {
      const prefix = turns.at(-1).agentMessages[0];
      const update = () => {
        const text = prefix + `\nrevision-${cuts}`;
        turns[4] = Object.freeze({id:'t4', status:'inProgress', agentMessages:[text], timeline:[{id:'msg',type:'message',text}]});
      };
      update();
      advance = () => { cuts++; update(); bridge.emit('changed',true); };
    }
  }
  let posts = 0, executions = 0, lost = 0, requests = 0, handshakes = 0, dropped = false;
  let cut = false, queried = false, resumedAt = null;
  const stages = [], downloads = [];
  const concurrent = mode === 'concurrent', commands = [];
  let writing = false, overlap = 0;
  bridge.command = async (_, command) => {
    executions++;
    if (!concurrent) return { text: command.text };
    commands.push(command.op);
    if (writing) overlap++;
    return { op: command.op };
  };
  gateway = createGateway({ tls: { pfx: await readFile(pfx), passphrase: 'benchmark-only' }, bridge, uploadStore,
    devices: [{tokenHash: hash('1'.repeat(64))}] });
  gateway.server.on('secureConnection', () => handshakes++);
  gateway.server.prependListener('request', (req, res) => {
    const {pathname:path, searchParams} = new URL(req.url, 'https://localhost');
    if (path === '/v1/file' && req.method === 'GET') {
      // Server clock only: finish means handed to the transport, not committed on the client.
      const arrived = performance.now(), sample = {}, writeHead = res.writeHead.bind(res);
      res.writeHead = (status, ...args) => {
        sample.status = status;
        sample.headersMs = performance.now() - arrived;
        return writeHead(status, ...args);
      };
      res.once('finish', () => { sample.finishMs = performance.now() - arrived; });
      downloads.push(sample);
    }
    if (mode === 'cut' && path === '/v1/state') {
      const resume = searchParams.has('after'), write = res.write.bind(res);
      let first = true;
      res.write = bytes => {
        if (bytes.length <= 4) return write(bytes);
        if (!first) {
          // The length header advertises a complete frame, but the last half never arrives.
          res.end(bytes.subarray(0, Math.floor(bytes.length / 2)));
          return true;
        }
        first = false;
        (sizes[resume ? 'reconnect' : 'initial'] ??= []).push(bytes.length);
        const ok = write(bytes);
        if (!resume) advance();
        return ok;
      };
    } else if (mode === 'recovery') {
      const streaming = path === '/v1/state';
      const label = streaming ? (searchParams.has('after') ? 'delta' : 'full') : path.split('/').pop();
      const method = streaming ? 'write' : 'end', original = res[method].bind(res);
      res[method] = (bytes,...args) => {
        if (bytes?.length > 4) (sizes[label] ??= []).push(bytes.length);
        return original(bytes,...args);
      };
    }
    if (mode === 'idle') {
      const received = performance.now(), row = {};
      req.once('end', () => row.bodyMs = +(performance.now()-received).toFixed(2));
      res.once('finish', () => row.finishMs = +(performance.now()-received).toFixed(2));
      stages.push(row);
    }
    if (path === '/v1/command' && req.method === 'POST') {
      posts++;
      if (transfer && posts % 2 === 0) res.end = () => { lost++; res.destroy(); };
    }
    if (path !== '/v1/upload/chunk') return;
    if (concurrent && req.method === 'POST') {
      writing = true;
      req.once('end', () => { writing = false; });
    }
    const key = searchParams.get('key');
    if (key === 'benchmark-transfer-01') requests++;
    if (cut && key === 'benchmark-transfer-04' && req.method === 'GET') queried = true;
    if (key === 'benchmark-transfer-04' && req.method === 'POST') {
      const offset = Number(req.headers['upload-offset']);
      if (queried && resumedAt === null) resumedAt = offset;
      if (!cut && offset <= 1048576 && offset + Number(req.headers['content-length']) > 1310720) {
        // Drop the socket at the same logical byte in both protocols. Do not read ahead of the store.
        const iterate = req[Symbol.asyncIterator].bind(req);
        req[Symbol.asyncIterator] = async function* () {
          let pos = offset;
          for await (const block of iterate()) {
            if (pos + block.length >= 1310720) {
              yield block.subarray(0, 1310720 - pos);
              cut = true;
              req.destroy();
              throw new Error('Synthetic transport interruption');
            }
            pos += block.length;
            yield block;
          }
        };
      }
    }
    const end = res.end.bind(res);
    res.end = (...args) => {
      if (key === 'benchmark-transfer-02' && !dropped && req.method === 'POST') { dropped = true; res.destroy(); }
      else if (ackMs) setTimeout(() => end(...args), ackMs);
      else end(...args);
    };
  });
  gateway.server.listen(0, '127.0.0.1');
  await once(gateway.server, 'listening');
  const address = `https://127.0.0.1:${gateway.server.address().port}`;
  const cpu = process.cpuUsage();
  const javaArgs = ['-XX:+UseSerialGC', '-Xms8m', '-Xmx64m', '-cp', cp, 'dev.codexlan.remote.TransferBenchmark', address, pin, file, mode];
  if (downloadTrace) javaArgs.push(downloadTrace);
  const { stdout } = await run('java', javaArgs,
    { windowsHide: true, timeout: 120000 });
  const used = process.cpuUsage(cpu);
  const resources = { cpuMs: (used.user + used.system) / 1000, maxRssKiB: process.resourceUsage().maxRSS };
  assert.equal(executions, transfer ? 12 : mode === 'idle' ? 4 : concurrent ? 3 : 0);
  if (concurrent) {
    assert.deepEqual(commands, ['start','interrupt','approve']);
    assert.equal(requests,2);
  }
  assert.equal(posts, executions);
  assert.equal(lost, transfer ? 6 : 0);
  assert.equal(dropped, transfer);
  const sizeSamples = { ...sizes };
  if (mode === 'cut') {
    assert.equal(cuts, 12);
    assert.equal(handshakes, cuts * 2);
    for (const key of ['initial','reconnect']) {
      assert.equal(sizes[key].length, cuts);
      sizes[key] = sizes[key].slice(3).sort((a,b) => a-b)[4];
    }
  } else if (mode === 'recovery') {
    assert.equal(handshakes, 1 + 12 * 4 + 1);
    for (const key of ['threads','session','full','delta']) {
      assert.equal(sizes[key].length, ['full','session'].includes(key) ? 13 : 12);
      assert.equal(new Set(sizes[key]).size, 1);
      sizes[key] = sizes[key][0];
    }
    assert.ok(sizes.session < sizes.threads && sizes.delta < sizes.full);
  }
  assert.equal(uploadStore.records.size, concurrent ? 1 : !transfer ? 0 : mib > 1 ? 4 : 3);
  if (transfer && mib > 1) assert.equal(resumedAt, 1048576);
  assert.equal(downloads.length, transfer || mode === 'download' ? 2 : 0);
  for (const sample of downloads) {
    assert.ok(sample.status === 200 && sample.finishMs >= sample.headersMs, 'Incomplete download response');
  }
  for (const record of uploadStore.records.values()) {
    const actual = createHash('sha256');
    for await (const chunk of createReadStream(record.path)) actual.update(chunk);
    assert.equal(actual.digest('hex'), digest);
  }
  console.log(JSON.stringify({mode, mib, ackMs, inputSha256: digest, ...resources,
    posts, executions, lost, requests, handshakes, resumedAt,
    downloads, verifiedDownloadBytes: downloads.length * data.length * mib,
    verifiedUploadBytes: uploadStore.records.size * data.length * mib,
    ...(mode === 'idle' ? {stages} : concurrent ? {overlap} : mode === 'recovery' || mode === 'cut' ? {sizes, sizeSamples} : {}),
    ...JSON.parse(stdout), verified: true}));
} finally {
  gateway?.server.closeAllConnections();
  gateway?.server.close();
  await rm(dir, {recursive: true, force: true});
}
