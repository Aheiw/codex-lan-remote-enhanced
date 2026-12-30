import test from 'node:test';
import assert from 'node:assert/strict';
import {taskFailure,taskFailureDetail} from '../server/task-failure.mjs';
import {summarizeThread} from '../server/thread-state.mjs';
import {applyNativeEvent} from '../server/modern-desktop.mjs';
import {prioritizeThreads,mobileStateWindow} from '../server/state-sync.mjs';
import { HistoryReader } from '../server/history-reader.mjs';

test('persisted desktop errors expose the message and status without the response envelope', async () => {
  const reader = new HistoryReader();
  const error = {message:JSON.stringify({error:{message:'Upstream request failed (HTTP 400)', info:'private'}}),codexErrorInfo:'other'};
  reader.rawTurns = async () => [{id:'t', status:'failed', error, items:[]}];
  const [saved] = await reader.turns('chat');
  assert.equal(saved.failureDetail, 'Upstream request failed (HTTP 400)');
  assert.equal(taskFailureDetail({error:{codexErrorInfo:{httpConnectionFailed:{httpStatusCode:503}}}}), 'httpConnectionFailed HTTP 503');
});

test('quota failures are classified without exposing provider error bodies',()=>{
  assert.equal(taskFailure({error:{codexErrorInfo:'usageLimitExceeded',message:'private provider body'}}),'quota');
  assert.equal(taskFailure({error:{code:429,message:'rate limit'}}),'rateLimit');
  assert.equal(taskFailure({error:{message:'context window exceeded'}}),'contextLimit');
  assert.equal(taskFailure({error:{message:'stream disconnected: ECONNRESET'}}),'network');
  assert.equal(taskFailure({error:{code:401,message:'unauthorized api key'}}),'auth');
  assert.equal(taskFailure({error:{code:502,message:'bad gateway'}}),'server');
  assert.equal(taskFailure({error:{message:'HTTP 503 No selected group is currently available（网关上游：k站余额 · 模型 x）httpConnectionFailed'}}),'server');
  assert.equal(taskFailure({error:{message:'连接超时（网关上游：k站余额 · 模型 x）'}}),'network');
  assert.equal(taskFailure({status:'failed'}),'failed');
  assert.equal(taskFailure({error:{message:'quota exceeded',willRetry:true}}),'');
  assert.equal(taskFailure({status:'interrupted'}),'');
  const result=summarizeThread({turns:[{turnId:'limited',status:'failed',error:{message:'insufficient quota; private provider body'},items:[]}]});
  assert.equal(result.turns[0].failureReason,'quota');assert.equal(JSON.stringify(result).includes('private provider body'),false);
});
test('terminal failure details explain the cause while redacting credentials and URL parameters',()=>{
  const turn={error:{code:'AUTH_FAILED',message:'Request rejected: api_key=top-secret Bearer access-secret at https://api.example.test/v1/check?token=url-secret'}};
  const detail=taskFailureDetail(turn);
  assert.ok(detail.includes('api_key=[已隐藏]'));
  assert.ok(detail.includes('Bearer [已隐藏]'));
  assert.ok(detail.includes('https://api.example.test'));
  assert.ok(!detail.includes('top-secret'));
  assert.ok(!detail.includes('access-secret'));
  assert.ok(!detail.includes('url-secret'));
  assert.ok(!detail.includes('AUTH_FAILED'));
  const message='unexpected status 502 Bad Gateway, url: http://127.0.0.1:57321/gw/codex/v1/responses';
  const failed={error:{message:message+'?private=1',codexErrorInfo:{httpConnectionFailed:{httpStatusCode:502}}}};
  assert.equal(taskFailure(failed),'server');
  assert.equal(taskFailureDetail(failed),message);
  assert.equal(taskFailureDetail({error:{message:'temporary',willRetry:true}}),'');
  assert.equal(taskFailureDetail({error:{message:'x'.repeat(500)}}).length,360);
});
test('selected chat is first and other chats do not transmit their history or erase cache order',()=>{
  const rows=prioritizeThreads([{id:'other',turns:[{id:'old',input:'large history'},{id:'recent',status:'failed',failureReason:'quota',input:'private body'}]},{id:'current',turns:[{id:'now',input:'selected content'}]}],'current');
  assert.equal(rows[0].id,'current');assert.equal(rows[0].turns[0].input,'selected content');assert.equal(rows[1].turns[0].input,undefined);assert.equal(rows[1].turns[0].failureReason,'quota');
  const wire=mobileStateWindow(rows,null,2,null).payload;assert.deepEqual(wire.threads[0].turnOrder,['now']);assert.equal('turnOrder' in wire.threads[1],false);
});

test('selected thread partition keeps duplicate IDs grouped and preserves background order',()=>{
  const rows=prioritizeThreads([
    {id:'before',turns:[]},
    {id:'selected',turns:[{id:'first'}]},
    {id:'before-2',turns:[]},
    {id:'selected',turns:[{id:'second'}]},
    {id:'after',turns:[]},
  ],'selected');
  assert.deepEqual(rows.map(row=>row.id),['selected','selected','before','before-2','after']);
  assert.deepEqual(rows.slice(0,2).map(row=>row.turns[0].id),['first','second']);
  assert.equal(rows[0].metadataOnly,false);
  assert.equal(rows[1].metadataOnly,false);
  assert.equal(rows[2].metadataOnly,true);
});

test('an empty selection defaults to the first chat; a missing ID keeps all bodies private', () => {
  const rows = Object.freeze(['a','b'].map(id => Object.freeze({
    id, tasks:{version:'v1'}, turns:[{id:'t', input:id, status:'completed'}],
  })));
  const missing = prioritizeThreads(rows, 'gone');
  assert.deepEqual(missing.map(row => row.id), ['a','b']);
  for (const row of missing) {
    assert.equal(row.metadataOnly, true);
    assert.equal(row.tasks, undefined);
    assert.equal(row.turns[0].input, undefined);
  }
  const initial = prioritizeThreads(rows);
  assert.equal(initial[0].turns[0].input, 'a');
  assert.equal(initial[0].tasks, rows[0].tasks);
  assert.equal(initial[1].metadataOnly, true);
  assert.deepEqual(prioritizeThreads(rows, ''), initial);
  assert.deepEqual(prioritizeThreads([]), []);
});

test('mobileStateWindow delta detects frozen cached turns and mutable in-place updates', () => {
  const frozenTurn = Object.freeze({ id: 't1', input: 'hello', agentMessages: ['world'] });
  const threads = [{ id: 'c1', turns: [frozenTurn] }];
  const first = mobileStateWindow(threads, null, 1, null);
  assert.equal(first.payload.threads[0].turns.length, 1);

  const deltaSame = mobileStateWindow(threads, first.baseline, 2, '1');
  assert.equal(deltaSame.payload.sync, 'delta');
  assert.equal(deltaSame.payload.threads[0].turns.length, 0);

  const mutableTurn = { id: 't2', input: 'before' };
  const mutableThreads = [{ id: 'c1', turns: [frozenTurn, mutableTurn] }];
  const baseline2 = mobileStateWindow(mutableThreads, null, 3, null).baseline;
  mutableTurn.input = 'after';
  const deltaMutated = mobileStateWindow(mutableThreads, baseline2, 4, '3');
  assert.deepEqual(deltaMutated.payload.threads[0].turns.map(t => t.id), ['t2']);
});

test('background metadata reuses only immutable summaries and switching restores full content', () => {
  const active = {id:'a',turns:[]};
  const frozen = Object.freeze({id:'t',status:'completed',input:'selected only',timeline:[{type:'message',text:'body'}]});
  const mutable = {...frozen};
  const threads = [active,{id:'b',turns:[frozen]},{id:'c',turns:[mutable]}];
  const first = prioritizeThreads(threads,'a');
  const base = mobileStateWindow(first,null,1,'',true);
  mutable.status = 'failed';
  const second = prioritizeThreads(threads,'a');
  assert.equal(second[1].turns[0],first[1].turns[0]);
  assert.ok(Object.isFrozen(second[1].turns[0]));
  const delta = mobileStateWindow(second,base.baseline,2,'1',true);
  assert.deepEqual(delta.payload.threads[1].turns,[]);
  assert.equal(delta.payload.threads[2].turns[0].status,'failed');
  assert.equal(delta.payload.threads[2].turns[0].input,undefined);
  const selected = mobileStateWindow(prioritizeThreads(threads,'b'),delta.baseline,3,'2',true);
  assert.equal(selected.payload.threads[0].turns[0].input,'selected only');
});

test('gateway-only metadata row reuse preserves wire semantics and raw inputs', () => {
  const raw = [
    {
      id: 'active',
      ready: true,
      historyReady: true,
      turns: [{ id: 'a1', status: 'completed', input: 'selected body' }],
      tasks: { version: 'v1', items: ['active-task'] },
    },
    {
      id: 'background',
      ready: true,
      historyReady: true,
      turns: [{ id: 'b1', status: 'completed', input: 'background body' }],
      tasks: { version: 'v1', items: ['background-task'] },
    },
  ];
  const rawBefore = structuredClone(raw);
  const normalRows = prioritizeThreads(raw, 'active');
  const reusedRows = prioritizeThreads(raw, 'active');
  const normal = mobileStateWindow(normalRows, null, 1, '', true);
  const reused = mobileStateWindow(reusedRows, null, 1, '', true, 0, { reuseMetadataRows: true });
  assert.deepEqual(reused.payload, normal.payload);
  assert.deepEqual([...reused.baseline.signatures], [...normal.baseline.signatures]);
  assert.deepEqual([...reused.baseline.taskVersions], [...normal.baseline.taskVersions]);
  assert.deepEqual(raw, rawBefore);
  assert.equal(reusedRows[0].turns[0].input, 'selected body');
  assert.equal(reusedRows[1].turns, reused.payload.threads[1].turns);
  const defaultRows = prioritizeThreads(raw, 'active');
  const defaultBefore = structuredClone(defaultRows);
  mobileStateWindow(defaultRows, reused.baseline, 2, '1', true);
  assert.deepEqual(defaultRows, defaultBefore);
});

test('unchanged single-turn signatures are reused without mutating a reconnect baseline', () => {
  const first = {id:'a', status:'completed'}, second = {id:'b', status:'completed'};
  const row = (...turns) => ({id:'chat', metadataOnly:true, turns});
  const base = mobileStateWindow([row(first)], null, 1).baseline;
  const original = base.signatures.get('chat');
  const same = mobileStateWindow([row({...first})], base, 2, '1');
  assert.equal(same.baseline.signatures.get('chat'), original);
  assert.deepEqual(same.payload.threads[0].turns, []);

  const duplicate = mobileStateWindow([row(first), row(second)], same.baseline, 3, '2');
  assert.deepEqual(duplicate.payload.threads.map(t => t.turns), [[], [second]]);
  assert.deepEqual([...duplicate.baseline.signatures.get('chat').keys()], ['a', 'b']);
  assert.deepEqual([...original.keys()], ['a']);
  const retry = mobileStateWindow([row(second)], base, 4, '1');
  assert.deepEqual(retry.payload.threads[0].turns, [second]);
  assert.deepEqual([...retry.baseline.signatures.get('chat').keys()], ['b']);
  assert.deepEqual([...original.keys()], ['a']);

  const reduced = mobileStateWindow([row(first)], duplicate.baseline, 5, '3');
  assert.deepEqual([...reduced.baseline.signatures.get('chat').keys()], ['a']);
  const restored = mobileStateWindow([row(first, second)], reduced.baseline, 6, '5');
  assert.deepEqual(restored.payload.threads[0].turns, [second]);
  const stale = mobileStateWindow([row(first)], reduced.baseline, 7, '4');
  assert.equal(stale.payload.sync, 'full');
  assert.deepEqual(stale.payload.threads[0].turns, [first]);
  assert.notEqual(stale.baseline.signatures.get('chat'), reduced.baseline.signatures.get('chat'));
});

test('selected chat sends a small recent window and marks older history for background hydration', () => {
  const turns = Array.from({length: 8}, (_, index) => ({id: `t${index}`, input: `message-${index}`}));
  const rows = prioritizeThreads([{id: 'c1', ready: true, historyReady: true, turns}], 'c1');
  assert.equal(rows[0].turns.length, 5);
  assert.equal(rows[0].historyPartial, true);
  const wire = mobileStateWindow(rows, null, 1, null).payload.threads[0];
  assert.equal(wire.historyPending, true);
  assert.equal('turnOrder' in wire, false);
});

test('partial sync rows keep task and ordering hints local to each frame', () => {
  const turns = Object.freeze([Object.freeze({id:'b'}), Object.freeze({id:'a'})]);
  const tasks = Object.freeze({version:'v1'});
  const thread = Object.freeze({id:'chat', tasks, turns, historyPartial:true});
  const first = mobileStateWindow([thread], null, 1);
  const pending = mobileStateWindow([{...thread, ownerPending:true}], first.baseline, 2, '1');
  const confirmed = mobileStateWindow([thread], pending.baseline, 3, '2');
  const preview = pending.payload.threads[0];
  assert.equal(preview.tasks, undefined);
  assert.equal(preview.tasksUnchanged, true);
  assert.equal(preview.historyPending, true);
  assert.ok(!('turnOrder' in preview) && !('recentTurnOrder' in preview));
  const row = confirmed.payload.threads[0];
  assert.deepEqual(row.recentTurnOrder, ['b', 'a']);
  assert.ok(!('turnOrder' in row));
  assert.deepEqual(row.turns, turns);
  assert.equal(first.payload.threads[0].tasks, tasks);
  assert.ok(!('tasksUnchanged' in first.payload.threads[0]));
  assert.ok(!('historyPending' in thread));
});

test('native error notifications surface retrying activity and terminal failures', () => {
  const state = { id: 'c1', turns: [], requests: [] };
  applyNativeEvent(state, 'turn/started', { turn: { id: 't1', status: 'inProgress', items: [] } });
  assert.equal(typeof state.turns[0].turnStartedAtMs, 'number');

  applyNativeEvent(state, 'error', { threadId: 'c1', turnId: 't1', willRetry: true, error: { code: 429, message: 'secret rate detail' } });
  const retrying = summarizeThread(state);
  assert.ok(retrying.activity.label.includes('重试'));
  assert.equal(JSON.stringify(retrying).includes('secret rate detail'), false);

  applyNativeEvent(state, 'error', { threadId: 'c1', turnId: 't1', willRetry: false, error: { message: 'stream disconnected: timeout; secret body' } });
  applyNativeEvent(state, 'turn/completed', { turn: { id: 't1', status: 'failed', items: [] } });
  const failed = summarizeThread(state);
  assert.equal(failed.turns[0].failureReason, 'network');
  assert.equal(JSON.stringify(failed).includes('secret body'), false);
});
