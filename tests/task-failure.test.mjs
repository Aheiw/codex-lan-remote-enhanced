import test from 'node:test';
import assert from 'node:assert/strict';
import {taskFailure} from '../server/task-failure.mjs';
import {summarizeThread} from '../server/thread-state.mjs';
import {prioritizeThreads,mobileStateWindow} from '../server/state-sync.mjs';

test('quota failures are classified without exposing provider error bodies',()=>{
  assert.equal(taskFailure({error:{codexErrorInfo:'usageLimitExceeded',message:'private provider body'}}),'quota');
  assert.equal(taskFailure({error:{code:429,message:'rate limit'}}),'rateLimit');
  assert.equal(taskFailure({error:{message:'context window exceeded'}}),'contextLimit');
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
