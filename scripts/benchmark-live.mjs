// node scripts/benchmark-live.mjs [desktop root] [SyncBenchmark classpath | --samples]. Synthetic events only.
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

// Only in the isolated desktop worker. Keep the original timer handles, arguments
// and callback receiver so cancellation and unref() still follow the gateway.
function tracePublishes(start) {
  const schedule = globalThis.setTimeout, cancel = globalThis.clearTimeout;
  const pending = new Map(), events = [];
  let active;
  globalThis.setTimeout = (fn, delayMs, ...args) => {
    if (fn.name !== 'publish') return schedule(fn, delayMs, ...args);
    const kind = args[0] === true ? 'fast' : delayMs === 0 ? 'urgent' : 'regular';
    const event = { kind, delayMs, scheduledMs: performance.now() - start };
    const timer = schedule(function (...values) {
      event.callbackMs = performance.now() - start;
      pending.delete(timer);
      active = event;
      try { return fn.apply(this, values); }
      finally { active = undefined; }
    }, delayMs, ...args);
    pending.set(timer, event);
    events.push(event);
    return timer;
  };
  globalThis.clearTimeout = timer => {
    const event = pending.get(timer);
    if (event) {
      event.cancelledMs = performance.now() - start;
      pending.delete(timer);
    }
    return cancel(timer);
  };
  return {
    events,
    write(at) {
      assert.ok(active && active.writeMs === undefined, 'Expected one update per publishing callback');
      active.writeMs = at - start;
    },
    restore() {
      globalThis.setTimeout = schedule;
      globalThis.clearTimeout = cancel;
    },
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
  let trace;
  const response = Object.assign(new EventEmitter(), {
    destroy() { this.destroyed = true; }, writeHead(status) { assert.equal(status, 200); },
    write(bytes) {
      if (bytes.length > 4) {
        const at = performance.now();
        frames.push({at, bytes});
        trace?.write(at);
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
      return JSON.parse(gunzipSync(frame.bytes.subarray(4)));
    };
    const initial = frames.shift();
    const snapshot = decode(initial);
    const recordings = [initial.bytes];
    let version = snapshot.version, body = snapshot.threads[0].turns[0].timeline.at(-1)?.text || '';
    assert.equal(snapshot.threads[0].id, id);
    assert.equal(body, seed);
    const timerStartedMs = [], timerResumedMs = [];
    const cpu = process.cpuUsage();
    const start = performance.now();
    if (process.argv[3] === '--samples') trace = tracePublishes(start);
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
      ...(trace && { publishes: trace.events }),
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
    response.emit('close');
    server.close();
    bridge.close();
  }
}

for (const [index, name] of livePlan.names.entries()) {
  const seed = Array.from({ length: livePlan.seedLines[index] }, (_, i) => digest(`line-${i}`)).join('\n');
  for (let pass = 0; pass < livePlan.warmupsPerScenario; pass++) await run(name, seed, true);
  await run(name, seed, false);
}
