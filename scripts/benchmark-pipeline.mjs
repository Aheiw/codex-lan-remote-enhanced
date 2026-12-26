// node scripts/benchmark-pipeline.mjs <compiled SyncBenchmark + app + android-json classpath> [desktop root] [4096|8192] [--tail]
// A single outstanding frame: elapsed time includes both pipes, not TLS, radio or UI paint.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { EventEmitter, once } from 'node:events';
import { resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { pathToFileURL } from 'node:url';

const [, , classpath, root = resolve(import.meta.dirname, '..'), prefixMin = '4096', mode] = process.argv;
assert.ok(classpath, 'Expected Java classpath');
assert.ok(['4096', '8192'].includes(prefixMin));
assert.ok(!mode || mode === '--tail');
const load = name => import(pathToFileURL(resolve(root, 'server', name + '.mjs')));
const { DesktopBridge } = await load('desktop-bridge');
const { streamState } = await load('state-stream');
const { prioritizeThreads, mobileStateWindow } = await load('state-sync');
const { planInstruction } = await load('thread-tasks');
const report = '执行进度\n' + Array.from({ length: 40 }, (_, i) => `已完成 Step ${i}`).join('\n');

function fixture(size, name) {
  const plans = name === 'plans';
  const turns = Array.from({ length: size }, (_, i) => {
    const live = i === size - 1;
    const prompt = `Question ${i}`;
    const text = name === 'rich' ? `## Reply ${i}\n${'example text\n'.repeat(350)}[file](docs/example.md)` : `Reply ${i}`;
    return {
      turnId: `t${i}`, status: live ? 'inProgress' : 'completed',
      items: [
        { type: 'userMessage', id: 'u', content: [{ type: 'text', text: plans && !live ? planInstruction(prompt) : prompt }] },
        { type: 'reasoning', id: 's', summary: ['Checking'] },
        { type: 'commandExecution', id: 'c', command: 'example', status: 'completed', exitCode: 0 },
        { type: 'agentMessage', id: 'a', text: plans && !live ? report : text },
      ],
    };
  });
  return { id: 'chat', canonicalWindow: true, turns, requests: [] };
}

async function run(name, size, repeats = 350) {
  const phone = spawn('java', ['-Xmx256m', '-cp', classpath, 'dev.codexlan.remote.SyncBenchmark', '--frames', String(size), name],
    { stdio: ['pipe', 'pipe', 'inherit'], windowsHide: true });
  const exited = once(phone, 'exit');
  const replies = createInterface({ input: phone.stdout })[Symbol.asyncIterator]();
  const chats = Array.from({ length: name === 'multi' ? 24 : 1 }, (_, i) => ({id: i ? `background${i}` : 'chat'}));
  const bridge = new DesktopBridge(chats);
  bridge.client = { tasksAvailable: true, close() {} };
  const entry = bridge.entries.get('chat');
  entry.ready = entry.historyReady = true;
  const state = fixture(size, name);
  for (const {id} of chats.slice(1)) {
    const background = bridge.entries.get(id);
    background.ready = background.historyReady = true;
    const previous = { ...fixture(size, name), id };
    previous.turns.at(-1).status = 'completed';
    background.store.apply({ type: 'snapshot', revision: 0, conversationState: previous });
  }
  const last = state.turns.at(-1).items.at(-1);
  const body = name === 'mixed' ? Array.from({length:180}, (_, i) => `第 ${i} 段: sample ${i * 1009}, 行号 ${i * 73}\n`).join('')
    : 'example text\n'.repeat(repeats);
  const prefix = body + '[file](docs/example.md)\n';
  let revision, frame;
  const response = Object.assign(new EventEmitter(), {
    writeHead() {}, destroy() {}, write(bytes) { frame = bytes; return true; },
  });
  const stream = streamState(response, previous => {
    const threads = bridge.snapshot();
    // Seed the phone's historical cache outside the timed live window.
    if (!revision) return { payload: { version: 0, threads } };
    const result = mobileStateWindow(prioritizeThreads(threads, 'chat'), previous, revision, String(revision - 1), true, Number(prefixMin));
    result.payload.version = revision;
    return result;
  }, () => true, () => {});
  const samples = [];
  try {
    const end = mode === '--tail' ? 1450 : 450;
    for (revision = 0; revision <= end; revision++) {
      last.text = prefix + revision;
      frame = undefined;
      const start = performance.now();
      entry.store.apply({ type: 'snapshot', revision, conversationState: state });
      stream.send();
      const server = performance.now() - start;
      assert.ok(frame?.length > 4);
      phone.stdin.write(frame);
      const { value } = await replies.next();
      const total = performance.now() - start;
      assert.ok(value, 'Missing Java acknowledgement');
      const [version, decode, merge, rows] = value.split(' ').map(Number);
      assert.equal(version, revision);
      if (revision > 150 && revision <= 450 || revision > 1150) samples.push({ total, server, decode, merge, rows, bytes: frame.length });
    }
    if (mode === '--tail') {
      for (const [stage, batch] of [['early', samples.slice(0,300)], ['warm', samples.slice(300)]]) {
        assert.equal(batch.length,300);
        batch.sort((a,b) => a.total - b.total);
        const slow = batch.slice(-15);
        const mean = field => slow.reduce((sum, row) => sum + row[field], 0) / slow.length;
        const parts = ['server','decode','merge','rows'];
        const residual = mean('total') - parts.reduce((sum, key) => sum + mean(key), 0);
        console.log(JSON.stringify({name:stage,total:batch[149].total,p95:batch[284].total,
          ...Object.fromEntries(parts.map(key => [key,mean(key)])), residual}));
      }
      return;
    }
    const percentile = (field, p) => samples.map(s => s[field]).sort((a, b) => a - b)[Math.ceil(p * samples.length) - 1];
    const median = key => Number(percentile(key, .5).toFixed(4));
    console.log(JSON.stringify({ name, ...Object.fromEntries(Object.keys(samples[0]).map(k => [k, median(k)])),
      p95: Number(percentile('total', .95).toFixed(4)) }));
  } finally {
    stream.stop();
    bridge.close();
    phone.stdin.end();
    assert.equal((await exited)[0], 0);
  }
}

await run('single', 1);
if (!mode) {
  await run('history', 50);
  await run('rich', 50);
  await run('plans', 50);
  await run('long', 50, 5000);
  await run('mixed', 50);
  await run('multi', 50);
}
