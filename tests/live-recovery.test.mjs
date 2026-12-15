import test from 'node:test';
import assert from 'node:assert/strict';
import {ModernDesktopClient,applyNativeEvent} from '../server/modern-desktop.mjs';
import {DesktopBridge} from '../server/desktop-bridge.mjs';
import { turnTimeline } from '../server/turn-timeline.mjs';
import { summarizeThread } from '../server/thread-state.mjs';
import { findChatFile } from '../server/chat-files.mjs';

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
    {threadId:'local:chat',model:'example',phase:'waiting',autoRetries:2,attempts:4,relayName:'private',attemptDetails:[{message:'error token=private'}]},
    {threadId:'chat',model:'second'}];
  client.publishRequests(requests);
  assert.equal(bridge.thread('chat').requestStatus,undefined);
  bridge.entries.get('chat').ready=true;
  const first=bridge.thread('chat');
  assert.equal(first.requestStatus.phase,'waiting');
  assert.equal(first.requestStatus.model,'example');
  assert.equal(first.requestStatus.additional,1);
  assert.equal(first.requestStatus.autoRetries,2);
  assert.equal(first.requestStatus.relayName,undefined);
  assert.doesNotMatch(first.requestStatus.lastError,/private/);
  client.publishRequests(requests);
  assert.equal(bridge.thread('chat').requestStatus,first.requestStatus);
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
