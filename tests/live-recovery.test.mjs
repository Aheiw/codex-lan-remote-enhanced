import test from 'node:test';
import assert from 'node:assert/strict';
import {ModernDesktopClient,applyNativeEvent} from '../server/modern-desktop.mjs';
import {DesktopBridge} from '../server/desktop-bridge.mjs';
import {HistoryReader} from '../server/history-reader.mjs';
import {mobileStateWindow,prioritizeThreads} from '../server/state-sync.mjs';
import { turnTimeline } from '../server/turn-timeline.mjs';
import { summarizeThread } from '../server/thread-state.mjs';
import { findChatFile } from '../server/chat-files.mjs';
import http from 'node:http';

test('a live model confirmation supersedes a stalled read and an explicit null clears priority', async t => {
  const client = new ModernDesktopClient({controlThreadIds:['chat']});
  t.after(()=>client.close());
  const state={id:'chat',turns:[]};
  client.states.set('chat',state);
  client.captureSettings('chat',{model:'old',reasoningEffort:'high',serviceTier:'priority'});
  const reading = Promise.withResolvers(), late = Promise.withResolvers();
  let writes=0;
  client.rpc = async (method,params)=>{
    if (method==='thread/settings/update') {
      writes++;
      assert.equal(params.serviceTier,null);
      return {};
    }
    assert.equal(method,'thread/read');
    reading.resolve();
    return late.promise;
  };
  const change=client.updateModelSettings('chat','new','high',{serviceTier:'default'});
  await reading.promise;
  client.applyWatchedEvent('chat',state,{method:'thread/settings/updated',params:{
    threadId:'chat',threadSettings:{model:'new',effort:'high',serviceTier:null},
  }});
  const result=await Promise.race([change,new Promise(resolve=>setImmediate(resolve))]);
  late.resolve({thread:{id:'chat'},model:'old',reasoningEffort:'low',serviceTier:'priority'});
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(result?.applied,true);
  assert.equal((await client.readModelSettings('chat')).model,'new');
  assert.equal((await client.readModelSettings('chat')).serviceTier,'default');
  assert.equal(writes,1);
});

test('a fresh model read cannot confirm another chat, inherited effort or cached settings', async t => {
  const client = new ModernDesktopClient({controlThreadIds:['chat']});
  t.after(()=>client.close());
  client.states.set('chat',{id:'chat',turns:[]});
  const target = {model:'new',reasoningEffort:'high',serviceTier:'priority'};
  client.captureSettings('chat',target);
  let writes=0;
  for (const read of [
    {thread:{id:'other'},...target},
    {thread:{id:'chat'},model:'new',serviceTier:'priority'},
    {thread:{id:'chat'},model:'new',reasoningEffort:'high'},
    {thread:{id:'chat'}},
  ]) {
    client.rpc = async method=>{
      if (method==='thread/settings/update') { writes++; return {}; }
      return read;
    };
    const outcome=await client.updateModelSettings('chat','new','high',{serviceTier:'priority'});
    assert.equal(outcome.applied,false);
  }
  assert.equal(writes,4);
});

test('a delayed settings notification resolves an initially stale read without a second update', async t => {
  const client = new ModernDesktopClient({controlThreadIds:['chat']});
  t.after(()=>client.close());
  const state={id:'chat',turns:[]};
  client.states.set('chat',state);
  const calls=[];
  client.rpc=async method=>{
    calls.push(method);
    if(method==='thread/settings/update')return {};
    setImmediate(()=>client.applyWatchedEvent('chat',state,{method:'thread/settings/updated',
      params:{threadId:'chat',threadSettings:{model:'new',reasoningEffort:'high'}}}));
    return {thread:{id:'chat',model:'old',reasoningEffort:'low'}};
  };
  assert.equal((await client.updateModelSettings('chat','new','high')).applied,true);
  assert.deepEqual(calls,['thread/settings/update','thread/read']);
});

test('long queue edits preserve the tail and reject oversized RPCs before deleting any message', async () => {
  const client = new ModernDesktopClient({controlThreadIds:['chat']});
  const rows = [
    {id:'q',input:[{type:'text',text:'old'},{type:'localImage',path:'image.png'}]},
    {id:'tail',input:[{type:'text',text:'keep'}]},
  ];
  const writes = [];
  client.rpc = async (method, params) => {
    if (method === 'thread/queue/list') return {data:rows};
    writes.push([method,params]);
    return {};
  };
  await assert.rejects(client.editQueuedMessage('chat','q','文'.repeat(2800000)), /过大/);
  assert.equal(writes.length, 0);
  const text = '  ' + '文\u{20000}'.repeat(12000) + '尾\n';
  await client.editQueuedMessage('chat','q',text);
  assert.deepEqual(writes.map(([method]) => method), ['thread/queue/delete','thread/queue/delete','thread/queue/add','thread/queue/add']);
  assert.deepEqual(writes[2][1].input, [{type:'text',text}, rows[0].input[1]]);
  assert.deepEqual(writes[3][1].input, rows[1].input);
});

test('continue requires the same stopped turn, an idle desktop and single dispatch',async t=>{
  const client=new ModernDesktopClient();
  client.enableThreadControl('chat');
  let busy=true, sent=0;
  client.readThreadStatus=async()=>busy;
  client.rpc=async method=>{
    assert.equal(method,'thread/turns/list');
    return {data:[{id:'last',status:'failed'}]};
  };
  client.startTurn=async(id,text)=>{assert.equal(id,'chat');assert.equal(text,'继续');sent++};
  const bridge=new DesktopBridge([{id:'chat'}]);
  t.after(()=>bridge.close());
  bridge.client=client;
  client.initialized=true;
  const entry=bridge.entries.get('chat');
  entry.ready=true;
  entry.store.state={turns:[{turnId:'last',status:'failed',items:[]}]};
  const resume=()=>bridge.command('chat',{op:'continue',turnId:'last'});
  await assert.rejects(resume(),/已变化/);
  busy=false;
  await assert.rejects(bridge.command('chat',{op:'continue',turnId:'old'}),/已变化/);
  entry.requestStatus={phase:'generating'};
  await assert.rejects(resume(),/已变化/);
  entry.requestStatus=null;
  await resume();
  await assert.rejects(resume(),/已提交/);
  assert.equal(sent,1);
});

test('live work wins over late interrupted history, confirmed stops and failures still settle',async()=>{
  const client=new ModernDesktopClient();
  const state={id:'a',turns:[{turnId:'t',status:'inProgress',items:[]}]};
  client.states.set('a',state);
  client.refreshQueue=async()=>{};
  let status='interrupted';
  client.rpc=async()=>({data:[{id:'t',status,items:[]}]});
  const load=client.refresh('a');
  const work=()=>client.applyWatchedEvent('a',state,{method:'item/started',params:{turnId:'t',item:{id:'tool',type:'commandExecution'}}});
  work();
  await load;
  assert.equal(state.turns[0].status,'inProgress');
  assert.equal(state.turns[0].items[0].id,'tool');
  await client.refresh('a');
  assert.equal(state.turns[0].status,'inProgress');
  state.turns[0].confirmStop=1;
  await client.refresh('a');
  assert.equal(state.turns[0].status,'interrupted');
  work();
  assert.equal(state.turns[0].status,'inProgress');
  for(status of ['interrupted','completed','failed']){
    client.applyWatchedEvent('a',state,{method:'turn/completed',params:{turn:{id:'t',status,items:[]}}});
    work();
    assert.equal(state.turns[0].status,status);
  }
});

test('modern desktop preserves a safe status and route for bridge HTTP failures', async t => {
  const server=http.createServer((request,response)=>{
    response.writeHead(502,{'content-type':'application/json'});
    response.end(JSON.stringify({error:'upstream unavailable',token:'should-not-leak'}));
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(()=>new Promise(resolve=>server.close(resolve)));
  const client=new ModernDesktopClient();
  client.endpoint={origin:`http://127.0.0.1:${server.address().port}`,token:'fixture-token'};
  await assert.rejects(
    client.http('/events?after=secret-thread'),
    error => {
      assert.equal(error.status,502);
      assert.equal(error.route,'/events');
      assert.equal(error.stage,'bridge-http');
      assert.equal(error.message,'实时桥请求失败（HTTP 502）');
      assert.equal(error.token,undefined);
      assert.doesNotMatch(JSON.stringify(error),/upstream unavailable|should-not-leak|secret-thread|fixture-token/);
      return true;
    },
  );
  client.close();
});

test('modern desktop publishes live readiness before slow canonical history loads', async t => {
  const client=new ModernDesktopClient({timeoutMs:1000,readinessTimeoutMs:150});
  t.after(()=>client.close());
  client.initialized=true;
  const httpCalls=[],rpcCalls=[];
  client.http=async(...args)=>{httpCalls.push(args);await new Promise(resolve=>setTimeout(resolve,25));return{};};
  client.rpc=async(method,params,timeout)=>{
    rpcCalls.push({method,params,timeout});
    if(method==='thread/read'){await new Promise(resolve=>setTimeout(resolve,20));return{thread:{id:'chat',cwd:'D:/project',status:{type:'unloaded'}}};}
    if(method==='thread/resume')return{thread:{id:'chat',cwd:'D:/project',status:{type:'loaded'}}};
    if(method==='thread/turns/list')return new Promise(()=>{});
    throw Error('unexpected RPC '+method);
  };
  let initial;
  client.once('threadState',event=>{initial=event;});
  await client.followThread('chat');
  assert.equal(initial.conversationId,'chat');
  assert.equal(initial.change.conversationState.turns.length,0);
  assert.equal(initial.change.conversationState.canonicalWindow,undefined);
  assert.equal(httpCalls[0][2].extraTimeoutMs,0);
  assert.ok(httpCalls[0][2].timeoutMs<=150);
  assert.equal(rpcCalls[0].method,'thread/read');
  assert.equal(rpcCalls[0].timeout.extraTimeoutMs,0);
  assert.ok(rpcCalls[0].timeout.timeoutMs<httpCalls[0][2].timeoutMs);
  assert.equal(rpcCalls[1].method,'thread/resume');
  assert.ok(rpcCalls[1].timeout.timeoutMs<rpcCalls[0].timeout.timeoutMs);
  assert.equal(rpcCalls[2].method,'thread/turns/list');
});

test('modern desktop replays watched events received before the initial thread read finishes', async t => {
  const client=new ModernDesktopClient({timeoutMs:1000,readinessTimeoutMs:1000});
  t.after(()=>client.close());
  client.initialized=true;
  let releaseRead, readStarted;
  const waitingRead=new Promise(resolve=>{readStarted=resolve;});
  client.http=async route=>{
    if(route==='/watch')return{};
    if(route.startsWith('/events?'))return{
      cursor:1,
      events:[
        {method:'turn/started',params:{threadId:'chat',turn:{id:'turn-1',status:'inProgress',items:[]}}},
        {method:'item/started',params:{threadId:'chat',turnId:'turn-1',item:{id:'message-1',type:'agentMessage'}}},
        {method:'item/agentMessage/delta',params:{threadId:'chat',turnId:'turn-1',itemId:'message-1',delta:'received during read'}},
      ],
    };
    if(route==='/health')return{ready:true};
    throw Error('unexpected HTTP route '+route);
  };
  client.rpc=async method=>{
    if(method==='thread/read'){
      readStarted();
      return new Promise(resolve=>{releaseRead=resolve;});
    }
    if(method==='thread/turns/list')return new Promise(()=>{});
    throw Error('unexpected RPC '+method);
  };

  const published=new Promise(resolve=>client.once('threadState',resolve));
  const following=client.followThread('chat');
  await waitingRead;
  await client.poll();
  releaseRead({thread:{id:'chat',status:{type:'loaded'}}});
  await following;

  const event=await published;
  const [turn]=event.change.conversationState.turns;
  assert.equal(turn.turnId,'turn-1');
  assert.equal(turn.status,'inProgress');
  assert.equal(turn.items[0].text,'received during read');
});

test('replayed bridge sequence does not duplicate a streamed summary delta', async t => {
  const client = new ModernDesktopClient();
  t.after(() => client.close());
  client.initialized = true;
  client.states.set('chat', {
    turns: [{ turnId: 'turn', status: 'inProgress', items: [{ id: 'reasoning', type: 'reasoning', summary: [] }] }],
  });
  let eventReads = 0;
  client.http = async route => {
    if (route.startsWith('/events?')) {
      eventReads += 1;
      if (eventReads === 1) {
        const params = {
          threadId: 'chat', turnId: 'turn', itemId: 'reasoning', summaryIndex: 0, delta: '思考中',
        };
        return {
          cursor: 2,
          events: [
            { sequence: 1, method: 'item/reasoning/summaryTextDelta', params },
            { sequence: 1, method: 'item/reasoning/summaryTextDelta', params: { ...params } },
            { sequence: 2, method: 'item/reasoning/summaryTextDelta', params: { ...params } },
          ],
        };
      }
      return { cursor: 2, events: [] };
    }
    if (route === '/health') return { ready: true };
    if (route === '/usage-metrics') return {};
    throw Error('unexpected HTTP route ' + route);
  };
  await client.poll();
  assert.deepEqual(client.states.get('chat').turns[0].items[0].summary, ['思考中思考中']);
});

test('a single failed event read resumes the same cursor without dropping watches or duplicating text', async t => {
  const client = new ModernDesktopClient();
  t.after(() => client.close());
  client.initialized = true;
  client.cursor = client.lastEventSequence = 7;
  client.watching.add('chat');
  client.states.set('chat', {turns:[{turnId:'last',status:'inProgress',items:[answer('shown')]}]});
  const reads = [];
  client.http = async route => {
    if (route === '/health') return {ready:true};
    if (route === '/usage-metrics' || route === '/watch') return {};
    reads.push(route);
    if (reads.length === 1) throw Object.assign(Error('socket reset'), {stage:'bridge-connect'});
    const params = {threadId:'chat', turnId:'last', itemId:'a', delta:' once'};
    return {cursor:8, events:[7,8].map(sequence => ({sequence,method:'item/agentMessage/delta',params}))};
  };
  await client.poll();
  assert.deepEqual(reads, ['/events?after=7','/events?after=7']);
  assert.equal(client.initialized, true);
  assert.equal(client.states.get('chat').turns[0].items[0].text, 'shown once');
  assert.equal(client.cursor, 8);
});

test('a damaged notification repairs only its chat and the same page still delivers other replies', async t => {
  const client = new ModernDesktopClient();
  t.after(() => client.close());
  client.initialized = true;
  for (const id of ['affected','other']) {
    client.watching.add(id);
    client.states.set(id,{id,turns:[{turnId:'last',status:'inProgress',items:[answer('shown')]}]});
  }
  const repairs = [], published = [], reads = [];
  client.on('protocolMismatch', ({conversationId}) => repairs.push(conversationId));
  client.on('threadState', ({conversationId}) => published.push(conversationId));
  const damaged = {method:'turn/completed',params:{threadId:'affected',turnId:'last'}};
  const reply = {method:'item/agentMessage/delta',params:{threadId:'other',turnId:'last',itemId:'a',delta:' once'}};
  client.http = async route => {
    if (route === '/health') return {ready:true};
    if (route === '/usage-metrics' || route === '/watch') return {};
    reads.push(route);
    return {cursor:3,events:[damaged,damaged,reply].map((event,i) => ({...event,sequence:i+1}))};
  };
  await client.poll();
  assert.equal(client.initialized,true);
  await client.poll();
  assert.deepEqual(repairs,['affected']);
  assert.deepEqual(reads,['/events?after=0','/events?after=3']);
  assert.deepEqual(published,['other']);
  assert.equal(client.states.get('other').turns[0].items[0].text,'shown once');
});

test('a damaged buffered notification requests repair before the watch can publish readiness', async t => {
  const client = new ModernDesktopClient();
  t.after(() => client.close());
  client.initialized = true;
  const repairs = [], published = [];
  client.on('protocolMismatch', ({conversationId}) => repairs.push(conversationId));
  client.on('threadState', ({conversationId}) => published.push(conversationId));
  client.http = async () => ({});
  client.rpc = async () => ({thread:{id:'chat',status:{type:'active'}}});
  client.bufferPendingEvent('chat',{method:'turn/started',params:{threadId:'chat',turnId:'last'}});
  await client.followThread('chat');
  assert.deepEqual(repairs,['chat']);
  assert.deepEqual(published,[]);
  assert.equal(client.initialized,true);
});

test('a missed renderer heartbeat is confirmed once before disconnecting the desktop', async t => {
  for (const recovers of [true,false]) {
    const client = new ModernDesktopClient();
    t.after(() => client.close());
    client.initialized = true;
    let checks = 0, reads = 0, disconnects = 0;
    client.on('disconnected', () => disconnects++);
    client.http = async route => {
      if (route === '/health') return {ready:++checks === 2 && recovers, reason:''};
      assert.equal(route, '/events?after=0');
      reads++;
      return {cursor:3, events:[]};
    };
    await client.poll();
    assert.equal(checks, 2);
    assert.equal(reads, 1);
    assert.equal(disconnects, recovers ? 0 : 1);
    assert.equal(client.initialized, recovers);
    client.close();
  }
});

test('polling stops on a rejected read or a repeated transport failure', async t => {
  for (const status of [403,503]) {
    const client = new ModernDesktopClient();
    t.after(() => client.close());
    client.initialized = true;
    let reads = 0, disconnects = 0;
    client.on('disconnected', () => disconnects++);
    client.http = async () => {
      reads++;
      throw Object.assign(Error('bridge unavailable'), {stage:'bridge-http',status});
    };
    await client.poll();
    assert.equal(reads, status === 403 ? 1 : 2);
    assert.equal(disconnects, 1);
    assert.equal(client.initialized, false);
  }
});

test('connect establishes a cursor before watching and rejects a failed initial read', async t => {
  const client = new ModernDesktopClient();
  t.after(() => client.close());
  client.readEndpoint = async () => {};
  const reads = [];
  client.http = async route => {
    if (route === '/health') return {ready:true};
    if (!route.startsWith('/events?')) return {};
    reads.push(route);
    if (reads.length === 1) throw Object.assign(Error('denied'), {status:403});
    return {cursor:reads.length === 2 ? 12 : 13,events:[12,13].map(sequence => ({
      sequence,method:'item/agentMessage/delta',params:{threadId:'chat',turnId:'last',itemId:'a',delta:' new'},
    }))};
  };
  await assert.rejects(client.connect(),/denied/);
  assert.equal(client.initialized,false);
  await client.connect();
  clearTimeout(client.pollTimer);
  client.states.set('chat',{turns:[{turnId:'last',status:'inProgress',items:[answer('visible')]}]});
  await client.poll();
  assert.equal(reads.at(-1),'/events?after=12');
  assert.equal(client.states.get('chat').turns[0].items[0].text,'visible new');
});

test('a truncated successful event response gets one bounded read but a declared outage disconnects immediately', async t => {
  const client = new ModernDesktopClient();
  t.after(() => client.close());
  client.initialized = true;
  const calls = [];
  client.http = async (route,body,options) => {
    calls.push(route);
    assert.equal(body,undefined);
    if (calls.length === 1) throw Object.assign(Error('truncated'),{stage:'bridge-response',status:200});
    if (route === '/health') return {ready:false,reason:'renderer offline'};
    assert.ok(options.timeoutMs <= 2000);
    assert.equal(options.extraTimeoutMs,0);
    return {cursor:5,events:[]};
  };
  await client.poll();
  assert.deepEqual(calls,['/events?after=0','/events?after=0','/health']);
  assert.equal(client.initialized,false);
});

test('a reconnect window and the next event page can contain the same delta exactly once', async t => {
  const client = new ModernDesktopClient();
  t.after(() => client.close());
  const previous = {id:'chat',canonicalWindow:true,turns:[
    {turnId:'last',status:'inProgress',items:[question,answer('prior')]},
  ]};
  let cursor = 7;
  client.readEndpoint = async () => {};
  client.http = async route => {
    if (route === '/health') return {ready:true};
    if (!route.startsWith('/events?')) return {};
    const after = Number(route.split('=')[1]);
    const events = [];
    for (let sequence=after+1; sequence<=cursor; sequence++) {
      events.push({sequence,method:'item/agentMessage/delta',
        params:{threadId:'chat',turnId:'last',itemId:'a',delta:' same'}});
    }
    return {cursor,events};
  };
  client.rpc = async method => {
    if (method === 'thread/read') return {thread:{id:'chat',status:{type:'active'}}};
    assert.equal(method,'thread/turns/list');
    cursor = 8;
    return {data:[draftTurn([question,answer('prior same')],'inProgress')]};
  };
  client.refreshQueue = async () => {};
  await client.connect();
  await client.followThread('chat',null,previous);
  const body = () => client.states.get('chat').turns[0].items.at(-1).text;
  await client.poll();
  assert.equal(body(),'prior same');
  cursor++;
  await client.poll();
  assert.equal(body(),'prior same same');
  assert.equal(previous.turns[0].items.at(-1).text,'prior');
});

test('unfollow invalidates an in-flight watch before it can restore subscription state', async t => {
  const client=new ModernDesktopClient({descriptorPath:'unused'});
  t.after(()=>client.close());
  client.initialized=true;
  let releaseWatch,watchStartedResolve;
  const watchStarted=new Promise(resolve=>{watchStartedResolve=resolve;});
  const watchCalls=[];
  client.http=async(route,body)=>{
    assert.equal(route,'/watch');
    watchCalls.push(body.following);
    if(body.following){
      watchStartedResolve();
      await new Promise(resolve=>{releaseWatch=resolve;});
    }
    return{};
  };
  client.rpc=async()=>assert.fail('stale watch must not read a thread');

  const following=client.followThread('chat');
  await watchStarted;
  client.unfollowThread('chat');
  releaseWatch();
  await following;

  assert.deepEqual(watchCalls,[true,false,false]);
  assert.equal(client.watching.has('chat'),false);
  assert.equal(client.states.has('chat'),false);
});

test('a stale history refresh cannot overwrite a replacement chat state',async t=>{
  const client=new ModernDesktopClient({descriptorPath:'unused'});
  t.after(()=>client.close());
  const oldState={turns:[]},newState={turns:[]};
  client.states.set('chat',oldState);
  let releaseOld,oldStartedResolve,calls=0;
  const oldStarted=new Promise(resolve=>{oldStartedResolve=resolve;});
  client.rpc=async method=>{
    if(method==='thread/turns/list'){
      if(++calls===1){
        oldStartedResolve();
        return new Promise(resolve=>{releaseOld=resolve;});
      }
      return{data:[{id:'new-turn',status:'completed',items:[]}]};
    }
    if(method==='thread/queue/list')return{data:[]};
    throw Error('unexpected RPC '+method);
  };

  const oldRefresh=client.refresh('chat');
  await oldStarted;
  client.unfollowThread('chat');
  client.states.set('chat',newState);
  await client.refresh('chat');
  assert.equal(newState.turns[0].turnId,'new-turn');

  releaseOld({data:[{id:'old-turn',status:'completed',items:[]}]});
  await oldRefresh;
  assert.equal(newState.turns[0].turnId,'new-turn');
  assert.equal(calls,2);
});

test('resume does not publish readiness when the desktop still reports an unloaded thread',async t=>{
  const client=new ModernDesktopClient({descriptorPath:'unused'});
  t.after(()=>client.close());
  client.initialized=true;
  client.http=async()=>({});
  const calls=[];
  client.rpc=async method=>{
    calls.push(method);
    return{thread:{id:'chat',status:{type:'unloaded'}}};
  };
  let published=false;
  client.on('threadState',()=>{published=true;});

  await assert.rejects(client.followThread('chat'),/仍未加载/);
  assert.deepEqual(calls,['thread/read','thread/resume']);
  assert.equal(published,false);
  assert.equal(client.states.has('chat'),false);
});

test('a slow initial desktop read can finish before readiness retries', async t => {
  let client;
  const bridge=new DesktopBridge([{id:'chat'}], {
    clientFactory:options=>{
      client=new ModernDesktopClient(options);
      client.connect=async()=>{client.initialized=true;};
      client.http=async route=>{
        assert.equal(route,'/watch');
        return {};
      };
      client.rpc=async(method,params,timeout)=>{
        if(method==='thread/read'){
          const responseTimeMs=2800;
          if(timeout.timeoutMs<responseTimeMs){
            await new Promise(resolve=>setTimeout(resolve,timeout.timeoutMs));
            throw Error('readiness timeout');
          }
          await new Promise(resolve=>setTimeout(resolve,responseTimeMs));
          return{thread:{id:'chat',cwd:'D:/project',status:{type:'loaded'}}};
        }
        if(method==='thread/turns/list')return{data:[]};
        if(method==='thread/queue/list')return{data:[]};
        throw Error('unexpected RPC '+method);
      };
      return client;
    },
  });
  t.after(()=>bridge.close());

  await bridge.connect();

  assert.ok(client.readinessTimeoutMs>2800);
  assert.equal(bridge.thread('chat').ready,true);
  assert.equal(bridge.thread('chat').liveSyncStatus,'ready');
  assert.equal(bridge.thread('chat').liveSyncAttempts,0);
});

test('parallel commands keep the running row until the matching result arrives', () => {
  const state={turns:[]};
  for (const id of ['first','second']) {
    applyNativeEvent(state,'item/started',{turnId:'turn',item:{id,type:'commandExecution',command:'echo '+id}});
  }
  const finish = id => applyNativeEvent(state,'item/completed',{turnId:'turn',item:{id,type:'commandExecution',aggregatedOutput:id,exitCode:0}});
  finish('second');
  const running = summarizeThread(state);
  assert.equal(running.activity.label,'正在执行工具…');
  assert.equal(running.turns[0].timeline[0].status,'inProgress');
  finish('first');
  const done = summarizeThread(state);
  assert.equal(done.activity.label,'正在思考…');
  assert.deepEqual(done.turns[0].timeline.map(row=>[row.id,row.command,row.output]),
    [['first','echo first','first'],['second','echo second','second']]);
});

test('the viewed image remains available after partial completion without parsing arbitrary tool output', () => {
  const state={turns:[]};
  const item={type:'imageView',id:'pic',path:'D:/some/picture.png'};
  applyNativeEvent(state,'item/started',{turnId:'turn',item});
  applyNativeEvent(state,'item/completed',{turnId:'turn',item:{type:item.type,id:item.id}});
  const thread=summarizeThread(state);
  const [row]=thread.turns[0].timeline;
  assert.equal(row.input,item.path);
  assert.equal(findChatFile(thread,row.files[0].id).name,'picture.png');
  for(const invalid of [{...item,status:'failed'},{...item,path:'D:/file.txt'},{...item,path:'D:/secrets/img.jpg'},
      {type:'commandExecution',aggregatedOutput:item.path}]) assert.equal(turnTimeline([invalid])[0].files,undefined);
});

test('a request can arrive before the first snapshot and clears between model calls',async t=>{
  const client=new ModernDesktopClient();
  client.connect=async()=>{};
  client.watching.add('chat');
  const bridge=new DesktopBridge([{id:'chat'}],{clientFactory:()=>client});
  t.after(()=>bridge.close());
  await bridge.connect();
  const requests=[{threadId:'other',model:'different'},
    {threadId:'local:chat',model:'example',phase:'waiting',autoRetries:2,attempts:4,relayName:'https://private',attemptDetails:[{message:'error token=private'}]},
    {threadId:'chat',model:'second'}];
  client.publishRequests(requests);
  assert.equal(bridge.thread('chat').requestStatus,undefined);
  bridge.entries.get('chat').ready=true;
  const first=bridge.thread('chat');
  assert.equal(first.requestStatus.phase,'waiting');
  assert.equal(first.requestStatus.model,'example');
  assert.equal(first.requestStatus.additional,1);
  assert.equal(first.requestStatus.autoRetries,2);
  assert.equal(first.requestStatus.relayName,'');
  assert.doesNotMatch(first.requestStatus.lastError,/private/);
  client.publishRequests(requests);
  assert.equal(bridge.thread('chat').requestStatus,first.requestStatus);
  Object.assign(requests[1],{relayName:'渠道甲',upstreamModel:'actual',firstTokenMs:410});
  client.publishRequests(requests);
  assert.equal(bridge.thread('chat').requestStatus.relayName,'渠道甲');
  assert.equal(bridge.thread('chat').requestStatus.model,'actual');
  assert.equal(bridge.thread('chat').requestStatus.firstTokenMs,410);
  requests[1].relayName='渠道乙';
  client.publishRequests(requests);
  assert.equal(bridge.thread('chat').requestStatus.relayName,'渠道乙');
  client.publishRequests(requests.slice(0,1));
  assert.equal(bridge.thread('chat').requestStatus,null);
});

test('proxy request projection prefers the most recent attempt code over its message', () => {
  const client=new ModernDesktopClient();
  client.watching.add('chat');
  const events=[];
  client.on('proxyStatus',e=>events.push(e));
  client.publishRequests([{threadId:'chat',phase:'retrying',attemptDetails:[{code:'429'},{code:'503',message:'try later'}]}]);
  assert.equal(events[0].status.lastError,'503');
  assert.equal(events[0].status.phase,'retrying');
  client.close();
});

test('proxy request projection indexes watched chats while preserving first match and count', () => {
  const client=new ModernDesktopClient();
  client.watching=new Set(['chat','other']);
  const events=[];
  client.on('proxyStatus',e=>events.push(e));
  client.publishRequests([
    {threadId:'local:chat',phase:'first',model:'one',attemptDetails:[]},
    {threadId:'chat',phase:'second',model:'two',attemptDetails:[]},
    {threadId:'unwatched',phase:'ignored',model:'nope',attemptDetails:[]},
    {threadId:'local:other',phase:'other',model:'three',attemptDetails:[]},
  ]);
  assert.deepEqual(events.map(event=>event.conversationId),['chat','other']);
  assert.equal(events[0].status.phase,'first');
  assert.equal(events[0].status.model,'one');
  assert.equal(events[0].status.additional,1);
  assert.equal(events[1].status.phase,'other');
  assert.equal(events[1].status.additional,0);
  client.close();
});

test('editing history guards the target and drops superseded turns even after a late history read', async t => {
  const client = new ModernDesktopClient({controlThreadIds:['chat']});
  const bridge = new DesktopBridge([{id:'chat'}]);
  bridge.client = client;
  t.after(() => bridge.close());
  client.initialized = true;
  client.historyEditAvailable = true;
  const entry = bridge.entries.get('chat');
  entry.ready = true;
  const user = {id:'u',type:'userMessage',content:[{type:'text',text:'before'}],startedAtMs:1234};
  const state = {canonicalWindow:true,turns:[{turnId:'t',status:'completed',items:[user,{type:'agentMessage',id:'a',text:'reply'}]},
    {turnId:'tail',status:'completed',items:[]}]};
  entry.store.apply({type:'snapshot',revision:1,conversationState:state});
  const before = bridge.thread('chat');
  assert.equal(before.historyEditSupported,true);
  assert.equal(before.turns[0].timeline[0].startedAtMs,1234);
  const cmd = {op:'history-edit',turnId:'t',messageId:'u',latestTurnId:'tail',text:'after',confirmReplace:true};
  const calls=[];
  client.rpc = async (method,params) => {calls.push([method,params]);return {accepted:true};};
  await assert.rejects(bridge.command('chat',{...cmd,messageId:'a'}),/变化/);
  await assert.rejects(bridge.command('chat',{...cmd,latestTurnId:'t'}),/变化/);
  await assert.rejects(bridge.command('chat',{...cmd,confirmReplace:false}),/变化/);
  entry.store.state.turns[1].status = 'inProgress';
  await assert.rejects(bridge.command('chat',cmd),/正在工作/);
  assert.equal(calls.length,0);
  entry.store.state.turns[1].status = 'completed';
  await bridge.command('chat',cmd);
  assert.deepEqual(calls, [['lan/history-edit',{threadId:'chat',turnId:'t',messageId:'u',latestTurnId:'tail',text:'after'}]]);
  entry.store.apply({type:'snapshot',revision:2,conversationState:{canonicalWindow:true,turns:[{turnId:'edited',status:'inProgress',items:[]}]}});
  entry.history = before.turns;
  assert.deepEqual(bridge.thread('chat').turns.map(row=>row.id),['edited']);
});

test('an edit retains its timeline position, filename and full diff counts after the detail budget runs out', () => {
  const state = {turns: []};
  const item = {type: 'fileChange', id: 'edit', changes: [{path: 'src/app.js', kind: {type: 'update'},
    diff: '--- a/app.js\n+++ b/app.js\n@@ -1 +2 @@\n' + '+new\n'.repeat(3000) + '---line\n-old\n'}]};
  applyNativeEvent(state, 'item/started', {turnId: 't', item});
  assert.equal(state.turns[0].items[0].status, 'inProgress');
  applyNativeEvent(state, 'item/completed', {turnId: 't', item: {type: 'fileChange', id: 'edit', changes: []}});
  const items = state.turns[0].items;
  assert.equal(items.length, 1);
  const heavy = Array.from({length: 4}, () => ({type:'commandExecution', aggregatedOutput:'a'.repeat(6000)}));
  const edit = turnTimeline([...heavy, ...items]).at(-1);
  assert.equal(edit.status, 'completed');
  assert.equal(edit.fileName, 'app.js');
  assert.equal(edit.added, 3000);
  assert.equal(edit.removed, 2);
  assert.equal(edit.truncated, true);
  assert.equal(turnTimeline(items, { detail: true })[0].files[0].diff, item.changes[0].diff);
  const [many] = turnTimeline([{...item, changes: [
    {path:'a.js', kind:{type:'add'}, diff:'first\nlast\n'}, {path:'b.js',kind:{type:'delete'},diff:'old'}
  ]}]);
  assert.deepEqual([many.changeCount, many.added, many.removed], [2, 2, 1]);
});

test('sidebar reads release their own legacy watch on errors without resuming or taking control',async t=>{
  const client=new ModernDesktopClient();
  client.initialized=true;
  t.after(()=>client.close());
  const calls=[];
  client.http=async (route,body)=>{
    calls.push({route,body});
    if(route==='/rpc')throw Error('timeout');
  };
  await assert.rejects(client.threadStatus('other'),/timeout/);
  assert.deepEqual(calls.map(c=>c.body.following??c.body.method),[true,'thread/read',false]);
  assert.notEqual(calls[0].body.clientId,client.clientId);
  assert.equal(calls[0].body.clientId,calls[2].body.clientId);
  assert.deepEqual(calls[1].body.params,{threadId:'other',includeTurns:false});
  assert.equal(client.watching.size,0);
  client.statusOnlyAvailable=true;
  for (const [type,expected] of [['active',true],['idle',false],['notLoaded',false],['unsupported',undefined]]) {
    client.http=async (route,body)=>{
      assert.equal(route,'/rpc');
      assert.deepEqual(body,{method:'thread/read',params:{threadId:'other',includeTurns:false},statusOnly:true});
      return {result:{thread:{id:'other',status:{type}}}};
    };
    assert.equal(await client.threadStatus('other'),expected);
  }
});

test('sidebar archive uses the desktop owner and only removes the chat after acknowledgement',async t=>{
  const client=new ModernDesktopClient({descriptorPath:'unused'});
  client.initialized=true;
  client.archiveAvailable=true;
  const calls=[];
  client.http=async (path,body)=>{
    calls.push([path,body.following??body.method]);
    if(body.method && calls.length===2)throw Error('busy');
    return {result:{}};
  };
  const bridge=new DesktopBridge([{id:'test'}],{allowSelectedChats:true,chatCreator:{archive:()=>assert.fail('wrong writer')}});
  bridge.client=client;
  t.after(()=>bridge.close());
  await assert.rejects(bridge.archiveThread('test'),/busy/);
  assert.equal(bridge.hasThread('test'),true);
  assert.deepEqual(calls,[['/watch',true],['/rpc','thread/archive'],['/watch',false]]);
  assert.deepEqual(await bridge.archiveThread('test'),{id:'test',archived:true});
  assert.equal(bridge.hasThread('test'),false);
});

const question={id:'u',type:'userMessage',content:[{type:'text',text:'question'}]};
const answer=text=>({id:'a',type:'agentMessage',text});
const draftTurn=(items,status='completed')=>({id:'last',status,items});

function recoveryFixture(t,items,status='completed'){
  const client=new ModernDesktopClient({descriptorPath:'unused'});
  const bridge=new DesktopBridge([{id:'chat'}]);
  t.after(()=>{client.close();bridge.close();});
  const entry=bridge.entries.get('chat');
  entry.ready=entry.historyReady=true;
  const state={id:'chat',canonicalWindow:true,turns:[{turnId:'old',items:[],status:'completed'}]};
  client.states.set('chat',state);
  client.refreshQueue=async()=>{};
  client.on('threadState',({change})=>entry.store.apply(change));
  applyNativeEvent(state,'turn/started',{turn:draftTurn([question],'inProgress')});
  for(const item of items)client.applyWatchedEvent('chat',state,{method:'item/started',params:{turnId:'last',item}});
  if(status==='completed')applyNativeEvent(state,'turn/completed',{turn:draftTurn([])});
  client.publish('chat');
  const window=()=>mobileStateWindow(prioritizeThreads([bridge.thread('chat')],'chat'),null,1,'',true).payload.threads[0];
  const replies=()=>window().turns.at(-1).timeline.filter(row=>row.type==='message').map(row=>[row.id,row.text]);
  return {client,entry,state,window,replies};
}

for (const status of ['interrupted','cancelled']) {
  test(`a truncated ${status} read of a completed reply cannot replace it on repeated refresh`, async t => {
    const {client,window,replies} = recoveryFixture(t,[answer('complete answer')]);
    for (const items of [[question,answer('complete')],[question],[question,answer('complete')]]) {
      client.rpc = async () => ({data:[draftTurn(items,status)]});
      await client.refresh('chat');
      assert.deepEqual(replies(),[['a','complete answer']]);
      assert.equal(window().turns.at(-1).status,'completed');
    }
    await client.refreshAfterEdit('chat');
    assert.equal(window().turns.at(-1).status,status);
    assert.deepEqual(replies(),[['a','complete']]);
  });

  test(`a late ${status} completion cannot undo a completed answer but a new attempt can stop`, t => {
    const {state} = recoveryFixture(t,[answer('complete answer')]);
    state.turns.at(-1).turnStartedAtMs = 10000;
    const finish = (items,startedAt) => applyNativeEvent(state,'turn/completed',{
      turn:{...draftTurn(items,status),startedAt},
    });
    for (const items of [[],[answer('complete')]]) {
      assert.equal(finish(items,10),false);
      assert.equal(state.turns.at(-1).status,'completed');
      assert.equal(state.turns.at(-1).items.at(-1).text,'complete answer');
    }
    assert.equal(finish([answer('complete')],20),true);
    assert.equal(state.turns.at(-1).status,status);
    assert.equal(state.turns.at(-1).items.at(-1).text,'complete');
  });
}

test('a complete stop, a different reply and an explicit failure still supersede completion', async t => {
  for (const [item,status,error] of [
    [answer('complete answer'),'interrupted'],
    [{...answer('complete'),id:'other'},'cancelled'],
    [answer('revised'),'interrupted'],
    [answer('complete'),'failed',{message:'network timeout'}],
    [answer('complete'),'cancelled',{message:'network timeout'}],
  ]) {
    const {client,window,replies} = recoveryFixture(t,[answer('complete answer')]);
    client.rpc = async () => ({data:[{...draftTurn([question,item],status),error}]});
    await client.refresh('chat');
    assert.equal(window().turns.at(-1).status,status);
    if (error) assert.equal(window().turns.at(-1).failureReason,'network');
    else assert.deepEqual(replies(),[[item.id,item.text]]);
  }
});

for(const local of [false,true])for(const short of [false,true]){
  test(`completion read cannot lose the last reply (${local?'local':'owner'}, ${short?'prefix':'missing'})`,async t=>{
    const first={...answer('working'),id:'first'};
    const {client,replies}=recoveryFixture(t,[first,answer('final answer')]);
    const saved=draftTurn([question,first,...(short?[answer('final')]:[])]);
    client.rpc=async()=>({data:[local?{id:'last',status:'completed',localItems:true}:saved]});
    client.historyReader={rawTurns:async()=>[saved]};
    const expected=[['first','working'],['a','final answer']];
    assert.deepEqual(replies(),expected);
    await client.refreshCompletedTurn('chat','last');
    assert.deepEqual(replies(),expected);
  });
}

test('a late completion read cannot undo a subsequent canonical revision of the same turn',async t=>{
  const {client,replies}=recoveryFixture(t,[answer('previous answer')]);
  let release;
  client.rpc=async()=>new Promise(resolve=>{release=resolve;});
  const pending=client.refreshCompletedTurn('chat','last');
  client.rpc=async()=>({data:[draftTurn([question,answer('new')])]});
  await client.refreshAfterEdit('chat');
  assert.deepEqual(replies(),[['a','new']]);
  release({data:[draftTurn([question,answer('previous answer')])]});
  await pending;
  assert.deepEqual(replies(),[['a','new']]);
});

test('ordinary refresh keeps streamed text seen before the read and accepts a later correction',async t=>{
  const {client,state,replies}=recoveryFixture(t,[answer('already visible')],'inProgress');
  const old={id:'old',status:'completed',items:[]};
  for(const data of [[draftTurn([question,answer('already')],'inProgress'),old],[old],[]]){
    client.rpc=async()=>({data});
    await client.refresh('chat');
    assert.deepEqual(replies(),[['a','already visible']]);
  }
  client.rpc=async()=>({data:[draftTurn([question,answer('revised')]),old]});
  await client.refresh('chat');
  assert.deepEqual(replies(),[['a','revised']]);
  assert.equal(state.turns.at(-1).status,'completed');
  client.rpc=async()=>({data:[old]});
  client.applyWatchedEvent('chat',state,{method:'thread/reverted',params:{threadId:'chat'}});
  await client.loads.get('chat');
  assert.deepEqual(state.turns.map(row=>row.turnId),['old']);
});

test('a local large-turn read cannot replace a completed live reply with an older prefix',async t=>{
  const {client,replies}=recoveryFixture(t,[answer('complete body')]);
  client.rpc=async()=>({data:[{id:'last',status:'completed',localItems:true}]});
  client.historyReader={rawTurns:async()=>[draftTurn([question,answer('complete')])]};
  await client.refresh('chat');
  assert.deepEqual(replies(),[['a','complete body']]);
});

test('a partial read missing commentary never moves it behind the final answer',async t=>{
  const first={...answer('working'),id:'first'};
  const {client,replies}=recoveryFixture(t,[first,answer('done')]);
  client.rpc=async()=>({data:[draftTurn([question,answer('done')])]});
  await client.refresh('chat');
  assert.deepEqual(replies(),[['first','working'],['a','done']]);
});

test('a supplementary read cannot put an earlier reply after the visible answer',async t=>{
  const first={...answer('working'),id:'first'};
  const final=answer('done');
  const {client,replies}=recoveryFixture(t,[first,final]);
  const reversed=draftTurn([question,final,first]);
  client.rpc=async()=>({data:[reversed]});
  await client.refreshCompletedTurn('chat','last');
  assert.deepEqual(replies(),[['first','working'],['a','done']]);
  client.rpc=async()=>({data:[{id:'last',status:'completed',localItems:true}]});
  client.historyReader={rawTurns:async()=>[reversed]};
  await client.refresh('chat');
  assert.deepEqual(replies(),[['first','working'],['a','done']]);
});

test('live history rejects a reversed answer but allows insertions, extensions and explicit edits',async t=>{
  const first={...answer('working'),id:'first'};
  const final=answer('done');
  const {client,replies}=recoveryFixture(t,[first,final]);
  const reversed=draftTurn([question,final,first]);
  client.rpc=async()=>({data:[reversed]});
  await client.refresh('chat');
  assert.deepEqual(replies(),[['first','working'],['a','done']]);
  const middle={...answer('update'),id:'middle'};
  client.rpc=async()=>({data:[draftTurn([question,first,middle,answer('done now')])]});
  await client.refreshCompletedTurn('chat','last');
  assert.deepEqual(replies(),[['first','working'],['middle','update'],['a','done now']]);
  client.rpc=async()=>({data:[reversed]});
  await client.refreshAfterEdit('chat');
  assert.deepEqual(replies(),[['a','done'],['first','working']]);
});

for(const failed of [true,false]){
  test(`a newer ${failed?'failure':'success'} keeps its own error state when history finishes late`,async t=>{
    const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
    const stale={...draftTurn([question,answer('visible')],'failed'),error:{message:'network timeout'}};
    let release;
    client.rpc=async(_method,{limit})=>limit===1?{data:[]}:new Promise(resolve=>{release=resolve;});
    const pending=client.refresh('chat');
    const turn=draftTurn([],failed?'failed':'completed');
    if(failed)turn.error={message:'quota exceeded; private details'};
    client.applyWatchedEvent('chat',state,{method:'turn/completed',params:{turn}});
    release({data:[stale]});
    await pending;
    const latest=window().turns.at(-1);
    assert.equal(latest.status,turn.status);
    assert.equal(latest.failureReason,failed?'quota':'');
    assert.equal(latest.failureDetail,failed?'quota exceeded':'');
    assert.equal(latest.timeline.at(-1).text,'visible');

    client.rpc=async()=>({data:[stale]});
    await client.refresh('chat');
    assert.equal(window().turns.at(-1).failureReason,'network');
  });
}

test('a successful completion clears an earlier terminal error even when it omits the error field',t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  applyNativeEvent(state,'error',{turnId:'last',error:{message:'network timeout'}});
  applyNativeEvent(state,'turn/completed',{turn:draftTurn([])});
  client.publish('chat');
  const latest=window().turns.at(-1);
  assert.equal(latest.status,'completed');
  assert.equal(latest.failureReason,'');
  assert.equal(latest.failureDetail,'');
});

test('a late error for a trimmed turn cannot fail the visible success or its compaction',t=>{
  const {client,state,window}=recoveryFixture(t,[answer('done')]);
  state.compaction={turnId:'last',status:'inProgress'};
  const epoch=state.timelineEpoch;
  client.applyWatchedEvent('chat',state,{method:'error',params:{turnId:'trimmed',message:'network timeout'}});
  client.publish('chat');
  assert.equal(window().turns.at(-1).failureReason,'');
  assert.equal(state.compaction.status,'inProgress');
  assert.equal(state.timelineEpoch,epoch);
  assert.equal(state.turns.length,2);
});

test('old retry and terminal events cannot start or clear the current retry',t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  const notify=params=>{
    client.applyWatchedEvent('chat',state,{method:'error',params:{message:'network timeout',...params}});
    client.publish('chat');
  };
  const label=window().activity.label;
  notify({turn:{id:'trimmed'},willRetry:true});
  assert.equal(window().activity.label,label);
  notify({turnId:'old',willRetry:true});
  assert.equal(window().activity.label,label);
  notify({willRetry:true});
  assert.match(window().activity.label,/重试/);
  state.compaction={turnId:'last',status:'inProgress'};
  notify({turnId:'old'});
  assert.equal(state.liveError?.willRetry,true);
  assert.equal(state.compaction.status,'inProgress');
  assert.equal(window().turns[0].failureReason,'network');
  notify({message:'quota exceeded'});
  assert.equal(state.compaction.status,'failed');
  assert.equal(window().turns.at(-1).failureReason,'quota');
  assert.doesNotMatch(window().activity.label,/重试/);
});

test('a compaction error with its own missing turn ID only settles that operation',t=>{
  const {client,state,window}=recoveryFixture(t,[answer('done')]);
  state.compaction={turnId:'compact',status:'inProgress'};
  assert.equal(applyNativeEvent(state,'error',{turnId:'compact',message:'quota exceeded'}),true);
  client.publish('chat');
  assert.equal(state.compaction.status,'failed');
  assert.equal(window().turns.at(-1).failureReason,'');
});

test('an active retry does not carry over to a new live or refreshed tip',async t=>{
  for(const refresh of [false,true]){
    const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
    applyNativeEvent(state,'error',{turnId:'last',willRetry:true,message:'network timeout'});
    const next={id:'next',items:[],status:'inProgress'};
    if(refresh){
      client.rpc=async()=>({data:[next,draftTurn([question,answer('visible')])]});
      await client.refresh('chat');
    }else{
      applyNativeEvent(state,'turn/started',{turn:next});
      client.publish('chat');
    }
    assert.equal(window().activeTurnId,'next');
    assert.doesNotMatch(window().activity.label,/重试/);
  }
});

test('a newer failure keeps its start as well as its detail across a stale read and hydration',async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  let release;
  client.rpc=async(_method,{limit})=>limit===1?{data:[]}:new Promise(resolve=>{release=resolve;});
  const pending=client.refresh('chat');
  const turn={...draftTurn([],'failed'),startedAt:20,error:{message:'quota exceeded'}};
  client.applyWatchedEvent('chat',state,{method:'turn/completed',params:{turn}});
  const old={...draftTurn([question,answer('visible')],'failed'),startedAt:10,error:{message:'network timeout'}};
  release({data:[old]});
  await pending;
  assert.equal(window().turns.at(-1).startedAtMs,20000);
  client.rpc=async()=>({data:[{id:'last',localItems:true,status:'failed',startedAt:20}]});
  client.historyReader={rawTurns:async()=>[old]};
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).failureReason,'quota');
});

test('large-turn hydration preserves the live failure until an authoritative revision',async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  const owner={id:'last',localItems:true,status:'failed',startedAt:20,itemCount:2,replyId:'a',replyLength:7};
  const stored={...draftTurn([question,answer('visible')],'failed'),startedAt:20,error:{message:'network timeout'}};
  applyNativeEvent(state,'turn/completed',{turn:{...draftTurn([],'failed'),startedAt:20,error:{message:'quota exceeded'}}});
  client.rpc=async()=>({data:[{...owner}]});
  client.historyReader={rawTurns:async()=>[stored]};
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).failureReason,'quota');
  owner.error={message:'too many requests'};
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).failureReason,'rateLimit');
  delete owner.error;
  await client.refreshAfterEdit('chat');
  assert.equal(window().turns.at(-1).failureReason,'network');
});

for(const supplementary of [false,true]){
  test(`a ${supplementary?'supplementary':'full'} read never borrows a failure from another attempt`,async t=>{
    const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
    applyNativeEvent(state,'turn/completed',{turn:{...draftTurn([],'failed'),turnStartedAtMs:20000}});
    client.publish('chat');
    const revision=client.revisions.get('chat');
    const owner={id:'last',status:'failed',localItems:true,startedAt:20,itemCount:2,replyId:'a',replyLength:7};
    const stored={...draftTurn([question,answer('visible')],'failed'),startedAt:10,error:{message:'network timeout'}};
    client.rpc=async()=>({data:[{...owner}]});
    client.historyReader={rawTurns:async()=>[stored]};
    const read=()=>supplementary?client.refreshCompletedTurn('chat','last'):client.refresh('chat');
    await read();
    assert.equal(window().turns.at(-1).failureReason,'failed');
    if(supplementary)assert.equal(client.revisions.get('chat'),revision);
    stored.startedAt=20;
    stored.status='completed';
    await read();
    assert.equal(window().turns.at(-1).failureReason,'failed');
    stored.status='failed';
    stored.error.willRetry=true;
    await read();
    assert.equal(window().turns.at(-1).failureReason,'failed');
    stored.error.willRetry=false;
    await read();
    assert.equal(window().turns.at(-1).failureReason,'network');
  });
}

for(const legacy of [true,false])test(`large-turn local history with the wrong body cannot supply a failure detail (${legacy?'legacy':'current'})`,async t=>{
  const {client,state,entry,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  entry.history=[{id:'last',status:'failed',failureReason:'network',failureDetail:'network timeout'}];
  applyNativeEvent(state,'turn/completed',{turn:draftTurn([],'failed')});
  const shape=legacy?{}:{itemCount:2,replyId:'a',replyLength:7};
  client.rpc=async()=>({data:[{id:'last',localItems:true,status:'failed',...shape}]});
  client.historyReader={rawTurns:async()=>[{...draftTurn([question,answer('vis')],'failed'),error:{message:'network timeout'}}]};
  await client.refresh('chat');
  const latest=window().turns.at(-1);
  assert.equal(latest.replyPending,true);
  assert.equal(latest.timeline.at(-1).text,'visible');
  assert.equal(latest.failureDetail,'');
});

for(const start of [{startedAt:20},{turnStartedAtMs:20000}])test(`a sparse completion retains ${Object.keys(start)[0]} across a stale supplementary read`,async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  applyNativeEvent(state,'turn/started',{turn:{...draftTurn([],'inProgress'),...start}});
  applyNativeEvent(state,'turn/completed',{turn:draftTurn([],'failed')});
  client.publish('chat');
  const stored={...draftTurn([question,answer('visible old')],'failed'),startedAt:10,error:{message:'network timeout'}};
  client.rpc=async()=>({data:[stored]});
  await client.refreshCompletedTurn('chat','last');
  const latest=window().turns.at(-1);
  assert.equal(latest.startedAtMs,20000);
  assert.equal(latest.failureReason,'failed');
  assert.equal(latest.timeline.at(-1).text,'visible');
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).failureReason,'network');
});

test('an early terminal notification survives hydration even before turn completion',async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  applyNativeEvent(state,'error',{turnId:'last',message:'quota exceeded'});
  const owner={id:'last',status:'failed',localItems:true,startedAt:20,itemCount:2,replyId:'a',replyLength:7};
  const stored={...draftTurn([question,answer('visible')],'failed'),startedAt:20,error:{message:'network timeout'}};
  client.rpc=async()=>({data:[{...owner}]});
  client.historyReader={rawTurns:async()=>[stored]};
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).startedAtMs,20000);
  assert.equal(window().turns.at(-1).failureReason,'quota');
  owner.startedAt=stored.startedAt=30;
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).failureReason,'network');
});

test('a different confirmed start cannot inherit a previous terminal notification',t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  applyNativeEvent(state,'turn/started',{turn:{...draftTurn([],'inProgress'),startedAt:20}});
  applyNativeEvent(state,'error',{turnId:'last',message:'quota exceeded'});
  applyNativeEvent(state,'turn/completed',{turn:{...draftTurn([],'failed'),startedAt:30}});
  client.publish('chat');
  assert.equal(window().turns.at(-1).failureReason,'failed');
});

test('a confirmed replacement can interrupt and shorten an active turn immediately',async t=>{
  const {client,state,window,replies}=recoveryFixture(t,[answer('visible draft')],'inProgress');
  client.rpc=async()=>({data:[draftTurn([question,answer('visible')],'interrupted')]});
  await client.refreshAfterEdit('chat');
  assert.equal(window().turns.at(-1).status,'interrupted');
  assert.deepEqual(replies(),[['a','visible']]);
  assert.equal(state.turns.at(-1).confirmStop,undefined);
});

test('a refreshed attempt with the same ID does not inherit the previous owner completion',async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  state.threadRuntimeStatus={type:'active'};
  client.rpc=async(_method,{limit})=>({data:limit===1?[]:[{...draftTurn([question,answer('vis')],'inProgress'),startedAt:30}]});
  const turn={...draftTurn([],'failed'),startedAt:20,error:{message:'network timeout'}};
  client.applyWatchedEvent('chat',state,{method:'turn/completed',params:{turn}});
  await client.refresh('chat');
  assert.equal(window().ownerWorking,true);
  assert.equal(window().turns.at(-1).failureReason,'');
  assert.equal(window().turns.at(-1).timeline.at(-1).text,'vis');
  assert.equal(client.applyWatchedEvent('chat',state,{method:'turn/started',params:{
    turn:{...draftTurn([],'inProgress'),startedAt:30}
  }}),true);
});

test('refresh preserves the retry only for the same active attempt',async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  applyNativeEvent(state,'turn/started',{turn:{...draftTurn([],'inProgress'),startedAt:20}});
  applyNativeEvent(state,'error',{turnId:'last',message:'network timeout',willRetry:true});
  for(const startedAt of [20,30]){
    client.rpc=async()=>({data:[{...draftTurn([question,answer('visible')],'inProgress'),startedAt}]});
    await client.refresh('chat');
    assert.equal(window().activity.label.includes('重试'),startedAt===20);
  }
});

test('supplementary reads fill a missing error but never replace a live failure or revive one after success',async t=>{
  for(const status of ['failed','completed'])for(const local of [false,true]){
    const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
    const stored={...draftTurn([question,answer('visible extended')],status),error:{message:'network timeout'}};
    client.rpc=async()=>({data:[local?{id:'last',status,localItems:true}:stored]});
    client.historyReader={rawTurns:async()=>[stored]};
    const turn=draftTurn([],status);
    if(status==='failed')turn.error={message:'quota exceeded'};
    applyNativeEvent(state,'turn/completed',{turn});
    await client.refreshCompletedTurn('chat','last');
    const latest=window().turns.at(-1);
    assert.equal(latest.timeline.at(-1).text,'visible extended');
    assert.equal(latest.failureReason,status==='failed'?'quota':'');
    if(status==='failed'){
      delete state.turns.at(-1).error;
      await client.refreshCompletedTurn('chat','last');
      assert.equal(window().turns.at(-1).failureReason,'network');
    }
  }
});

test('an error arriving during a history read is not replaced by the previous failure',async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  applyNativeEvent(state,'turn/completed',{turn:draftTurn([],'failed')});
  let release;
  client.rpc=async()=>new Promise(resolve=>{release=resolve;});
  const request=client.refresh('chat');
  client.applyWatchedEvent('chat',state,{method:'error',params:{turnId:'last',error:{message:'quota exceeded'}}});
  release({data:[{...draftTurn([question,answer('visible')],'failed'),error:{message:'network timeout'}}]});
  await request;
  assert.equal(window().turns.at(-1).failureReason,'quota');
});

test('the bridge never borrows a conflicting history detail for a classified owner failure',t=>{
  const {client,state,entry,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  entry.history=[{id:'last',status:'failed',failureReason:'network',failureDetail:'network timeout'}];
  applyNativeEvent(state,'turn/completed',{turn:{...draftTurn([],'failed'),error:{message:'{"code":"quota exceeded"}'}}});
  client.publish('chat');
  const latest=window().turns.at(-1);
  assert.equal(latest.failureReason,'quota');
  assert.equal(latest.failureDetail,'');
});

test('the bridge fills missing failure details only for matching confirmed attempts',t=>{
  const {client,state,entry,window}=recoveryFixture(t,[answer('visible')],'inProgress');
  entry.history=[{id:'last',status:'failed',startedAtMs:20000,failureReason:'network',failureDetail:'network timeout'}];
  for(const startedAt of [20,30]){
    applyNativeEvent(state,'turn/completed',{turn:{...draftTurn([],'failed'),startedAt}});
    client.publish('chat');
    assert.equal(window().turns.at(-1).failureDetail,startedAt===20?'network timeout':'');
  }
});

test('a pending owner body cannot be refilled from a cached attempt with another start',async t=>{
  const {client,entry,state,window}=recoveryFixture(t,[]);
  state.turns=[];
  const stale={...draftTurn([question,answer('old')]),startedAt:10};
  entry.history=[{id:'last',startedAtMs:10000,input:'question',agentMessages:['old'],usage:{total:7},
    timeline:[{type:'message',id:'a',text:'old'}],toolResults:[{type:'commandExecution',id:'tool'}]}];
  client.historyReader={rawTurns:async()=>[stale]};
  client.rpc=async()=>({data:[{id:'last',startedAt:20,status:'completed',localItems:true,
    itemCount:2,replyId:'a',replyLength:3}]});
  await client.refresh('chat');
  const latest=window().turns.at(-1);
  assert.equal(latest.replyPending,true);
  assert.deepEqual(latest.timeline,[]);
  assert.deepEqual(latest.agentMessages,[]);
  assert.deepEqual(latest.toolResults,[]);
  assert.ok(!latest.input && !latest.usage);
  client.historyReader={rawTurns:async()=>[{...draftTurn([question,answer('new')]),startedAt:20}]};
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).timeline.at(-1).text,'new');
});

test('history projection keeps the precise owner start for attempts in the same second',async t=>{
  const {client,entry,state,window}=recoveryFixture(t,[]);
  state.turns=[];
  const history=new HistoryReader('unused');
  entry.history=history.projectTurns([{...draftTurn([question,answer('old')]),startedAt:10,turnStartedAtMs:10100}]);
  client.rpc=async()=>({data:[{...draftTurn([],'inProgress'),startedAt:10,turnStartedAtMs:10200}]});
  await client.refresh('chat');
  assert.equal(entry.history[0].startedAtMs,10100);
  assert.deepEqual(window().turns.at(-1).timeline,[]);
  client.rpc=async()=>({data:[{...draftTurn([],'inProgress'),turnStartedAtMs:10100}]});
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).timeline.at(-1).text,'old');
});

test('local hydration without an owner timestamp still checks the known live start',async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('live')],'inProgress');
  applyNativeEvent(state,'turn/completed',{turn:{...draftTurn([]),startedAt:20}});
  client.rpc=async()=>({data:[{id:'last',status:'completed',localItems:true,itemCount:2,replyId:'a',replyLength:8}]});
  client.historyReader={rawTurns:async()=>[{...draftTurn([question,answer('live old')]),startedAt:10}]};
  await client.refresh('chat');
  const latest=window().turns.at(-1);
  assert.equal(latest.timeline.at(-1).text,'live');
  assert.equal(latest.startedAtMs,20000);
  assert.equal(latest.replyPending,true);
  await client.refreshAfterEdit('chat');
  assert.equal(window().turns.at(-1).timeline.at(-1).text,'live old');
});

test('a new watched start can reuse an ended ID without carrying its body or outcome',t=>{
  const {client,state,window}=recoveryFixture(t,[answer('previous')],'inProgress');
  client.rpc=async()=>({data:[]});
  const ended={...draftTurn([],'failed'),startedAt:10,durationMs:800,error:{message:'network timeout'}};
  const event=(method,turn)=>client.applyWatchedEvent('chat',state,{method,params:{turn}});
  event('turn/completed',ended);
  const start={...draftTurn([answer('next')],'inProgress'),startedAt:20};
  assert.equal(event('turn/started',{...start,startedAt:10}),false);
  assert.equal(event('turn/started',start),true);
  assert.equal(event('turn/completed',ended),false);
  client.publish('chat');
  const latest=window().turns.at(-1);
  assert.equal(latest.status,'inProgress');
  assert.equal(latest.durationMs,undefined);
  assert.equal(latest.failureReason,'');
  assert.deepEqual(latest.timeline.map(row=>row.text),['next']);
});

test('a sparse completion for another attempt cannot inherit old items or parameters',t=>{
  const {client,state,window}=recoveryFixture(t,[answer('previous')],'inProgress');
  applyNativeEvent(state,'turn/started',{turn:{...draftTurn([],'inProgress'),startedAt:10,params:{input:question.content}}});
  applyNativeEvent(state,'turn/completed',{turn:{...draftTurn([]),startedAt:20}});
  client.publish('chat');
  const latest=window().turns.at(-1);
  assert.equal(latest.startedAtMs,20000);
  assert.deepEqual(latest.timeline,[]);
  assert.ok(!latest.input);
});

test('a delayed error carrying the previous start cannot settle the current retry or compaction',async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('live')],'inProgress');
  applyNativeEvent(state,'turn/started',{turn:{...draftTurn([],'inProgress'),startedAt:20}});
  client.rpc=async()=>({data:[draftTurn([question,answer('live')],'inProgress')]});
  await client.refresh('chat');
  state.compaction={status:'inProgress',turnId:'last'};
  applyNativeEvent(state,'error',{turnId:'last',willRetry:true,message:'network timeout'});
  const epoch=state.timelineEpoch;
  assert.equal(applyNativeEvent(state,'error',{turn:{id:'last',startedAt:10},message:'quota exceeded'}),false);
  assert.equal(state.timelineEpoch,epoch);
  assert.equal(state.compaction.status,'inProgress');
  client.publish('chat');
  assert.match(window().activity.label,/重试/);
  assert.equal(applyNativeEvent(state,'error',{turn:{id:'last',startedAt:20},message:'quota exceeded'}),true);
  assert.equal(state.compaction.status,'failed');
});

test('estimated starts preserve compatible history and remain estimates in background summaries',t=>{
  const {client,entry,state,window}=recoveryFixture(t,[],'inProgress');
  entry.history=[{id:'last',startedAtMs:10000,agentMessages:['history']}];
  client.publish('chat');
  const latest=window().turns.at(-1);
  assert.deepEqual(latest.agentMessages,['history']);
  assert.equal(latest.startEstimated,true);
  const background=prioritizeThreads([{id:'other'},{id:'chat',turns:[latest]}],'other')[1].turns[0];
  assert.equal(background.startEstimated,true);
  applyNativeEvent(state,'turn/started',{turn:{...draftTurn([],'inProgress'),startedAt:10}});
  client.publish('chat');
  assert.equal(window().turns.at(-1).startEstimated,undefined);
  assert.deepEqual(window().turns.at(-1).agentMessages,['history']);
});

test('a watched reply buffered before the first window survives a disjoint older history',async t=>{
  const client=new ModernDesktopClient({descriptorPath:'unused'});
  t.after(()=>client.close());
  client.http=async()=>({});
  client.bufferPendingEvent('chat',{method:'item/agentMessage/delta',params:{turnId:'last',itemId:'a',delta:'on screen'}});
  client.rpc=async method=>method==='thread/read'?{thread:{id:'chat',status:{type:'active'}}}
    :{data:[{id:'old',status:'completed',items:[]}]};
  client.refreshQueue=async()=>{};
  const tips=[];
  client.on('threadState',({change})=>tips.push(change.conversationState.turns.at(-1)?.items.at(-1)?.text));
  await client.followThread('chat');
  await client.loads.get('chat');
  assert.deepEqual(tips,['on screen','on screen']);
  assert.deepEqual(client.states.get('chat').turns.map(turn=>turn.turnId),['old','last']);
});

test('supplementary local history cannot replace an unrelated newer body with the same item ID',async t=>{
  const {client,replies}=recoveryFixture(t,[answer('revised and visible')]);
  client.rpc=async()=>({data:[{id:'last',status:'completed',localItems:true}]});
  client.historyReader={rawTurns:async()=>[draftTurn([question,answer('earlier draft')])]};
  await client.refreshCompletedTurn('chat','last');
  assert.deepEqual(replies(),[['a','revised and visible']]);
  await client.refresh('chat');
  assert.deepEqual(replies(),[['a','revised and visible']]);
});

test('replayed starts and empty completion events retain the streamed body',()=>{
  const state={turns:[]};
  applyNativeEvent(state,'turn/started',{turn:draftTurn([question],'inProgress')});
  applyNativeEvent(state,'item/agentMessage/delta',{turnId:'last',itemId:'a',delta:'already visible'});
  applyNativeEvent(state,'turn/started',{turn:draftTurn([question],'inProgress')});
  for(const method of ['item/started','item/completed']){
    applyNativeEvent(state,method,{turnId:'last',item:answer('')});
    assert.equal(state.turns[0].items.at(-1).text,'already visible');
  }
  applyNativeEvent(state,'turn/completed',{turn:draftTurn([answer('')])});
  assert.equal(state.turns[0].items.at(-1).text,'already visible');
});

test('a confirmed edit can shorten or clear the same reply even with a cached copy',async t=>{
  const {client,entry,state,replies}=recoveryFixture(t,[answer('complete body')]);
  entry.history=[{id:'last',timeline:[{type:'message',id:'a',text:'complete body'}],agentMessages:['complete body']}];
  for(const body of ['complete','']){
    client.rpc=async()=>({data:[draftTurn(body?[question,answer(body)]:[])]});
    client.applyWatchedEvent('chat',state,{method:'lan/refresh',params:{threadId:'chat',historyReplaced:true}});
    await client.loads.get('chat');
    assert.deepEqual(replies(),body?[['a',body]]:[]);
  }
});

test('pending windows deduplicate each other but cannot suppress the first confirmed body',()=>{
  const row={id:'chat',ready:true,ownerPending:true,historyReady:true,turns:[{id:'t',status:'completed',agentMessages:['body']}]};
  const first=mobileStateWindow([row],null,1,'');
  const next=mobileStateWindow([row],first.baseline,2,'1');
  assert.deepEqual(next.payload.threads[0].turns,[]);
  const confirmed=mobileStateWindow([{...row,ownerPending:false}],next.baseline,3,'2');
  assert.deepEqual(confirmed.payload.threads[0].turns,row.turns);
  assert.deepEqual(confirmed.payload.threads[0].turnOrder,['t']);
});

test('a revert invalidates an older read before any transient frame can be published',async t=>{
  const {client,state,window}=recoveryFixture(t,[answer('visible')]);
  let release;
  const frames=[];
  client.on('threadState',()=>frames.push(window().turns.map(turn=>turn.id)));
  client.rpc=async()=>new Promise(resolve=>{release=resolve;});
  const ordinary=client.refresh('chat');
  client.rpc=async()=>({data:[]});
  const edit=client.refreshAfterEdit('chat');
  release({data:[{id:'obsolete',items:[],status:'completed'}]});
  await Promise.all([ordinary,edit]);
  assert.deepEqual(frames,[[]]);
  assert.deepEqual(state.turns,[]);
});

test('reconnect does not publish cached history as authoritative before the owner read',async t=>{
  const {client,entry,window}=recoveryFixture(t,[answer('still visible')]);
  client.http=async()=>({});
  let release;
  client.rpc=async method=>method==='thread/read'?{thread:{id:'chat',status:{type:'idle'}}}
    :new Promise(resolve=>{release=resolve;});
  entry.history=[{id:'old',status:'completed',timeline:[]}];
  await client.followThread('chat');
  assert.equal(window().ownerPending,true);
  assert.equal(window().turnOrder,undefined);
  entry.history=Array.from({length:7},(_,i)=>({id:`h${i}`,status:'completed'}));
  assert.equal(window().recentTurnOrder,undefined);
  release({data:[draftTurn([question,answer('still visible')])]});
  await client.loads.get('chat');
  assert.deepEqual(window().turnOrder,['last']);
});

function reconnectFixture(t) {
  const old = {id:'old',status:'completed',items:[question,answer('previous')]};
  let data = [draftTurn([question,answer('already visible')],'inProgress'),old];
  let runtime = 'active';
  const bridge = new DesktopBridge([{id:'chat'}], {
    clientFactory:options => {
      const client = new ModernDesktopClient(options);
      client.connect = async () => {client.initialized = true;};
      client.http = async () => ({});
      client.refreshQueue = async () => {};
      client.rpc = async (method,params) => {
        if (method === 'thread/read') return {thread:{id:'chat',status:{type:runtime}}};
        assert.equal(method,'thread/turns/list');
        if (typeof data === 'function') return data(params);
        return {data:structuredClone(data)};
      };
      return client;
    },
  });
  bridge.refreshTurnMetrics = async () => {};
  t.after(() => bridge.close());
  const connect = async () => {
    await bridge.connect();
    await bridge.client.loads.get('chat');
    await bridge.entries.get('chat').liveExtrasLoad;
  };
  const disconnect = () => {
    bridge.client.initialized = false;
    bridge.client.emit('disconnected');
  };
  const frame = () => mobileStateWindow(prioritizeThreads(bridge.snapshot(),'chat'),null,1,'',true).payload.threads[0];
  return {bridge,connect,disconnect,frame,old,setData:turns => {data = turns;},setRuntime:value => {runtime = value;}};
}

test('idle reconnection and later polls retain a completed turn through truncated stop snapshots',async t => {
  const {bridge,connect,disconnect,frame,old,setData,setRuntime} = reconnectFixture(t);
  setRuntime('idle');
  const first = {...answer('commentary'),id:'first'};
  setData([draftTurn([question,first,answer('already visible')]),old]);
  await connect();
  disconnect();
  setData([draftTurn([question,first],'interrupted'),old]);
  await connect();
  assert.equal(frame().turns.at(-1).status,'completed');
  for (const items of [[question,first,answer('already')],[question],[]]) {
    setData([draftTurn(items,'cancelled'),old]);
    await bridge.client.refresh('chat');
    const turn = frame().turns.at(-1);
    assert.equal(turn.status,'completed');
    assert.deepEqual(turn.timeline.filter(item=>item.type==='message').map(item=>item.text),['commentary','already visible']);
  }
  setData([{...draftTurn([question,answer('already')],'interrupted'),startedAt:30},old]);
  await bridge.client.refreshAfterEdit('chat');
  assert.equal(frame().turns.at(-1).status,'interrupted');
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already');
});

test('resuming shows fresh deltas while the window is pending and keeps a completion ahead of a stale read', async t => {
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  const started = Promise.withResolvers(), history = Promise.withResolvers();
  setData(({limit}) => {
    if (limit === 1) return {data:[]};
    started.resolve();
    return history.promise;
  });
  const reconnecting = connect();
  await started.promise;
  const client = bridge.client, state = client.states.get('chat');
  client.applyWatchedEvent('chat',state,{method:'item/agentMessage/delta',
    params:{turnId:'last',itemId:'a',delta:' more'}});
  client.publish('chat');
  assert.equal(frame().ready,false);
  assert.equal(frame().activeTurnId,'');
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible more');
  client.applyWatchedEvent('chat',state,{method:'turn/completed',params:{turn:draftTurn([])}});
  history.resolve({data:[draftTurn([question,answer('already visible')],'inProgress')]});
  await reconnecting;
  assert.equal(frame().ready,true);
  assert.equal(frame().turns.at(-1).status,'completed');
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible more');
});

test('a completion buffered before thread/read cannot be reopened by the reconnect window',async t => {
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  setData([draftTurn([question,answer('already visible')],'inProgress')]);
  const reconnecting = connect();
  bridge.client.bufferPendingEvent('chat',{method:'turn/completed',params:{turn:draftTurn([])}});
  await reconnecting;
  assert.equal(frame().turns.at(-1).status,'completed');
  assert.equal(frame().activeTurnId,'');
});

test('the reconnect window fills a gap before a buffered delta without losing either part',async t => {
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  const full = 'already visible during outage and now';
  setData([draftTurn([question,answer(full)],'inProgress')]);
  const reconnecting = connect();
  bridge.client.bufferPendingEvent('chat',{method:'item/agentMessage/delta',
    params:{turnId:'last',itemId:'a',delta:' and now'}});
  await reconnecting;
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,full);
  const client = bridge.client;
  client.applyWatchedEvent('chat',client.states.get('chat'),{method:'turn/completed',
    params:{turn:draftTurn([answer('already visible')])}});
  client.publish('chat');
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,full);
  assert.equal(frame().turns.at(-1).status,'completed');
});

test('two identical deltas survive a reconnect read that includes only the first one',async t => {
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  setData([draftTurn([question,answer('already visible again')],'inProgress')]);
  const reconnecting = connect();
  for (const sequence of [1,2]) {
    bridge.client.bufferPendingEvent('chat',{sequence,method:'item/agentMessage/delta',
      params:{turnId:'last',itemId:'a',delta:' again'}});
  }
  await reconnecting;
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible again again');
});

test('a reconnect edit clears old messages immediately and advances the phone history revision',async t => {
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  setData([draftTurn([question,answer('already')],'inProgress')]);
  const reconnecting = connect();
  bridge.client.bufferPendingEvent('chat',{method:'lan/refresh',params:{threadId:'chat',historyReplaced:true}});
  await reconnecting;
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already');
  assert.equal(frame().historyRevision,1);
  setData([]);
  await bridge.client.refreshAfterEdit('chat');
  assert.deepEqual(frame().turnOrder,[]);
  assert.equal(frame().historyRevision,2);
});

test('a delta during an explicit replacement never appends to the pre-edit copy',async t => {
  const {client,state,replies} = recoveryFixture(t,[answer('pre-edit')],'inProgress');
  const history = Promise.withResolvers();
  client.rpc = () => history.promise;
  const editing = client.refreshAfterEdit('chat');
  client.applyWatchedEvent('chat',state,{method:'item/agentMessage/delta',
    params:{turnId:'last',itemId:'a',delta:'new'}});
  history.resolve({data:[draftTurn([question,answer('new')],'inProgress')]});
  await editing;
  assert.deepEqual(replies(),[['a','new']]);
});

test('active missing tails are read-only and receive one catch-up without waiting for an idle event',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const {bridge,connect,disconnect,frame,old,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  setData([old]);
  await connect();
  assert.equal(frame().writable,false);
  assert.equal(frame().activeTurnId,'');
  assert.equal(frame().ownerPending,true);
  let reads = 0;
  setData(() => {
    reads++;
    return {data:[draftTurn([question,answer('already visible now')],'inProgress'),old]};
  });
  t.mock.timers.tick(5000);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(reads,1);
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible now');
  assert.equal(frame().writable,true);
  assert.equal(frame().activeTurnId,'last');
  assert.equal(frame().ownerPending,false);
});

test('reopening a chat keeps the missing tail read-only until the new watch catches up',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const {bridge,connect,disconnect,frame,old,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  setData([old]);
  await connect();
  const started = Promise.withResolvers(), window = Promise.withResolvers();
  setData(() => { started.resolve(); return window.promise; });
  await bridge.openThread('chat');
  await started.promise;
  const before = frame();
  window.resolve({data:[old]});
  await new Promise(resolve => setImmediate(resolve));
  for (const row of [before,frame()]) {
    assert.equal(row.writable,false);
    assert.equal(row.activeTurnId,'');
    assert.equal(row.turns.at(-1).timeline.at(-1).text,'already visible');
  }
  await assert.rejects(bridge.command('chat',{op:'interrupt',turnId:'last'}),/聊天尚未就绪/);
  let reads = 0;
  setData(() => {
    reads++;
    return {data:[draftTurn([question,answer('already visible now')],'inProgress'),old]};
  });
  t.mock.timers.tick(3000);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(reads,1);
  assert.equal(frame().writable,true);
  assert.equal(frame().activeTurnId,'last');
});

for (const phase of ['reconnect','catch-up']) {
  test(`an older turn update during ${phase} cannot confirm a missing completed reply`,async t => {
    t.mock.timers.enable({apis:['setTimeout']});
    const {bridge,connect,disconnect,frame,old,setData,setRuntime} = reconnectFixture(t);
    setData([draftTurn([question,answer('visible final answer')]),old]);
    await connect();
    disconnect();
    setRuntime('idle');
    setData([old]);
    if (phase === 'catch-up') await connect();
    const started = Promise.withResolvers(), window = Promise.withResolvers();
    setData(() => { started.resolve(); return window.promise; });
    const connecting = phase === 'reconnect' ? connect() : null;
    if (!connecting) t.mock.timers.tick(3000);
    await started.promise;
    const client = bridge.client;
    client.applyWatchedEvent('chat',client.states.get('chat'),{method:'item/completed',
      params:{turnId:'old',item:{id:'tool',type:'commandExecution',status:'completed'}}});
    window.resolve({data:[old]});
    await connecting;
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(frame().turns.at(-1).timeline.at(-1).text,'visible final answer');
    assert.equal(frame().writable,false);
    assert.equal(frame().turnOrder,undefined);
    setData([old]);
    t.mock.timers.tick(3000);
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(frame().turnOrder,['old']);
    assert.equal(frame().writable,true);
  });
}

test('an older attempt with the same turn ID cannot restore write access during recovery',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const {bridge,connect,disconnect,frame,old,setData} = reconnectFixture(t);
  setData([{...draftTurn([question,answer('visible final answer')]),startedAt:20},old]);
  await connect();
  disconnect();
  const started = Promise.withResolvers(), window = Promise.withResolvers();
  setData(() => { started.resolve(); return window.promise; });
  const reconnecting = connect();
  await started.promise;
  const client = bridge.client, state = client.states.get('chat');
  const previous = {id:'last',startedAt:10};
  client.applyWatchedEvent('chat',state,{method:'item/completed',
    params:{turnId:'last',turn:previous,
      item:{id:'old-tool',type:'commandExecution',status:'completed'}}});
  window.resolve({data:[old]});
  await reconnecting;
  const pending = frame();
  const last = pending.turns.at(-1);
  assert.equal(last.timeline.find(row => row.id==='a').text,'visible final answer');
  assert.deepEqual(last.toolResults,[]);
  assert.equal(pending.writable,false);
  assert.equal(pending.ownerPending,true);
  assert.equal(pending.turnOrder,undefined);

  const delta = turn => client.applyWatchedEvent('chat',state,{method:'item/agentMessage/delta',
    params:{turnId:'last',turn,itemId:'a',delta:' more'}});
  assert.equal(delta(previous),false);
  client.publish('chat');
  assert.equal(frame().writable,false);
  await assert.rejects(bridge.command('chat',{op:'interrupt',turnId:'last'}),/聊天尚未就绪/);
  assert.equal(delta({id:'last',turnStartedAtMs:20000}),true);
  client.publish('chat');
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'visible final answer more');
  assert.equal(frame().writable,true);
});

test('a replay outside the retained window cannot become the new tip during recovery',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  setData([{...draftTurn([question,answer('visible')]),startedAt:20}]);
  await connect();
  disconnect();
  setData([]);
  await connect();
  const client = bridge.client, state = client.states.get('chat');
  const start = (id,startedAt) => client.applyWatchedEvent('chat',state,{method:'turn/started',
    params:{turn:{id,startedAt,status:'inProgress',items:[]}}});
  assert.equal(start('earlier',10),false);
  assert.equal(client.applyWatchedEvent('chat',state,{method:'item/completed',
    params:{turnId:'earlier',turn:{id:'earlier',startedAt:10},item:{id:'tool',type:'commandExecution'}}}),false);
  client.publish('chat');
  assert.equal(frame().turns.at(-1).id,'last');
  assert.equal(frame().writable,false);
  assert.equal(client.applyWatchedEvent('chat',state,{method:'item/started',
    params:{turnId:'next',turn:{id:'next',startedAt:30},item:{id:'new-tool',type:'commandExecution'}}}),true);
  assert.equal(start('next',25),false);
  assert.equal(start('next',30),true);
  client.publish('chat');
  assert.equal(frame().activeTurnId,'next');
  assert.equal(frame().turns.at(-1).startedAtMs,30000);
  assert.equal(frame().writable,true);
});

test('an older window reusing the tip ID requires a stable idle attempt before pruning',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  const attempt = (startedAt,text) => ({...draftTurn([question,answer(text)]),startedAt});
  setData([attempt(20,'visible')]);
  await connect();
  disconnect();
  setData([attempt(10,'old')]);
  await connect();
  assert.equal(frame().writable,false);
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'visible');

  const client = bridge.client;
  client.applyWatchedEvent('chat',client.states.get('chat'),{method:'thread/status/changed',params:{status:{type:'idle'}}});
  setData([attempt(11,'revised')]);
  t.mock.timers.tick(3000);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(frame().writable,false);
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'visible');
  t.mock.timers.tick(3000);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(frame().writable,true);
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'revised');
});

test('a full retained window survives repeated disjoint older reads while active',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  const recent = Array.from({length:50},(_,i) => ({
    id:`recent-${i}`,startedAt:200-i,status:'completed',items:[question,answer(`reply ${i}`)],
  }));
  setData(recent);
  await connect();
  disconnect();
  setData([{id:'earlier',startedAt:100,status:'completed',items:[]}]);
  await connect();
  assert.equal(frame().writable,false);
  t.mock.timers.tick(3000);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(frame().turns.at(-1).id,'recent-0');
  assert.equal(frame().recentTurnOrder,undefined);
  assert.equal(frame().writable,false);
  setData(recent);
  await bridge.client.refresh('chat');
  assert.equal(frame().writable,true);
  assert.equal(frame().recentTurnOrder.at(-1),'recent-0');
});

test('a pending catch-up keeps the completed body when only a prefix reappears',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const {bridge,connect,disconnect,frame,old,setData} = reconnectFixture(t);
  setData([draftTurn([question,answer('visible final answer')]),old]);
  await connect();
  disconnect();
  setData([old]);
  await connect();
  setData([draftTurn([question,answer('visible')]),old]);
  t.mock.timers.tick(3000);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'visible final answer');
  assert.equal(frame().writable,true);
  await bridge.client.refresh('chat');
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'visible final answer');
});

test('a read begun while active cannot prune the missing tail on a late idle event',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const {bridge,connect,disconnect,frame,old,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  setData([old]);
  await connect();
  const started = Promise.withResolvers(), window = Promise.withResolvers();
  setData(() => { started.resolve(); return window.promise; });
  t.mock.timers.tick(3000);
  await started.promise;
  const client = bridge.client;
  client.applyWatchedEvent('chat',client.states.get('chat'),{method:'thread/status/changed',params:{status:{type:'idle'}}});
  window.resolve({data:[old]});
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(frame().turns.at(-1).id,'last');
  assert.equal(frame().writable,false);
  setData([old]);
  t.mock.timers.tick(3000);
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(frame().turnOrder,['old']);
});

for (const runtime of ['active','idle']) {
  test(`a transient ${runtime} tail read failure recovers without a new event or watch`,async t => {
    t.mock.timers.enable({apis:['setTimeout']});
    const {bridge,connect,disconnect,frame,old,setData,setRuntime} = reconnectFixture(t);
    await connect();
    disconnect();
    setRuntime(runtime);
    setData([old]);
    await connect();
    const state = bridge.client.states.get('chat');
    let reads = 0;
    setData(() => {
      if (++reads === 1) throw Error('temporary read failure');
      return {data:[draftTurn([question,answer('already visible now')]),old]};
    });
    t.mock.timers.tick(3000);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(frame().writable,false);
    assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible');
    t.mock.timers.tick(3000);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(reads,2);
    assert.equal(bridge.client.states.get('chat'),state);
    assert.equal(frame().writable,true);
    assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible now');
  });
}

test('two failed tail reads repair only the affected watch and keep the prior reply',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  const {bridge,connect,disconnect,frame,old,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  setData([old]);
  await connect();
  const client = bridge.client;
  const repaired = [];
  client.on('protocolMismatch',({conversationId}) => repaired.push(conversationId));
  let reads = 0;
  setData(() => {
    if (++reads <= 2) throw Error('read timeout');
    return {data:[draftTurn([question,answer('already')],'inProgress'),old]};
  });
  for (let i=0; i<2; i++) {
    t.mock.timers.tick(3000);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible');
  }
  assert.deepEqual(repaired,['chat']);
  assert.equal(reads,3);
  assert.equal(bridge.client,client);
  assert.equal(frame().writable,true);
});

test('a failed reconnect read retains the last frame and accepts a guarded retry',async t => {
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  await connect();
  disconnect();
  setData(() => {throw Error('read timeout');});
  await connect();
  assert.equal(frame().ready,false);
  assert.equal(frame().liveSyncStatus,'retrying');
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible');
  setData([draftTurn([question,answer('already visible now')])]);
  await bridge.hydrate(bridge.entries.get('chat'),bridge.generation);
  assert.equal(frame().ready,true);
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible now');
});

test('an idle owner can confirm a missing tail, while a new event cancels that confirmation',async t => {
  t.mock.timers.enable({apis:['setTimeout']});
  for (const continued of [false,true]) {
    const {bridge,connect,disconnect,frame,old,setData,setRuntime} = reconnectFixture(t);
    await connect();
    disconnect();
    setRuntime('idle');
    setData([old]);
    await connect();
    assert.equal(frame().turns.at(-1).id,'last');
    assert.equal(frame().activeTurnId,'');
    const client = bridge.client;
    if (continued) {
      client.applyWatchedEvent('chat',client.states.get('chat'),{method:'item/agentMessage/delta',
        params:{turnId:'last',itemId:'a',delta:' more'}});
      client.publish('chat');
    }
    t.mock.timers.tick(5000);
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(frame().turns.at(-1).id,continued ? 'last' : 'old');
    if (continued) assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible more');
    bridge.close();
  }
});

test('a revert during resumption wins even if its first replacement read fails',async t => {
  const {bridge,connect,disconnect,frame,setData,old} = reconnectFixture(t);
  await connect();
  disconnect();
  const started = Promise.withResolvers(), history = Promise.withResolvers();
  setData(() => {started.resolve();return history.promise;});
  const reconnecting = connect();
  await started.promise;
  const client = bridge.client;
  setData(() => {throw Error('interrupted read');});
  client.applyWatchedEvent('chat',client.states.get('chat'),{method:'thread/reverted',params:{threadId:'chat'}});
  history.resolve({data:[draftTurn([question,answer('obsolete')])]});
  await reconnecting;
  assert.equal(frame().ready,false);
  setData([old]);
  await bridge.hydrate(bridge.entries.get('chat'),bridge.generation);
  assert.deepEqual(frame().turnOrder,['old']);
});

for (const disconnected of [false,true]) {
  test(`replacement survives a failed read and ${disconnected ? 'new connection' : 'single chat repair'}`,async t => {
    const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
    await connect();
    const client = bridge.client;
    const read = Promise.withResolvers();
    setData(() => read.promise);
    client.applyWatchedEvent('chat',client.states.get('chat'),{method:'thread/reverted',params:{threadId:'chat'}});
    assert.equal(frame().ready,false);
    assert.equal(frame().activeTurnId,'');
    if (disconnected) disconnect();
    setData([draftTurn([question,answer('already')],'inProgress')]);
    read.reject(Error('interrupted read'));
    await new Promise(resolve => setImmediate(resolve));
    if (disconnected) await connect();
    assert.equal(frame().ready,true);
    assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already');
    assert.equal(frame().historyRevision,1);
  });
}

test('a disconnected desktop cannot restore readiness with its delayed snapshot', async t => {
  const {bridge,connect,disconnect,frame} = reconnectFixture(t);
  await connect();
  disconnect();
  bridge.client.states.get('chat').turns = [];
  bridge.client.publish('chat');
  assert.equal(frame().ready,false);
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible');
});

for (const lag of ['prefix','no reply','missing turn']) {
  test(`a new desktop client keeps the visible reply through a lagging owner read (${lag})`, async t => {
    const {bridge,connect,disconnect,frame,old,setData} = reconnectFixture(t);
    await connect();
    const previous = bridge.client;
    assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible');
    disconnect();
    const items = lag === 'prefix' ? [question,answer('already')] : [question];
    setData(lag === 'missing turn' ? [old] : [draftTurn(items,'inProgress'),old]);
    const frames = [];
    bridge.on('changed', () => frames.push(frame()));
    await connect();
    assert.notEqual(bridge.client,previous);
    assert.equal(frame().ready,true);
    for (const row of frames) {
      assert.equal(row.turns.at(-1)?.timeline.at(-1)?.text,'already visible',row.liveSyncStage);
    }
    const client = bridge.client;
    const state = client.states.get('chat');
    client.applyWatchedEvent('chat',state,{method:'item/agentMessage/delta',
      params:{turnId:'last',itemId:'a',delta:' and more'}});
    client.publish('chat');
    assert.equal(frame().turns.at(-1).timeline.at(-1).text,'already visible and more');
    setData([draftTurn([question,answer('already visible and more')]),old]);
    await client.refresh('chat');
    assert.equal(frame().turns.at(-1).status,'completed');
    setData([old]);
    await client.refreshAfterEdit('chat');
    assert.deepEqual(frame().turnOrder,['old']);
  });
}

test('reconnection accepts the new attempt and leaves previous controls behind',async t => {
  const {bridge,connect,disconnect,frame,setData} = reconnectFixture(t);
  setData([{...draftTurn([question,answer('first')],'inProgress'),startedAt:10}]);
  await connect();
  const state = bridge.client.states.get('chat');
  state.requests = [{id:1,method:'item/commandExecution/requestApproval',params:{turnId:'last'}}];
  bridge.client.publish('chat');
  disconnect();
  setData([{...draftTurn([question,answer('f')],'inProgress'),startedAt:20}]);
  await connect();
  assert.equal(frame().turns.at(-1).timeline.at(-1).text,'f');
  assert.deepEqual(bridge.client.states.get('chat').requests,[]);
  assert.deepEqual(frame().approvals,[]);
});

test('a cold large-turn read marks only its body pending and retries once for the same tip',async t=>{
  t.mock.timers.enable({apis:['setTimeout']});
  const {client,window,state}=recoveryFixture(t,[]);
  state.turns=[];
  let count=0;
  const owner={id:'last',status:'completed',localItems:true,itemCount:2,replyId:'a',replyLength:14};
  client.rpc=async()=>({data:[{...owner}]});
  let body='short';
  client.historyReader={rawTurns:async()=>{count++;return [draftTurn([question,answer(body)])];}};
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).replyPending,true);
  assert.equal(window().turns.at(-1).status,'completed');
  t.mock.timers.tick(899);
  assert.equal(count,1);
  t.mock.timers.tick(1);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(count,2);
  t.mock.timers.tick(5000);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(count,2);
  body='visible answer';
  await client.refresh('chat');
  assert.equal(window().turns.at(-1).replyPending,undefined);
  assert.equal(window().turns.at(-1).timeline.at(-1).text,body);
  body='short';
  await client.refresh('chat');
  client.unfollowThread('chat');
  t.mock.timers.tick(1000);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(count,4);
});

test('a large desktop turn uses matching local items and live status',async t=>{
  const historyReader={rawTurns:async()=>[{id:'unrelated',items:[{id:'other'}]},{id:'big',status:'completed',items:[{id:'ok'}]}]};
  const client=new ModernDesktopClient({historyReader,descriptorPath:'unused'});
  t.after(()=>client.close());
  client.states.set('chat',{turns:[]});
  client.rpc=async method=>method==='thread/turns/list'?{data:[{id:'big',status:'inProgress',localItems:true}]}:{data:[]};
  await client.refresh('chat');
  const [turn]=client.states.get('chat').turns;
  assert.equal(turn.status,'inProgress');
  assert.deepEqual(turn.items,[{id:'ok'}]);
});

test('partial completion retains the user message and updates the assistant once',()=>{
  const state={turns:[{turnId:'t',status:'inProgress',items:[{id:'u',type:'userMessage'},{id:'a',text:'draft'}]}]};
  applyNativeEvent(state,'turn/completed',{turn:{id:'t',status:'completed',items:[{id:'a',text:'done'}]}});
  assert.deepEqual(state.turns[0].items,[{id:'u',type:'userMessage'},{id:'a',text:'done'}]);
});

test('empty completion payloads retain streamed summary text across parts',()=>{
  const state={turns:[]};
  const item={type:'reasoning',id:'r',summary:[{text:'first'}]};
  applyNativeEvent(state,'item/started',{turnId:'t',item});
  applyNativeEvent(state,'item/reasoning/summaryTextDelta',{turnId:'t',itemId:'r',summaryIndex:0,delta:' part'});
  applyNativeEvent(state,'item/reasoning/summaryTextDelta',{turnId:'t',itemId:'r',summaryIndex:1,delta:'second'});
  applyNativeEvent(state,'item/completed',{turnId:'t',item:{type:'reasoning',id:'r',summary:[]}});
  assert.deepEqual(state.turns[0].items[0].summary,['first part','second']);
});
