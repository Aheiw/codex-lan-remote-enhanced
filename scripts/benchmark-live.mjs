// node scripts/benchmark-live.mjs [desktop root] [SyncBenchmark classpath | --samples | --frames]. Synthetic events only.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { hash } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { gunzipSync } from 'node:zlib';
import { gatewayPlan, livePlan, percentile, validateLive } from './benchmark-stats.mjs';

const root = process.argv[2] || resolve(import.meta.dirname, '..');
const load = name => import(pathToFileURL(resolve(root, 'server', name + '.mjs')));
const { ModernDesktopClient } = await load('modern-desktop');
const { DesktopBridge } = await load('desktop-bridge');
const { createGateway } = await load('gateway');
const digest = text => hash('sha256', text, 'hex');
const token = '0'.repeat(64);
const id = 'synthetic';

// Replay one decoded synthetic full frame through the real stream encoder. Only
// this standalone mode instruments zlib; ordinary live runs keep their probes.
async function measureFrame(name, payload, initial) {
  const { streamState } = await load('state-stream');
  const { default: zlib } = await import('node:zlib');
  const { syncBuiltinESMExports } = await import('node:module');
  const gzip = zlib.gzipSync, warmups = 100, samples = [];
  const result = { payload };
  let start, compress, pack, write, frame, options;
  const response = Object.assign(new EventEmitter(), {
    writeHead() {}, destroy() {},
    write(bytes) { write = performance.now(); frame = bytes; return true; },
  });
  const stream = streamState(response, () => result, () => true, () => {});
  try {
    zlib.gzipSync = function (raw, config) {
      compress = performance.now();
      const bytes = gzip(raw, config);
      pack = performance.now();
      options = config;
      return bytes;
    };
    syncBuiltinESMExports();
    let cpu;
    for (let i = -warmups; i < 400; i++) {
      if (i === 0) cpu = process.cpuUsage();
      frame = compress = pack = write = undefined;
      start = performance.now();
      stream.send();
      assert.ok(start <= compress && compress <= pack && pack <= write, 'Missing or unordered frame stage');
      assert.ok(frame.equals(initial.bytes), 'Changed frame on fixed input');
      if (i >= 0) samples.push({ prepareMs: compress - start, gzipMs: pack - compress,
        packMs: write - pack, totalMs: write - start });
    }
    const used = process.cpuUsage(cpu);
    console.log(JSON.stringify({ name, warmups, rawBytes: initial.rawBytes, bytes: initial.bytes.length,
      windowBits: options.windowBits ?? zlib.constants.Z_DEFAULT_WINDOWBITS,
      chunkSize: options.chunkSize ?? zlib.constants.Z_DEFAULT_CHUNK,
      rawSha256: digest(JSON.stringify(payload)), frameSha256: digest(initial.bytes),
      cpuMs: (used.user + used.system) / 1000, maxRssKiB: process.resourceUsage().maxRSS,
      heapUsedBytes: process.memoryUsage().heapUsed, samples }));
  } finally {
    zlib.gzipSync = gzip;
    syncBuiltinESMExports();
    stream.stop();
  }
}

// Only in the isolated desktop worker. Keep the original timer handles, arguments
// and callback receiver so cancellation and unref() still follow the gateway.
function tracePublishes(start) {
  const schedule = globalThis.setTimeout, cancel = globalThis.clearTimeout;
  const immediate = globalThis.setImmediate, cancelImmediate = globalThis.clearImmediate;
  const pending = new Map(), events = [];
  let active, ready;
  function observe(fn, delayMs, args, asap) {
    const deferred = fn.name === 'queueReply';
    const kind = deferred || args[0] === true ? 'fast' : delayMs === 0 ? 'urgent' : 'regular';
    // A timer and the immediate it queues share one deadline and one observation.
    const followup = asap && ready;
    const event = followup || { kind, delayMs, scheduledMs: performance.now() - start, ...(asap && { immediate:true }) };
    const loop = !followup && performance.eventLoopUtilization();
    function callback(...values) {
      if (loop) {
        const { idle, active } = performance.eventLoopUtilization(loop);
        event.idleMs = idle;
        event.activeMs = active;
      }
      const at = performance.now() - start;
      pending.delete(timer);
      if (deferred) {
        event.readyMs = at;
        ready = event;
        try { return fn.apply(this, values); }
        finally { ready = undefined; }
      }
      event.callbackMs = at;
      active = event;
      try { return fn.apply(this, values); }
      finally { active = undefined; }
    }
    const timer = asap ? immediate(callback, ...args) : schedule(callback, delayMs, ...args);
    pending.set(timer, event);
    if (!followup) events.push(event);
    return timer;
  }
  globalThis.setTimeout = (fn, ms, ...args) => fn.name === 'publish' || fn.name === 'queueReply'
    ? observe(fn, ms, args, false) : schedule(fn, ms, ...args);
  globalThis.setImmediate = (fn, ...args) => fn.name === 'publish'
    ? observe(fn, 0, args, true) : immediate(fn, ...args);
  function cancelled(timer) {
    const event = pending.get(timer);
    if (event) {
      event.cancelledMs = performance.now() - start;
      pending.delete(timer);
    }
  }
  globalThis.clearTimeout = timer => { cancelled(timer); return cancel(timer); };
  globalThis.clearImmediate = timer => { cancelled(timer); return cancelImmediate(timer); };
  return {
    events,
    write(at) {
      assert.ok(active && active.writeMs === undefined, 'Expected one update per publishing callback');
      active.writeMs = at - start;
    },
    restore() {
      globalThis.setTimeout = schedule;
      globalThis.clearTimeout = cancel;
      globalThis.setImmediate = immediate;
      globalThis.clearImmediate = cancelImmediate;
    },
  };
}

// Observe both unmodified server versions at the same boundaries. Inner hashes
// also serialize JSON; only the outer state envelope begins frame encoding.
function traceFrames(bridge) {
  const snapshot = bridge.snapshot, stringify = JSON.stringify;
  let snapshotAt, encodeAt;
  bridge.snapshot = function (...args) {
    snapshotAt = performance.now();
    return snapshot.apply(this, args);
  };
  JSON.stringify = function (value, ...args) {
    if (snapshotAt !== undefined && value?.sync && Array.isArray(value.threads)) encodeAt = performance.now();
    return stringify(value, ...args);
  };
  return {
    write(frame) {
      frame.snapshotAt = snapshotAt;
      frame.encodeAt = encodeAt;
      snapshotAt = encodeAt = undefined;
      frame.returnAt = performance.now();
    },
    restore() { bridge.snapshot = snapshot; JSON.stringify = stringify; },
  };
}

async function run(name, seed, warmup) {
  const client = new ModernDesktopClient();
  const bridge = new DesktopBridge([{id}], {clientFactory: () => client});
  client.connect = async () => {};
  bridge.hydrate = bridge.refreshTurnMetrics = async () => {};
  await bridge.connect();
  client.states.set(id, {id, canonicalWindow:true, turns:[{turnId:'t',status:'inProgress',items:[
    {type:'userMessage',id:'u',content:[{type:'text',text:'sample'}]},
    {type:'agentMessage',id:'m',status:'inProgress',text:seed},
  ]}],requests:[]});
  bridge.entries.get(id).historyReady = true;
  client.publish(id);
  const {server} = createGateway({bridge, devices:[{tokenHash:digest(token)}]});
  const frames = [], chunks = [], waits = [];
  const stages = process.argv[3] === '--samples' && traceFrames(bridge);
  let trace;
  const response = Object.assign(new EventEmitter(), {
    destroy() { this.destroyed = true; }, writeHead(status) { assert.equal(status, 200); },
    write(bytes) {
      if (bytes.length > 4) {
        const at = performance.now();
        const frame = {at, bytes};
        frames.push(frame);
        trace?.write(at);
        if (stages) stages.write(frame);
      }
      return true;
    },
  });
  try {
    // Drive the production request handler in memory; measure at write(), before any decoding.
    const requested = performance.now();
    server.emit('request', {method:'GET',socket:{server,setTimeout(){}},headers:{authorization:'Bearer '+token},
      url:'/v1/state?delta=1&timelineReplies=1&stream=1&replyPrefixes=2&replyAppend=1'}, response);
    assert.equal(frames.length, 1);
    const decode = frame => {
      assert.equal(frame.bytes.readUInt32BE(), frame.bytes.length - 4);
      const raw = gunzipSync(frame.bytes.subarray(4));
      frame.rawBytes = raw.length;
      return JSON.parse(raw);
    };
    const initial = frames.shift();
    const snapshot = decode(initial);
    assert.equal(snapshot.sync, 'full');
    const recordings = [initial.bytes];
    let version = snapshot.version, body = snapshot.threads[0].turns[0].timeline.at(-1)?.text || '';
    assert.equal(snapshot.threads[0].id, id);
    assert.equal(body, seed);
    if (process.argv[3] === '--frames') return await measureFrame(name, snapshot, initial);
    const timerStartedMs = [], timerResumedMs = [];
    const cpu = process.cpuUsage();
    const start = performance.now();
    if (stages) trace = tracePublishes(start);
    for (let i = 0; i < livePlan.segments; i++) {
      if (i) {
        const before = performance.now();
        await delay(Math.max(0, start + i * livePlan.intervalMs - before));
        const resumed = performance.now();
        timerStartedMs.push(before - start);
        timerResumedMs.push(resumed - start);
      }
      const delta = ` ${i} ${digest('sample-' + i).slice(0, 25)}\n`;
      chunks.push({at:performance.now(), delta});
      client.checkedAt = client.metricsFetchedAt = Date.now();
      client.http = async path => {
        assert.ok(path.startsWith('/events?'));
        return {cursor:i+1, events:[{sequence:i+1,method:'item/agentMessage/delta',params:{threadId:id,turnId:'t',itemId:'m',delta}}]};
      };
      await client.poll();
      clearTimeout(client.pollTimer);
    }
    await delay(livePlan.drainMs);
    const used = process.cpuUsage(cpu);
    const heapUsedBytes = process.memoryUsage().heapUsed;
    const maxRssKiB = process.resourceUsage().maxRSS;
    let sent = 0, expected = seed, wire = 0;
    for (const frame of frames) {
      const payload = decode(frame);
      assert.equal(payload.baseVersion,version);
      assert.ok(Number.isSafeInteger(payload.version) && payload.version > version, 'Stale live frame');
      assert.equal(payload.threads[0].id, id);
      version = payload.version;
      wire += frame.bytes.length;
      const {turns, replyAppend} = payload.threads[0];
      const turn = turns?.[0];
      frame.kind = replyAppend ? 'append' : turn?.replyPrefix ? 'prefix' : 'turn';
      if (!turn && !replyAppend) continue;
      const proof = replyAppend || turn.replyPrefix;
      const prefix = body.slice(0,proof?.length || 0);
      if (proof) assert.equal(digest(prefix),proof.sha256);
      body = prefix + (replyAppend?.text ?? turn.timeline.at(-1).text);
      while (expected.length < body.length) {
        const chunk = chunks[sent++];
        expected += chunk.delta;
        waits.push(frame.at - chunk.at);
      }
      assert.equal(body,expected);
      recordings.push(frame.bytes);
    }
    assert.equal(sent,chunks.length);
    if (warmup) return;
    const row = {
      name, warmups: livePlan.warmupsPerScenario, firstFrameMs: initial.at - requested, initialBytes: initial.bytes.length,
      first: waits[0], p50: percentile(waits, .5), p95: percentile(waits, .95),
      frames: frames.length, wire, cpuMs: (used.user + used.system) / 1000, heapUsedBytes, maxRssKiB,
      timerStartedMs, timerResumedMs, injectedMs: chunks.map(chunk => chunk.at - start),
      waitsMs: waits, frameBytes: frames.map(frame => frame.bytes.length),
      ...(trace && { publishes: trace.events, frameTrace: [initial, ...frames].map((frame, i) => {
        const origin = i ? start : requested;
        return { snapshotMs: frame.snapshotAt - origin, encodeMs: frame.encodeAt - origin,
          writeMs: frame.at - origin, returnedMs: frame.returnAt - origin,
          bytes: frame.bytes.length, rawBytes: frame.rawBytes, kind: i ? frame.kind : 'full' };
      }) }),
    };
    validateLive(row, trace ? gatewayPlan : livePlan);
    let replay;
    if (process.argv[3] && process.argv[3] !== '--samples') {
      const result = spawnSync('java',['-Xms8m','-Xmx64m','-XX:+UseSerialGC','-cp',process.argv[3],
        'dev.codexlan.remote.SyncBenchmark','--live',name],
        {input:Buffer.concat(recordings),encoding:'utf8',windowsHide:true,timeout:30000});
      assert.equal(result.status,0,result.stderr);
      replay = JSON.parse(result.stdout);
      assert.equal(replay.verified,recordings.length);
    }
    console.log(JSON.stringify({ ...row, ...replay }));
  } finally {
    trace?.restore();
    if (stages) stages.restore();
    response.emit('close');
    server.close();
    bridge.close();
  }
}

for (const [index, name] of livePlan.names.entries()) {
  const seed = Array.from({ length: livePlan.seedLines[index] }, (_, i) => digest(`line-${i}`)).join('\n');
  if (process.argv[3] !== '--frames') {
    for (let pass = 0; pass < livePlan.warmupsPerScenario; pass++) await run(name, seed, true);
  }
  await run(name, seed, false);
}
