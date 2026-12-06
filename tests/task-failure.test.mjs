import test from 'node:test';
import assert from 'node:assert/strict';
import {taskFailure} from '../server/task-failure.mjs';
import {summarizeThread} from '../server/thread-state.mjs';
import {applyNativeEvent} from '../server/modern-desktop.mjs';
import {prioritizeThreads,mobileStateWindow} from '../server/state-sync.mjs';

test('quota failures are classified without exposing provider error bodies',()=>{
  assert.equal(taskFailure({error:{codexErrorInfo:'usageLimitExceeded',message:'private provider body'}}),'quota');
  assert.equal(taskFailure({error:{code:429,message:'rate limit'}}),'rateLimit');
  assert.equal(taskFailure({error:{message:'context window exceeded'}}),'contextLimit');
  assert.equal(taskFailure({error:{message:'stream disconnected: ECONNRESET'}}),'network');
  assert.equal(taskFailure({error:{code:401,message:'unauthorized api key'}}),'auth');
  assert.equal(taskFailure({error:{code:502,message:'bad gateway'}}),'server');
  assert.equal(taskFailure({status:'failed'}),'failed');
  assert.equal(taskFailure({error:{message:'quota exceeded',willRetry:true}}),'');
  assert.equal(taskFailure({status:'interrupted'}),'');
  const result=summarizeThread({turns:[{turnId:'limited',status:'failed',error:{message:'insufficient quota; private provider body'},items:[]}]});
  assert.equal(result.turns[0].failureReason,'quota');assert.equal(JSON.stringify(result).includes('private provider body'),false);
});
test('selected chat is first and other chats do not transmit their history or erase cache order',()=>{
  const rows=prioritizeThreads([{id:'other',turns:[{id:'old',input:'large history'},{id:'recent',status:'failed',failureReason:'quota',input:'private body'}]},{id:'current',turns:[{id:'now',input:'selected content'}]}],'current');
  assert.equal(rows[0].id,'current');assert.equal(rows[0].turns[0].input,'selected content');assert.equal(rows[1].turns[0].input,undefined);assert.equal(rows[1].turns[0].failureReason,'quota');
  const wire=mobileStateWindow(rows,null,2,null).payload;assert.deepEqual(wire.threads[0].turnOrder,['now']);assert.equal('turnOrder' in wire.threads[1],false);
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
