import test from 'node:test';
import assert from 'node:assert/strict';
import {ModernDesktopClient,applyNativeEvent} from '../server/modern-desktop.mjs';
import {DesktopBridge} from '../server/desktop-bridge.mjs';
import { turnTimeline } from '../server/turn-timeline.mjs';
import { summarizeThread } from '../server/thread-state.mjs';
import { findChatFile } from '../server/chat-files.mjs';
import http from 'node:http';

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
