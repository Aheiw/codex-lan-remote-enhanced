// node scripts/benchmark-live.mjs [desktop root] [SyncBenchmark classpath]. Synthetic events only.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { hash } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { gunzipSync } from 'node:zlib';

const root = process.argv[2] || resolve(import.meta.dirname, '..');
const load = name => import(pathToFileURL(resolve(root, 'server', name + '.mjs')));
const { ModernDesktopClient } = await load('modern-desktop');
const { DesktopBridge } = await load('desktop-bridge');
const { createGateway } = await load('gateway');
const digest = text => hash('sha256', text, 'hex');
const token = '0'.repeat(64);
const id = 'synthetic';

async function run(name, seed) {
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
  const response = Object.assign(new EventEmitter(), {
    destroy() { this.destroyed = true; }, writeHead(status) { assert.equal(status, 200); },
    write(bytes) { if (bytes.length > 4) frames.push({at:performance.now(), bytes}); return true; },
  });
  try {
    // Drive the production request handler in memory; measure at write(), before any decoding.
    server.emit('request', {method:'GET',socket:{server,setTimeout(){}},headers:{authorization:'Bearer '+token},
      url:'/v1/state?delta=1&timelineReplies=1&stream=1&replyPrefixes=2&replyAppend=1'}, response);
    assert.equal(frames.length, 1);
    const decode = frame => JSON.parse(gunzipSync(frame.bytes.subarray(4)));
    const initial = frames.shift();
    const snapshot = decode(initial);
    const recordings = [initial.bytes];
    let version = snapshot.version, body = snapshot.threads[0].turns[0].timeline.at(-1)?.text || '';
    assert.equal(body, seed);
    const cpu = process.cpuUsage();
    const start = performance.now();
    for (let i = 0; i < 32; i++) {
      if (i) await delay(Math.max(0, start + i * 60 - performance.now()));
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
    await delay(550);
    const used = process.cpuUsage(cpu);
    let sent = 0, expected = seed, wire = 0;
    for (const frame of frames) {
      const payload = decode(frame);
      assert.equal(payload.baseVersion,version);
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
    const first = waits[0];
    waits.sort((a,b) => a-b);
    const ms = value => +value.toFixed(2);
    let replay;
    if (process.argv[3]) {
      const result = spawnSync('java',['-Xms8m','-Xmx64m','-XX:+UseSerialGC','-cp',process.argv[3],
        'dev.codexlan.remote.SyncBenchmark','--live',name],
        {input:Buffer.concat(recordings),encoding:'utf8',windowsHide:true,timeout:30000});
      assert.equal(result.status,0,result.stderr);
      replay = JSON.parse(result.stdout);
      assert.equal(replay.verified,recordings.length);
    }
    console.log(JSON.stringify({name, first:ms(first), p50:ms(waits[15]), p95:ms(waits[30]), frames:frames.length,
      wire, cpuMs:ms((used.user + used.system) / 1000), ...replay}));
  } finally {
    response.emit('close');
    server.close();
    bridge.close();
  }
}

await run('short', '');
await run('long', Array.from({length:190}, (_,i) => digest(`line-${i}`)).join('\n'));
