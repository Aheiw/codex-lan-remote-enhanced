// Run with Node 24+, optionally passing the root of an unpacked desktop plugin.
// Synthetic inputs only. No desktop connection, chat history, or network requests.
import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const root = process.argv[2] || resolve(import.meta.dirname, '..');
const load = name => import(pathToFileURL(resolve(root, 'server', `${name}.mjs`)));
const { DesktopBridge } = await load('desktop-bridge');
const { groupThreads } = await load('sidebar');
const { prioritizeThreads, mobileStateWindow } = await load('state-sync');

function measure(name, iterations, run) {
  const samples = [];
  for (let pass = 0; pass < 10; pass++) {
    const start = performance.now();
    for (let i = 0; i < iterations; i++) run();
    if (pass >= 3) samples.push((performance.now() - start) / iterations);
  }
  console.log(`${name}: ${samples.sort((a, b) => a - b)[3].toFixed(4)} ms/op (median)`);
}

for (const size of [1, 50]) {
  const bridge = new DesktopBridge([{ id: 'chat' }]);
  try {
    const entry = bridge.entries.get('chat');
    entry.ready = entry.historyReady = true;
    const turns = Array.from({ length: size }, (_, i) => ({
      turnId: `t${i}`, status: i === size - 1 ? 'inProgress' : 'completed',
      items: [
        { type: 'userMessage', id: `u${i}`, content: [{ type: 'text', text: `Question ${i}` }] },
        { type: 'agentMessage', id: `a${i}`, text: `## Reply ${i}\n${'example text\n'.repeat(350)}[file](docs/example.md)` },
      ],
    }));
    const state = { id: 'chat', canonicalWindow: true, turns, requests: [] };
    const last = turns.at(-1).items.at(-1);
    const prefix = last.text;
    let baseline, revision = 0;
    measure(`stream/${size} turns`, size === 1 ? 300 : 30, () => {
      last.text = prefix + ++revision;
      entry.store.apply({ type: 'snapshot', revision, conversationState: state });
      const rows = prioritizeThreads(bridge.snapshot(), 'chat');
      const next = mobileStateWindow(rows, baseline, revision, String(revision - 1));
      const changed = next.payload.threads[0].turns;
      assert.equal(changed.length, baseline ? 1 : Math.min(5, size));
      assert.equal(changed.at(-1).timeline.at(-1).text, last.text);
      baseline = next.baseline;
    });
  } finally { bridge.close(); }
}

{
  const threads = Array.from({length:24}, (_, i) => ({id:`c${i}`,ready:true,historyReady:true,
    turns:Array.from({length:50}, (_, j) => Object.freeze({id:`t${j}`,status:'completed',input:`text ${j}`}))}));
  let version = 1;
  const project = () => prioritizeThreads(threads, 'c12');
  let previous = mobileStateWindow(project(), null, version, '', true).baseline;
  measure('delta/24 followed chats', 300, () => {
    const next = mobileStateWindow(project(), previous, ++version, String(version - 1), true);
    assert.equal(next.payload.threads[0].id, 'c12');
    assert.ok(next.payload.threads.every(thread => thread.turns.length === 0));
    previous = next.baseline;
  });
}

for (const size of [100, 5000]) {
  const threads = Array.from({ length: size }, (_, i) => ({ id: `t${i}`, projectId: 'p' }));
  const state = {
    'local-projects': { p: { id: 'p', name: 'Example' } },
    'sidebar-project-thread-orders': { p: threads.map(t => t.id).reverse() },
    'electron-persisted-atom-state': { 'flat-project-sidebar-preferences-v1': { chatSortMode: 'manual' } },
  };
  measure(`sidebar/${size} threads`, size === 100 ? 300 : 4, () => {
    const rows = groupThreads(threads, state);
    assert.equal(rows.length, size);
    assert.equal(rows[0].id, threads.at(-1).id);
  });
}
