// node scripts/benchmark-pipeline.mjs <compiled SyncBenchmark + app + android-json classpath> [desktop root] [4096|8192] [--tail]
// A single outstanding frame: elapsed time includes both pipes, not TLS, radio or UI paint.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { EventEmitter, once } from 'node:events';
import { resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { pathToFileURL } from 'node:url';
import { percentile } from './benchmark-stats.mjs';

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
  const samples = [], resources = [];
  let cpu, initial;
  try {
    const end = mode === '--tail' ? 1450 : 450;
    for (revision = 0; revision <= end; revision++) {
      if (revision === 151 || revision === 1151) cpu = process.cpuUsage();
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
      const fields = value.split(' ').map(Number);
      assert.ok(fields.length === 4 && fields.every(n => Number.isFinite(n) && n >= 0), 'Invalid Java timing');
      const [version, decode, merge, rows] = fields;
      assert.equal(version, revision);
      if (revision === 0) initial = { firstFrameMs: total, initialBytes: frame.length };
      if (revision > 150 && revision <= 450 || revision > 1150) {
        samples.push({ revision, total, server, decode, merge, rows, bytes: frame.length });
      }
      if (revision === 450 || revision === 1450) {
        const used = process.cpuUsage(cpu);
        resources.push({ cpuMs: (used.user + used.system) / 1000, maxRssKiB: process.resourceUsage().maxRSS });
      }
    }
    const windows = mode === '--tail' ? ['early', 'warm'] : [name];
    for (const [index, stage] of windows.entries()) {
      const batch = samples.slice(index * 300, (index + 1) * 300);
      assert.equal(batch.length, 300);
      const median = key => percentile(batch.map(s => s[key]), .5);
      const result = { name: stage, ...initial, ...resources[index], total: median('total'),
        p95: percentile(batch.map(s => s.total), .95), bytes: median('bytes'),
        wire: batch.reduce((sum, row) => sum + row.bytes, 0) };
      const parts = ['server', 'decode', 'merge', 'rows'];
      if (mode === '--tail') {
        const slow = [...batch].sort((a,b) => a.total - b.total).slice(-15);
        const mean = field => slow.reduce((sum, row) => sum + row[field], 0) / slow.length;
        for (const key of parts) result[key] = mean(key);
        result.residual = mean('total') - parts.reduce((sum, key) => sum + result[key], 0);
      } else {
        for (const key of parts) result[key] = median(key);
      }
      if (process.env.CODEX_BENCH_RAW === '1') result.samples = batch;
      console.log(JSON.stringify(result));
    }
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
