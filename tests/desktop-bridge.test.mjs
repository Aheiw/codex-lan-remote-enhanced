import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { DesktopBridge } from '../server/desktop-bridge.mjs';
import { HistoryReader } from '../server/history-reader.mjs';
import { ChatCreator } from '../server/chat-creator.mjs';
import { mobileStateWindow } from '../server/state-sync.mjs';
import { registerUploadedFile, unregisterUploadedFile } from '../server/chat-files.mjs';
import {pendingQuestions} from '../server/user-questions.mjs';

test('native snapshots reuse only unchanged projections and invalidate history, edits and metrics', t => {
  const bridge = new DesktopBridge([{id:'chat'}]);
  t.after(() => bridge.close());
  const entry = bridge.entries.get('chat');
  entry.ready = true;
  const state = {id:'chat', canonicalWindow:true, turns:[
    {turnId:'a',status:'completed',items:[]},
    {turnId:'b',status:'inProgress',items:[{id:'m',type:'agentMessage',text:'start'}]},
  ]};
  const publish = revision => {
    entry.store.apply({type:'snapshot', revision, conversationState:state});
    return bridge.thread('chat');
  };
  const first = publish(1);
  const base = mobileStateWindow([first], null, 1);
  state.turns[1].items[0].text += ' next';
  assert.equal(entry.store.state.turns[1].items[0].text, 'start');
  const second = publish(2);
  assert.equal(second.turns[0], first.turns[0]);
  assert.notEqual(second.turns[1], first.turns[1]);
  assert.deepEqual(mobileStateWindow([second], base.baseline, 2, '1').payload.threads[0].turns.map(t=>t.id), ['b']);
  entry.history = [{id:'a',input:'late history'}];
  assert.equal(bridge.thread('chat').turns[0].input, 'late history');
  entry.turnMetrics = new Map([['a',{total:42}]]);
  entry.metricsEpoch = 1;
  assert.equal(bridge.thread('chat').turns[0].usage.total, 42);
  state.turns[0].items.push({type:'userMessage',id:'u',content:[{type:'text',text:'edited'}]});
  assert.equal(publish(2).turns[0].input, 'edited');
  assert.equal(first.turns[0].input, undefined);
  state.turns.shift();
  assert.deepEqual(publish(3).turns.map(t=>t.id), ['b']);
});

test('a complete snapshot resolves usage once per live turn and trims in owner order', t => {
  const bridge = new DesktopBridge([{id:'chat'}]);
  t.after(() => bridge.close());
  const entry = bridge.entries.get('chat');
  entry.history = [{id:'stale'}, {id:'t2', input:'from history', usage:{total:1}}];
  entry.turnMetrics = new Map([['t2', {total:2}]]);
  const lookup = t.mock.method(entry.turnMetrics, 'get');
  const turns = Array.from({length:52}, (_, i) => ({turnId:`t${i}`, status:'completed', items:[]}));
  entry.store.apply({type:'snapshot', revision:1, conversationState:{canonicalWindow:true, turns}});
  const first = bridge.thread('chat').turns;
  assert.deepEqual(first.map(turn => turn.id), turns.slice(-50).map(turn => turn.turnId));
  assert.equal(lookup.mock.callCount(), turns.length);
  assert.ok(first.every(Object.isFrozen));
  assert.equal(first[0].input, 'from history');
  assert.equal(first[0].usage.total, 2);
  entry.turnMetrics.delete('t2');
  entry.metricsEpoch = 1;
  const next = bridge.thread('chat').turns;
  assert.equal(next[0].usage.total, 1);
  assert.equal(first[0].usage.total, 2);
  assert.equal(next[1], first[1]);
});

test('partial snapshots freeze historical rows without mutating or restoring replaced history', t => {
  const bridge = new DesktopBridge([{id:'chat'}]);
  t.after(() => bridge.close());
  const entry = bridge.entries.get('chat');
  const frozen = Object.freeze({id:'a', usage:{total:1}});
  const newer = {id:'b', input:'newer'};
  entry.history = [{id:'b',input:'older'}, frozen, newer, {id:'live',input:'old body'}];
  entry.turnMetrics = new Map([['a', {total:2}]]);
  const turns = [{turnId:'live', status:'completed', items:[]}];
  entry.store.apply({type:'snapshot', revision:1, conversationState:{turns}});
  const first = bridge.thread('chat').turns;
  assert.deepEqual(first.map(turn => turn.id), ['b','a','live']);
  assert.ok(first.every(Object.isFrozen));
  assert.equal(first[0].input, 'newer');
  assert.ok(!Object.isFrozen(newer));
  assert.equal(first[1].usage.total, 2);
  assert.equal(frozen.usage.total, 1);
  assert.equal(first[2].input, 'old body');
  entry.store.apply({type:'snapshot', revision:2, conversationState:{historyReplaced:true, turns}});
  const replaced = bridge.thread('chat').turns;
  assert.deepEqual(replaced.map(turn => turn.id), ['live']);
  assert.equal(replaced[0].input, undefined);
  assert.ok(Object.isFrozen(replaced[0]));
});

test('registering or removing a file refreshes unchanged attachment projections', t => {
  const bridge = new DesktopBridge([{id:'chat'}]);
  const file = {path:'D:/example/test-upload.bin', name:'test-upload.bin', kind:'document', id:'example'};
  t.after(() => { unregisterUploadedFile(file); bridge.close(); });
  bridge.entries.get('chat').store.apply({type:'snapshot', revision:1, conversationState:{
    turns:[{turnId:'a',items:[{id:'m',type:'agentMessage',text:`[file](${file.path})`}]}],
  }});
  const attachments = () => bridge.thread('chat').turns[0].timeline[0].files;
  assert.deepEqual(attachments(), []);
  registerUploadedFile(file);
  assert.equal(attachments()[0].uploadId, file.id);
  unregisterUploadedFile(file);
  assert.deepEqual(attachments(), []);
});

class Client extends EventEmitter {
  initialized = true;
  historyRequests = [];
  enabled = [];
  async connect() {}
  close() {}
  enableThreadControl(id) { this.enabled.push(id); }
  async discoverOwner(id) { if (id === 'closed') throw Error('No owner'); return 'owner'; }
  async followThread(id) {
    this.emit('threadState', { conversationId: id, change: { type: 'snapshot', revision: 1, conversationState: { turns: [{ turnId: 'saved-turn', status: 'completed', items: [] }], requests: [] } } });
  }
  async loadHistory(id) { this.historyRequests.push(id); }
}
const stored = [{ id: 'saved-turn', status: 'completed', input: 'old question', agentMessages: ['old answer'], toolResults: [] }];

test('an old inProgress flag cannot keep a finished chat busy or expose stale approvals and questions',async t=>{
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());await bridge.connect();
  const state={turns:[{turnId:'old',status:'inProgress',items:[{type:'agentMessage',id:'q',questions:[{title:'Old?'}]}]},{turnId:'latest',status:'completed',items:[]}],requests:[{id:3,method:'item/commandExecution/requestApproval',params:{turnId:'old'}},{id:4,method:'tool/requestUserInput',params:{turnId:'old',questions:[]}}]};
  client.emit('threadState',{conversationId:'active',change:{type:'snapshot',revision:2,conversationState:state}});
  const row=bridge.snapshot()[0];assert.equal(row.activeTurnId,'');assert.equal(row.activity,undefined);assert.deepEqual(row.approvals,[]);assert.deepEqual(row.questions,[]);
  let started=false;client.startTurn=async()=>{started=true;};await bridge.command('active',{op:'start',text:'next'});assert.equal(started,true);await assert.rejects(bridge.command('active',{op:'interrupt',turnId:'old'}),/变化/);
  state.turns[1].status='inProgress';client.emit('threadState',{conversationId:'active',change:{type:'snapshot',revision:3,conversationState:state}});assert.equal(bridge.snapshot()[0].activeTurnId,'latest');assert.ok(bridge.snapshot()[0].activity);
});

test('native FIFO preserves desktop queued messages and removal targets the live owner',async t=>{
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());let queue=[{id:'desktop',prompt:'first',submission:{status:'queued'}}],removed;
  bridge.historyReader.queuedMessages=async()=>structuredClone(queue);
  client.setQueuedFollowUps=async(id,messages,options)=>{assert.equal(id,'active');assert.equal(options.ownerId,'owner');queue=messages;client.emit('queuedMessages',{conversationId:id,messages});};
  client.removeQueuedMessage=async(...args)=>{removed=args;};await bridge.connect();
  await Promise.all([bridge.command('active',{op:'queue',text:'second'}),bridge.command('active',{op:'queue',text:'third'})]);
  assert.deepEqual(queue.map(row=>row.prompt),['first','second','third']);assert.equal(queue[1].submissionIntent,'queue');
  assert.deepEqual(bridge.snapshot()[0].queuedMessages.map(row=>row.text),['first','second','third']);
  await bridge.command('active',{op:'queue-remove',messageId:'desktop'});assert.deepEqual(removed,['active','desktop','owner']);await assert.rejects(bridge.command('active',{op:'queue-remove',messageId:'unknown'}),/变化/);
});
test('a long queue snapshot can be edited and sent without cutting the original text', async t => {
  const { bridge, client } = fixture([{id:'active'}]);
  t.after(() => bridge.close());
  let queue = [];
  const sent = [];
  client.refreshQueue = async () => structuredClone(queue);
  client.setQueuedFollowUps = async (id, messages) => {
    queue = messages;
    client.emit('queuedMessages', {conversationId:id, messages});
  };
  client.startTurn = async (_, text) => sent.push(text);
  client.removeQueuedMessage = async () => {};
  await bridge.connect();
  const text = '文'.repeat(15999) + '\u{20000}' + '尾部'.repeat(4096);
  const { messageId } = await bridge.command('active', {op:'queue', text});
  const read = () => bridge.snapshot()[0].queuedMessages[0].text;
  assert.equal(read().length, text.length);
  assert.equal(read(), text);
  const updated = `  ${read()}\n追加\n`;
  await bridge.command('active',{op:'queue-edit',messageId,text:updated});
  assert.equal(read(), updated);
  await bridge.command('active',{op:'queue-send-now',messageId});
  assert.deepEqual(sent, [updated]);
});

test('paused queues expose explicit resume and preserve the first queued submission identity',async t=>{
 const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
 client.refreshQueue=async()=>[{id:'first',prompt:'keep image attachment'},{id:'second',prompt:'next'}];client.resumeQueue=async(id,messageId)=>{assert.equal(id,'active');assert.equal(messageId,'first');};client.queueResumeAvailable=true;
 await bridge.connect();bridge.entries.get('active').nativeQueue=await client.refreshQueue();
 assert.equal(bridge.snapshot()[0].queueSupported,true);assert.equal(bridge.snapshot()[0].queueResumeSupported,true);
 await assert.rejects(bridge.command('active',{op:'queue-resume',messageId:'second'}),/首条已变化/);
 await bridge.command('active',{op:'queue-resume',messageId:'first'});
 client.queueResumeAvailable=false;assert.equal(bridge.snapshot()[0].queueResumeSupported,false);
});

test('new chat uses an authorized project directory without starting a task',async t=>{
  let created,shown;const {bridge}=fixture([],{allowSelectedChats:true,chatCreator:{create:async options=>{created=options;return{id:'new-chat',name:options.name};},show:async id=>{shown=id;}}});t.after(()=>bridge.close());
  bridge.historyReader.threadDirectories=new Map([['active','test-project']]);await bridge.connect();
  await assert.rejects(bridge.createThread({baseThreadId:'unknown',name:'new'}),/项目/);
  await assert.rejects(bridge.createThread({workspaceId:'D:/unknown'}),/工作区/);
  const result=await bridge.createThread({baseThreadId:'active',name:'phone chat'});assert.equal(created.cwd,'test-project');assert.equal(shown,'new-chat');assert.equal(result.id,'new-chat');assert.equal(bridge.snapshot().find(row=>row.id==='new-chat').ready,true);
});

test('new chat in an empty project resolves the desktop root and native project id',async t=>{
  let created;
  const {bridge}=fixture([],{allowSelectedChats:true,chatCreator:{create:async options=>{created=options;return{id:'new-chat',name:'New'};},show:async()=>{}}});
  t.after(()=>bridge.close());
  bridge.historyReader.workspaces=new Map([['empty',{id:'empty',nativeId:'native',name:'Empty',rootPaths:['D:/approved']}]]);
  await bridge.connect();
  await bridge.createThread({workspaceId:'empty',cwd:'D:/unapproved'});
  assert.equal(created.cwd,'D:/approved');
  assert.equal(created.projectId,'native');
  assert.equal((await bridge.catalog()).find(row=>row.id==='new-chat').workspaceId,'empty');
});

test('creating a chat refreshes just the authorized project, independent of slow chat lists and window launch', async t => {
  const project = {id:'p',name:'Project',rootPaths:['D:/approved']};
  let visible = true, root = 'D:/approved', writes = 0, launches = 0;
  const historyReader = new HistoryReader('unused', {sidebarReader:async()=>({
    _desktopCatalog:true, 'local-projects':visible ? {p:project} : {},
  })});
  historyReader.connect = async () => {};
  const reads = [];
  historyReader.request = async method => {
    reads.push(method);
    if (method === 'project/list') return {data:[{id:'native',name:'Project',roots:[{path:root}]}]};
    return {data:[]};
  };
  historyReader.turns = async () => [];
  const launched = Promise.withResolvers();
  const {bridge} = fixture([], {allowSelectedChats:true,historyReader,chatCreator:{
    create:async ({cwd,projectId}) => {
      writes++;
      assert.equal(cwd,project.rootPaths[0]);
      assert.equal(projectId,'native');
      return {id:'created',name:'New'};
    },
    show:async () => { launches++; await launched.promise; throw Error('window unavailable'); },
  }});
  t.after(()=>{ launched.resolve(); bridge.close(); });
  await bridge.connect();
  await bridge.catalog();
  reads.length = 0;
  visible = false;
  await assert.rejects(bridge.createThread({workspaceId:'p'}), /工作区/);
  visible = true;
  root = 'D:/other';
  await assert.rejects(bridge.createThread({workspaceId:'p'}), /工作区/);
  assert.equal(writes,0);
  root = 'D:/approved';
  const pending = bridge.createThread({workspaceId:'p'});
  assert.deepEqual(await Promise.race([pending,new Promise(resolve=>setImmediate(resolve))]), {id:'created',name:'New'});
  assert.deepEqual(reads, ['project/list','project/list','project/list']);
  assert.equal(launches,1);
  assert.equal(writes,1);
  assert.equal(bridge.hasThread('created'),true);
});

test('revoking a phone during creator initialization prevents thread/start', async () => {
  const creator = new ChatCreator('unused');
  let authorized = true, writes = 0;
  creator.runSession = async (client, prefix, run) => {
    authorized = false;
    return run(async () => { writes++; });
  };
  await assert.rejects(creator.create({cwd:'project'},()=>authorized), /撤销/);
  assert.equal(writes,0);
});

test('a lost start, title or project acknowledgement never retries the new chat', async () => {
  const creator=new ChatCreator('unused');
  const methods=['thread/start','thread/name/set','thread/metadata/update'];
  for (const failing of methods) {
    const calls=[];
    creator.runSession=async (client,prefix,run)=>run(async method=>{
      calls.push(method);
      if (method===failing) throw Error('connection lost');
      return {thread:{id:'019a0000-0000-7000-8000-000000000001'}};
    });
    await assert.rejects(creator.create({cwd:'project',projectId:'p'}), {reason:'OUTCOME_UNCONFIRMED'});
    assert.deepEqual(calls,methods.slice(0,methods.indexOf(failing)+1));
  }
});

test('a matching native ID cannot authorize a changed root or a removed project during initialization', async t => {
  const project={id:'p',name:'P',rootPaths:['D:/project']};
  const reader=new HistoryReader('unused',{sidebarReader:async()=>({_desktopCatalog:true,'local-projects':{p:project}})});
  reader.connect=async()=>{};
  let root=project.rootPaths[0];
  reader.request=async method=>({data:method==='project/list' ? [{id:'p',name:'P',roots:[{path:root}]}] : []});
  const creator=new ChatCreator('unused');
  let sessions=0;
  creator.runSession=async (client,prefix,run)=>{
    sessions++;
    reader.workspaces.clear();
    return run(()=>assert.fail('project was removed before thread/start'));
  };
  const {bridge}=fixture([],{historyReader:reader,allowSelectedChats:true,chatCreator:creator});
  t.after(()=>bridge.close());
  await bridge.catalog();
  root='D:/other';
  await assert.rejects(bridge.createThread({workspaceId:'p'}), /工作区/);
  assert.equal(sessions,0);
  root=project.rootPaths[0];
  await assert.rejects(bridge.createThread({workspaceId:'p'}), /工作区/);
  assert.equal(sessions,1);
});

test('project creation target must survive a fresh catalog read and device recheck', async t => {
  let writes = 0, reads = 0;
  const {bridge} = fixture([], {allowSelectedChats:true,chatCreator:{create:async()=>{ writes++; }}});
  t.after(()=>bridge.close());
  const project = {id:'p',nativeId:'native',name:'Project',rootPaths:['D:/approved']};
  let next = project, authorized = true;
  bridge.historyReader.list = async () => {
    reads++;
    if (next === 'error') throw Error('Unavailable');
    bridge.historyReader.workspaces = new Map(next ? [['p',next]] : []);
    return [];
  };
  await bridge.catalog();
  for (next of ['error', {...project,rootPaths:['D:/other']}, {...project,nativeId:'other'}, null]) {
    bridge.historyReader.workspaces = new Map([['p',project]]);
    await assert.rejects(bridge.createThread({workspaceId:'p'}), /工作区/);
  }
  next = project;
  await bridge.refreshCatalog({force:true});
  const pending = bridge.createThread({workspaceId:'p'}, () => authorized);
  authorized = false;
  await assert.rejects(pending, /撤销/);
  assert.equal(reads,7);
  assert.equal(writes,0);
});

test('sidebar reads live status only for permitted catalog rows without opening chats', async t => {
  const {bridge,client}=fixture([],{allowSelectedChats:true});
  t.after(()=>bridge.close());
  await bridge.connect();
  await bridge.catalog();
  const read=[];
  client.threadStatus=async id=>{read.push(id);return id==='other';};
  assert.deepEqual({...await bridge.sidebarStatus(['other','active','unknown'])},{active:false,other:true});
  assert.deepEqual(read.sort(),['active','other']);
  assert.equal(bridge.entries.size,0);
  assert.deepEqual(client.enabled,[]);
  assert.deepEqual(client.historyRequests,[]);
  client.threadStatus=async id=>{if (id==='active') throw Error('unavailable');return false;};
  assert.deepEqual({...await bridge.sidebarStatus(['other','active'])},{other:false});
  bridge.allowSelectedChats=false;
  assert.deepEqual({...await bridge.sidebarStatus(['other'])},{});
});

test('background history sync neither follows nor enables control for unopened chats',async t=>{
  const {bridge,client}=fixture([]);t.after(()=>bridge.close());await bridge.connect();
  const history=await bridge.history('other');assert.equal(history.ready,false);assert.equal(history.historyReady,true);assert.equal(history.writable,false);assert.equal(history.turns[0].input,'old question');
  assert.equal(bridge.entries.size,0);assert.deepEqual(client.enabled,[]);assert.deepEqual(client.historyRequests,[]);await assert.rejects(bridge.history('unknown'),/列表/);
});

test('desktop-completed input and requests from older turns never leave pending reply cards',()=>{
  const request={id:8,method:'tool/requestUserInput',params:{turnId:'active',questions:[{id:'answer',question:'Choose'}]}};
  const state={turns:[{turnId:'old',status:'inProgress',items:[{type:'agentMessage',id:'old-question',questions:[{title:'Historical'}]}]},{turnId:'active',status:'inProgress',items:[{type:'userInputResponse',requestId:8,completed:true}]}],requests:[request]};
  assert.deepEqual(pendingQuestions(state),[]);
  state.turns[1].items=[];assert.equal(pendingQuestions(state).length,1);
  request.params.turnId='old';assert.deepEqual(pendingQuestions(state),[]);
  state.turns.forEach(turn=>turn.status='interrupted');assert.deepEqual(pendingQuestions(state),[]);
});

test('one chat revision gap repairs only that subscription while another chat stays writable', async t => {
  const {bridge,client}=fixture([{id:'busy'},{id:'idle'}]);t.after(()=>bridge.close());await bridge.connect();
  let reconnects=0,started;client.connect=async()=>{reconnects++;};client.startTurn=async(id,text)=>{started={id,text};};
  client.emit('threadState',{conversationId:'busy',change:{type:'patches',baseRevision:999,revision:1000,patches:[]}});
  assert.equal(bridge.snapshot().find(row=>row.id==='idle').ready,true);
  await bridge.command('idle',{op:'start',text:'independent task'});assert.deepEqual(started,{id:'idle',text:'independent task'});
  await new Promise(resolve=>setTimeout(resolve,20));assert.equal(reconnects,0);assert.equal(bridge.snapshot().find(row=>row.id==='busy').ready,true);
});

test('slow model discovery does not delay fetching the live complete history', async t => {
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());let release;
  client.readModelSettings=()=>new Promise(resolve=>{release=resolve;});
  const connecting=bridge.connect();await new Promise(resolve=>setTimeout(resolve,10));
  assert.deepEqual(client.historyRequests,['active']);assert.equal(bridge.snapshot()[0].ready,true);release({});await connecting;
});
test('a failed live subscription retries quickly and clears retry state on the first desktop snapshot', async t => {
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
  let attempts=0;
  client.loadHistory=()=>new Promise(()=>{});
  client.followThread=async function(id){
    attempts++;
    if(attempts<3)throw Error('temporary desktop response failure');
    if(attempts===3)this.emit('threadState',{conversationId:id,change:{type:'snapshot',revision:1,conversationState:{turns:[],requests:[]}}});
  };
  await bridge.connect();
  assert.equal(bridge.thread('active').ready,false);
  assert.equal(bridge.thread('active').liveSyncStatus,'retrying');
  assert.equal(bridge.thread('active').liveSyncStage,'follow');
  await waitUntil(()=>bridge.thread('active')?.ready===true);
  assert.equal(attempts,3);
  assert.equal(bridge.thread('active').liveSyncStatus,'ready');
  assert.equal(bridge.thread('active').liveSyncAttempts,0);
});
test('a late subscription failure does not overwrite transport disconnect status', async t => {
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
  let rejectFollow;
  client.followThread=()=>new Promise((_resolve,reject)=>{rejectFollow=reject;});
  const connecting=bridge.connect();
  await waitUntil(()=>typeof rejectFollow==='function');

  client.initialized=false;
  client.emit('disconnected');
  assert.equal(bridge.thread('active').liveSyncStatus,'disconnected');
  rejectFollow(Error('connection closed'));
  await connecting;

  assert.equal(bridge.thread('active').liveSyncStatus,'disconnected');
  assert.equal(bridge.thread('active').liveSyncStage,'follow');
  assert.equal(bridge.entries.get('active').retryTimer,null);
});
test('a stale follow completion cannot replace the current readiness stage', async t => {
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
  let releaseOld,releaseCurrent,calls=0;
  client.followThread=()=>new Promise(resolve=>{
    if(++calls===1)releaseOld=resolve;
    else releaseCurrent=resolve;
  });

  const oldConnect=bridge.connect();
  await waitUntil(()=>calls===1);
  const currentConnect=bridge.connect();
  await waitUntil(()=>calls===2&&bridge.thread('active')?.liveSyncStage==='follow');

  releaseOld();
  await oldConnect;
  assert.equal(bridge.thread('active').liveSyncStage,'follow');

  releaseCurrent();
  await currentConnect;
  assert.equal(bridge.thread('active').liveSyncStage,'snapshot');
});
test('a snapshot received after a protocol gap cannot report ready before repair',async t=>{
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
  let follows=0;
  client.followThread=async function(id){
    follows++;
    if(follows===1)this.emit('protocolMismatch',{conversationId:id});
    this.emit('threadState',{conversationId:id,change:{type:'snapshot',revision:follows,conversationState:{turns:[],requests:[]}}});
  };

  await bridge.connect();
  assert.equal(bridge.thread('active').ready,false);
  assert.equal(bridge.entries.get('active').repairPending,true);
  assert.equal(bridge.thread('active').liveSyncStage,'snapshot');

  await waitUntil(()=>bridge.thread('active')?.ready===true);
  assert.equal(follows,2);
});
test('desktop bridge connection failures expose a retry stage and recover without stale attempts',async t=>{
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
  client.connect=async()=>{client.initialized=false;throw Error('desktop bridge unavailable');};
  await bridge.connect();
  assert.equal(bridge.thread('active').ready,false);
  assert.equal(bridge.thread('active').liveSyncStatus,'retrying');
  assert.equal(bridge.thread('active').liveSyncStage,'bridge');
  assert.equal(bridge.thread('active').liveSyncAttempts,1);

  await bridge.connect();
  assert.equal(bridge.thread('active').liveSyncAttempts,2);

  client.connect=async()=>{client.initialized=true;};
  await bridge.connect();
  assert.equal(bridge.thread('active').ready,true);
  assert.equal(bridge.thread('active').liveSyncStatus,'ready');
  assert.equal(bridge.thread('active').liveSyncStage,'');
  assert.equal(bridge.thread('active').liveSyncAttempts,0);
});
test('live readiness stage changes are emitted while waiting for the first desktop snapshot', async t => {
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
  let resumeFollow;
  client.followThread=()=>new Promise(resolve=>{resumeFollow=resolve;});
  const observed=[];
  bridge.on('changed',()=>observed.push(bridge.thread('active')?.liveSyncStage));
  const connecting=bridge.connect();
  await waitUntil(()=>bridge.thread('active')?.liveSyncStage==='follow');
  resumeFollow();
  await waitUntil(()=>bridge.thread('active')?.liveSyncStage==='snapshot');
  await connecting;
  assert.deepEqual([...new Set(observed.filter(Boolean))],['bridge','owner','follow','snapshot']);
  assert.equal(bridge.thread('active').ready,false);
});
test('snapshot wait diagnostics advance, survive hydration retries, and clear on live state', async t => {
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
  client.followThread=async()=>{};
  client.loadHistory=()=>new Promise(()=>{});
  await bridge.connect();
  const entry=bridge.entries.get('active');
  assert.equal(bridge.thread('active').liveSyncStage,'snapshot');
  assert.equal(bridge.thread('active').liveSyncWaitMs,0);

  entry.liveSyncWaitStartedAt=performance.now()-6000;
  const first=bridge.thread('active');
  assert.ok(first.liveSyncWaitMs>=6000);
  entry.liveSyncWaitStartedAt=performance.now()-12000;
  const nextBucket=bridge.thread('active');
  assert.notEqual(nextBucket,first);
  assert.ok(nextBucket.liveSyncWaitMs>=12000);

  entry.liveSyncWaitStartedAt=performance.now()-4900;
  bridge.stopLiveSyncWaitTimer(entry);
  bridge.startLiveSyncWait(entry);
  let advanced=false;
  const observe=()=>{if((bridge.thread('active')?.liveSyncWaitMs||0)>=5000)advanced=true;};
  bridge.on('changed',observe);
  await waitUntil(()=>advanced,1500);
  bridge.off('changed',observe);

  const startedAt=entry.liveSyncWaitStartedAt;
  await bridge.hydrate(entry,bridge.generation);
  assert.equal(entry.liveSyncWaitStartedAt,startedAt);
  client.emit('threadState',{conversationId:'active',change:{type:'snapshot',revision:1,conversationState:{turns:[],requests:[]}}});
  assert.equal(entry.liveSyncWaitStartedAt,undefined);
  assert.equal('liveSyncWaitMs' in bridge.thread('active'),false);
});
test('an early snapshot timer cannot publish the old bucket and skip the next one', t => {
  const {bridge} = fixture([{id:'active'}]);
  t.after(() => bridge.close());
  const entry = bridge.entries.get('active');
  t.mock.timers.enable({apis:['setTimeout']});
  let now = 4900;
  t.mock.method(performance, 'now', () => now);
  entry.liveSyncWaitStartedAt = 0;
  const observed = [];
  bridge.on('changed', () => observed.push(bridge.thread('active').liveSyncWaitMs));
  bridge.setLiveSyncStage(entry, 'snapshot');
  now = 4999.9;
  t.mock.timers.tick(100);
  assert.deepEqual(observed, []);
  now = 5000.9;
  t.mock.timers.tick(1);
  assert.deepEqual(observed, [5000]);
  now = 10001;
  t.mock.timers.tick(5000);
  assert.deepEqual(observed, [5000,10001]);
  bridge.clearLiveSyncWait(entry);
  now = 15001;
  t.mock.timers.tick(5000);
  assert.equal(observed.length, 2);
});

test('transport disconnect resets snapshot wait before reconnect starts a new clock',async t=>{
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
  client.followThread=async()=>{};
  client.loadHistory=()=>new Promise(()=>{});
  await bridge.connect();
  const entry=bridge.entries.get('active');
  entry.liveSyncWaitStartedAt=performance.now()-20000;
  assert.ok(bridge.thread('active').liveSyncWaitMs>=20000);

  client.emit('disconnected');
  assert.equal(entry.liveSyncWaitStartedAt,undefined);
  await bridge.connect();
  assert.equal(bridge.thread('active').liveSyncStage,'snapshot');
  assert.ok(entry.liveSyncWaitStartedAt>=performance.now()-1000);
  assert.ok(bridge.thread('active').liveSyncWaitMs<1000);
});
test('reconnect does not let a stale history request block the current generation', async t => {
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());
  let releaseOldPersisted, releaseOldLive, persistedCalls=0, liveCalls=0;
  bridge.historyReader.turns=()=>++persistedCalls===1
    ? new Promise(resolve=>{releaseOldPersisted=resolve;})
    : Promise.resolve(stored);
  client.loadHistory=()=>++liveCalls===1
    ? new Promise(resolve=>{releaseOldLive=resolve;})
    : Promise.resolve(stored);

  await bridge.connect();
  await waitUntil(()=>releaseOldPersisted&&releaseOldLive);
  assert.equal(bridge.thread('active').historyReady,false);

  await bridge.connect();
  await waitUntil(()=>bridge.thread('active')?.historyReady===true);
  assert.equal(persistedCalls,2);
  assert.equal(liveCalls,2);

  releaseOldPersisted(stored);
  releaseOldLive(stored);
  await new Promise(resolve=>setTimeout(resolve,0));
  assert.equal(bridge.thread('active').historyReady,true);
});
test('late hydration with a different history window retains canonical live order before trimming',async t=>{
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());await bridge.connect();
  const turns=Array.from({length:51},(_,i)=>({turnId:'turn-'+i,status:'completed',items:[{type:'userMessage',id:'u'+i,content:[{type:'text',text:'message-'+i}]}]}));
  bridge.entries.get('active').history=turns.slice(1).map(t=>({id:t.turnId,input:'persisted',timeline:[]}));
  client.emit('threadState',{conversationId:'active',change:{type:'snapshot',revision:2,conversationState:{turns,requests:[]}}});
  const rows=bridge.snapshot()[0].turns;
  assert.deepEqual(rows.map(r=>r.id),turns.slice(1).map(r=>r.turnId));assert.equal(rows.at(-1).input,'message-50');
});
test('questions route native responses and async replies to the live owner, rejecting stale and repeated answers',async t=>{
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());await bridge.connect();
  const state={turns:[{turnId:'turn',status:'inProgress',items:[{type:'agentMessage',id:'call',questions:[{title:'Choose?',options:['One','Two']}]}]}],requests:[{id:8,method:'tool/requestUserInput',params:{turnId:'turn',questions:[{id:'native',question:'Native?',options:[{label:'Yes',description:'Confirm'}]}]}}]};
  client.emit('threadState',{conversationId:'active',change:{type:'snapshot',revision:2,conversationState:state}});
  const pending=bridge.snapshot()[0].questions;assert.equal(pending.length,2);
  let native,asyncReply;client.replyUserInput=async(...args)=>{native=args;};client.steerTurn=async(...args)=>{asyncReply=args;};
  const answer={op:'answer',requestId:8,turnId:'turn',answers:{native:{answers:['Yes']}}};
  await assert.rejects(bridge.command('active',{...answer,turnId:'old'}),/已处理|变化/);
  await assert.rejects(bridge.command('active',{...answer,answers:{native:{answers:['arbitrary']}}}),/可选项/);
  await bridge.command('active',answer);assert.deepEqual(native,['active',8,{native:{answers:['Yes']}},'owner']);
  await assert.rejects(bridge.command('active',answer),/已提交/);
  const id=pending.find(q=>q.kind==='async').questions[0].id;
  await bridge.command('active',{op:'answer',requestId:'call',turnId:'turn',answers:{[id]:{answers:['Custom text']}}});
  const text=asyncReply[1];assert.ok(text.startsWith('<send_user_message_question_reply>'));
  const replies=JSON.parse(text.slice(34,-35));assert.deepEqual(replies,[{questionItemId:id,question:'Choose?',answer:'Custom text'}]);
  state.turns[0].items.push({type:'steeringUserMessage',status:'accepted',input:[{type:'text',text}]});
  client.emit('threadState',{conversationId:'active',change:{type:'snapshot',revision:3,conversationState:state}});
  assert.equal(bridge.snapshot()[0].questions.filter(q=>q.kind==='async').length,0);
  client.emit('disconnected');assert.deepEqual(bridge.snapshot()[0].questions,[]);
});
test('model selection validates the real catalog, rejects read-only chats, and requires confirmed settings',async t=>{
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());await bridge.connect();
  let settings={model:'one',reasoningEffort:'low'},calls=0;
  bridge.historyReader.models=async()=>[{model:'one',efforts:['low']},{model:'two',efforts:['high']}];
  client.readModelSettings=async()=>settings;client.updateModelSettings=async(id,model,effort)=>{calls++;settings={model,reasoningEffort:effort};return {applied:true};};
  await assert.rejects(bridge.command('active',{op:'model',model:'invented',effort:'high'}),/可用列表/);
  await assert.rejects(bridge.command('active',{op:'model',model:'two',effort:'ultra'}),/可用列表/);assert.equal(calls,0);
  await bridge.command('active',{op:'model',model:'two',effort:'high'});assert.equal(bridge.snapshot()[0].model,'two');
  bridge.entries.get('active').writable=false;await assert.rejects(bridge.command('active',{op:'model',model:'one',effort:'low'}),/只|读取/);assert.equal(calls,1);
});
test('model changes avoid a blocking settings preflight and still verify the legacy owner after writing', async t => {
  const {bridge,client}=fixture([{id:'active'}]);
  t.after(()=>bridge.close());
  await bridge.connect();
  const calls = [];
  bridge.historyReader.models=async()=>[{model:'two',efforts:['high']}];
  client.updateModelSettings=async()=>{ calls.push('write'); return {applied:true}; };
  client.readModelSettings=async()=>{ calls.push('read'); return {model:'two',reasoningEffort:'high'}; };
  await bridge.command('active',{op:'model',model:'two',effort:'high'});
  assert.deepEqual(calls,['write','read']);
  client.readModelSettings=async()=>({model:'one',reasoningEffort:'high'});
  await assert.rejects(bridge.command('active',{op:'model',model:'two',effort:'high'}), {reason:'OUTCOME_UNCONFIRMED'});
});

test('model catalog latency cannot transfer a write to a replaced or read-only chat', async t => {
  const {bridge,client}=fixture([{id:'active'}]);
  t.after(()=>bridge.close());
  await bridge.connect();
  const models = Promise.withResolvers();
  bridge.historyReader.models=()=>models.promise;
  let writes = 0;
  client.updateModelSettings=async()=>{ writes++; return {applied:true}; };
  client.readModelSettings=async()=>({model:'two',reasoningEffort:'high'});
  const pending=bridge.command('active',{op:'model',model:'two',effort:'high'});
  bridge.entries.get('active').writable=false;
  models.resolve([{model:'two',efforts:['high']}]);
  await assert.rejects(pending,/授权|变化|只读/);
  assert.equal(writes,0);
});
test('a confirmed model cannot roll back when older history and picker reads finish', async t => {
  const {bridge,client}=fixture([{id:'active'}]);
  t.after(()=>bridge.close());
  const old={model:'one',reasoningEffort:'low'}, next={model:'two',reasoningEffort:'high'};
  const history=Promise.withResolvers(), picker=Promise.withResolvers(), started=Promise.withResolvers();
  client.loadHistory=()=>history.promise;
  client.readModelSettings=async()=>old;
  bridge.historyReader.models=async()=>[{model:'two',efforts:['high']}];
  await bridge.connect();
  const extras=bridge.entries.get('active').liveExtrasLoad;
  client.readModelSettings=()=>{started.resolve(); return picker.promise;};
  const options=bridge.modelOptions('active');
  await started.promise;
  client.readModelSettings=async()=>next;
  client.updateModelSettings=t.mock.fn(async()=>({applied:true}));
  await bridge.command('active',{op:'model',model:'two',effort:'high'});
  assert.equal(bridge.thread('active').model,'two');
  picker.resolve(old);
  const {current} = await options;
  history.resolve({});
  await extras;
  assert.deepEqual(current,{model:'two',effort:'high',serviceTier:'default'});
  assert.equal(bridge.thread('active').model,'two');
  assert.equal(bridge.thread('active').reasoningEffort,'high');
  assert.equal(client.updateModelSettings.mock.callCount(),1);
});

test('overlapping model pickers keep the newest successful observation', async t => {
  const {bridge,client} = fixture([{id:'active'}]);
  t.after(()=>bridge.close());
  await bridge.connect();
  bridge.historyReader.models = async () => [{model:'one',efforts:['low','high']}];
  const slow = Promise.withResolvers(), started = Promise.withResolvers();
  client.readModelSettings = () => {
    started.resolve();
    return slow.promise;
  };
  const first = bridge.modelOptions('active');
  await started.promise;
  client.readModelSettings = async () => ({model:'one',reasoningEffort:'high'});
  const second = await bridge.modelOptions('active');
  slow.resolve({model:'one',reasoningEffort:'low'});
  assert.equal(second.current.effort,'high');
  assert.deepEqual((await first).current,second.current);
  assert.equal(bridge.thread('active').reasoningEffort,'high');
  client.readModelSettings = async () => ({model:'one',reasoningEffort:'low'});
  assert.equal((await bridge.modelOptions('active')).current.effort,'low');
});

test('model discovery cannot follow a reconnect or a replacement chat with the same id', async t => {
  const {bridge,client} = fixture([{id:'active'}]);
  t.after(()=>bridge.close());
  await bridge.connect();
  const catalog = Promise.withResolvers();
  bridge.historyReader.models = () => catalog.promise;
  const beforeReconnect = bridge.modelOptions('active');
  await bridge.connect();
  client.readModelSettings = t.mock.fn(async () => ({model:'new'}));
  catalog.resolve([{model:'new',efforts:['high']}]);
  await assert.rejects(beforeReconnect,/变化/);
  assert.equal(client.readModelSettings.mock.callCount(),0);

  const settings = Promise.withResolvers(), started = Promise.withResolvers();
  client.readModelSettings = () => {
    started.resolve();
    return settings.promise;
  };
  const previous = bridge.entries.get('active');
  const beforeReplacement = bridge.modelOptions('active');
  await started.promise;
  bridge.entries.set('active',{...previous});
  settings.resolve({model:'old'});
  await assert.rejects(beforeReplacement,/变化/);
  assert.equal(previous.modelSettings,undefined);
  assert.equal(bridge.thread('active').model,'');
});
test('a changed Codex++ catalog refreshes before cache expiry without switching the active model', async t => {
  const {bridge,client} = fixture([{id:'active'}]);
  t.after(()=>bridge.close());
  await bridge.connect();
  let revision = 'first', reads = 0;
  const current = {model:'one',reasoningEffort:'high'};
  client.readModelSettings = async () => current;
  bridge.historyReader.modelCatalogRevision = async () => revision;
  bridge.historyReader.models = async version => {
    reads++;
    if (version === 'failed') throw Error('busy');
    return (version === 'first' ? ['one'] : ['one','two']).map(model=>({model, efforts:['high']}));
  };
  const first = await bridge.modelOptions('active');
  assert.equal(first.models.length, 1);
  assert.equal((await bridge.modelOptions('active')).models, first.models);
  revision = 'failed';
  await assert.rejects(bridge.modelOptions('active'), /busy/);
  revision = 'second';
  const [left,right] = await Promise.all([bridge.modelOptions('active'), bridge.modelOptions('active')]);
  assert.equal(reads, 3);
  assert.equal(left.models, right.models);
  assert.deepEqual(left.models.map(m=>m.model), ['one','two']);
  assert.deepEqual(left.current, first.current);
  revision = 'first';
  await assert.rejects(bridge.command('active',{op:'model',model:'two',effort:'high'}), /可用列表/);
});

test('speed must exist in the model catalog and be confirmed by live thread state',async t=>{
  const {bridge,client}=fixture([{id:'active'}]);t.after(()=>bridge.close());await bridge.connect();
  bridge.historyReader.models=async()=>[{model:'one',efforts:['high'],serviceTiers:[{id:'priority'}]}];
  client.readModelSettings=async()=>({model:'one',reasoningEffort:'high'});
  client.updateModelSettings=async(id,model,effort,{serviceTier})=>{client.emit('threadState',{conversationId:id,change:{type:'snapshot',revision:2,conversationState:{turns:[],requests:[],latestThreadSettings:{serviceTier}}}});return {applied:true};};
  await assert.rejects(bridge.command('active',{op:'model',model:'one',effort:'high',serviceTier:'invented'}),/速度/);
  await bridge.command('active',{op:'model',model:'one',effort:'high',serviceTier:'priority'});
  assert.equal(bridge.snapshot()[0].serviceTier,'priority');assert.equal((await bridge.modelOptions('active')).current.serviceTier,'priority');
});
test('proxy status compares fixed fields and suppresses equivalent updates', async t => {
  const {bridge, client} = fixture([{id:'active'}]); t.after(() => bridge.close());
  await bridge.connect();
  const changed = [];
  bridge.on('changed', () => changed.push(bridge.thread('active')?.requestStatus));
  const status = {
    phase:'generating', model:'gpt-5', relayName:'渠道甲', firstTokenMs:410,
    startedAtMs:1730000000000, autoRetries:2, attempts:3,
    estimatedOutputTokens:8192, additional:1, lastError:'',
  };
  const emit = value => client.emit('proxyStatus', {
    conversationId:'active', status:value, observedAtMs:Date.now(),
  });
  emit(status);
  assert.equal(changed.length, 1);
  emit({...status});
  assert.equal(changed.length, 1);
  emit({...status, attempts:4});
  assert.equal(changed.length, 2);
  emit(null);
  assert.equal(changed.length, 3);
  emit(undefined);
  assert.equal(changed.length, 3);
});
function fixture(threads, options = {}) {
  const client = new Client();
  const historyReader = { list: async () => [{ id: 'active', name: 'active' }, { id: 'other', name: 'other' }], turns: async () => structuredClone(stored), close() {} };
  const bridge = new DesktopBridge(threads, { clientFactory: () => client, historyReader, ...options });
  return { client, bridge };
}
test('manual reload bypasses fresh caches, isolates one chat and never opens a preview', async t => {
  const {bridge, client} = fixture([{id:'active'}, {id:'other'}]);
  t.after(() => bridge.close());
  await bridge.connect();
  await bridge.catalog();
  const seen = [];
  const fresh = [{id:'active', name:'renamed'}, {id:'other'}, {id:'preview'}];
  bridge.historyReader.list = async () => fresh;
  bridge.historyReader.turns = async id => [{...stored[0], input:`updated ${id}`}];
  client.refreshAfterEdit = async (id, replaced) => seen.push([id, replaced]);
  client.followThread = () => assert.fail('existing watch must survive');
  const allowed = () => true;
  assert.deepEqual(await bridge.reloadThreads('other', allowed), {failed:[]});
  assert.deepEqual(seen, [['other',false]]);
  assert.equal(bridge.thread('active').name, 'renamed');
  assert.equal(bridge.thread('active').turns[0].input, 'old question');
  assert.equal(bridge.thread('other').turns[0].input, 'updated other');
  await bridge.reloadThreads('preview', allowed);
  assert.equal(bridge.entries.has('preview'), false);
  assert.deepEqual(client.enabled, []);
  await assert.rejects(bridge.reloadThreads('unknown', allowed), {status:403});
  bridge.historyReader.list = async () => { throw Error('unavailable'); };
  await assert.rejects(bridge.reloadThreads(null, allowed), {status:503});
  assert.equal(seen.length, 1);
  assert.equal(bridge.thread('other').turns[0].input, 'updated other');
});

test('reload all bounds reads, reports individual failures and drains a stale catalog', async t => {
  const rows = ['active','other','third','fourth','gone'].map(id => ({id}));
  const {bridge, client} = fixture(rows);
  t.after(() => bridge.close());
  await bridge.connect();
  let reads = 0, active = 0, peak = 0;
  const first = Promise.withResolvers();
  bridge.historyReader.list = async () => ++reads === 1 ? first.promise : rows.slice(0,4);
  const stale = bridge.catalog();
  const refreshed = [];
  client.refreshAfterEdit = async id => {
    refreshed.push(id);
    peak = Math.max(peak, ++active);
    await new Promise(resolve => setImmediate(resolve));
    active--;
    if (id === 'third') throw Error('temporarily offline');
  };
  const reload = bridge.reloadThreads(null, () => true);
  await assert.rejects(bridge.reloadThreads('other', () => true), {status:429});
  first.resolve(rows);
  await stale;
  assert.deepEqual(await reload, {failed:['third']});
  assert.deepEqual(refreshed.sort(), ['active','fourth','other','third']);
  assert.equal(peak, 2);
  assert.equal(reads, 2);
  assert.equal(bridge.entries.has('gone'), false);
  assert.equal(bridge.thread('third').ready, true);
});

test('reload discards a late history read on authorization loss', async t => {
  const {bridge} = fixture([{id:'active'}]);
  t.after(() => bridge.close());
  await bridge.connect();
  let authorized = true;
  bridge.historyReader.turns = async () => { authorized = false; return []; };
  await assert.rejects(bridge.reloadThreads(null, () => authorized), {status:401});
  assert.equal(bridge.thread('active').turns[0].input, 'old question');
});
async function waitUntil(predicate, timeoutMs = 3000) {
  const deadline=Date.now()+timeoutMs;
  while(Date.now()<deadline){if(predicate())return;await new Promise(resolve=>setTimeout(resolve,25));}
  assert.fail('condition was not met before timeout');
}
test('initial subscription loads history without sending a model message and retains text over thin snapshots', async t => {
  const { bridge, client } = fixture([{ id: 'active' }]); t.after(() => bridge.close());
  await bridge.connect(); const snapshot = bridge.snapshot()[0];
  assert.deepEqual(client.historyRequests, ['active']);
  assert.equal(snapshot.turns[0].input, 'old question'); assert.deepEqual(snapshot.turns[0].agentMessages, ['old answer']);
  assert.equal(snapshot.ready, true); assert.equal(snapshot.historyReady, true);
  client.emit('disconnected');
  assert.equal(bridge.snapshot()[0].ready, false); assert.equal(bridge.snapshot()[0].turns[0].input, 'old question');
});
test('one unloaded chat does not prevent other desktop chats from syncing', async t => {
  const { bridge, client } = fixture([{ id: 'closed' }, { id: 'active' }]); t.after(() => bridge.close());
  await bridge.connect();
  assert.equal(bridge.snapshot().find(row => row.id === 'closed').ready, false);
  assert.equal(bridge.snapshot().find(row => row.id === 'closed').turns.length, 1);
  assert.equal(bridge.snapshot().find(row => row.id === 'active').ready, true);
  assert.deepEqual(client.historyRequests, ['active']);
});
test('mobile selection is validated against local catalog and is read-only unless explicitly configured', async t => {
  const { bridge, client } = fixture([{ id: 'active' }]); t.after(() => bridge.close());
  await bridge.connect(); await assert.rejects(bridge.openThread('unknown'), /列表/);
  await bridge.openThread('other');
  assert.equal(bridge.entries.get('other').writable, false); assert.deepEqual(client.enabled, []);
  const controlled = fixture([{ id: 'active' }], { allowSelectedChats: true }); t.after(() => controlled.bridge.close());
  await controlled.bridge.connect(); await controlled.bridge.openThread('other');
  assert.equal(controlled.bridge.entries.get('other').writable, true); assert.deepEqual(controlled.client.enabled, ['other']);
});
test('current turn comes from the live owner, never an unfinished history snapshot', async t => {
  const { bridge, client } = fixture([{ id: 'active' }]); t.after(() => bridge.close());
  await bridge.connect();
  bridge.entries.get('active').history.push({ id: 'stale-history', status: 'inProgress' });
  assert.equal(bridge.snapshot()[0].activeTurnId, '');
  client.emit('threadState', { conversationId: 'active', change: { type: 'snapshot', revision: 2,
    conversationState: { turns: [{ turnId: 'actual-turn', status: 'inProgress', items: [] }], requests: [] } } });
  assert.equal(bridge.snapshot()[0].activeTurnId, 'actual-turn');
  client.emit('disconnected');
  assert.equal(bridge.snapshot()[0].activeTurnId, '');
});
test('snapshot reuses unchanged entry projections and invalidates on updates', async t => {
  const { bridge, client } = fixture([{ id: 'active' }, { id: 'other' }]);
  t.after(() => bridge.close());
  await bridge.connect();
  const first = bridge.snapshot();
  const second = bridge.snapshot();
  assert.equal(first[0], second[0]);
  assert.equal(first[1], second[1]);
  assert.equal(bridge.hasThread('active'), true);
  assert.equal(bridge.hasThread('missing'), false);
  assert.equal(bridge.thread('active'), first[0]);
  assert.equal(bridge.thread('missing'), undefined);

  client.tasksAvailable = true;
  client.continueTurn = () => {};
  const enabled = bridge.thread('active');
  assert.ok(enabled.tasksSupported && enabled.tasks.version && enabled.continueSupported);
  assert.equal(bridge.thread('active'), enabled);
  client.tasksAvailable = false;
  const noTasks = bridge.thread('active');
  assert.equal(noTasks.tasks, undefined);
  assert.equal(noTasks.continueSupported, true);
  client.continueTurn = undefined;
  assert.equal(bridge.thread('active').continueSupported, false);

  client.emit('threadState', {
    conversationId: 'active',
    change: { type: 'snapshot', revision: 5, conversationState: { turns: [{ turnId: 't2', status: 'completed', items: [] }], requests: [] } },
  });
  const third = bridge.snapshot();
  assert.notEqual(third[0], first[0]);
  assert.equal(third[1], first[1]);
});

test('re-opening an already hydrated thread keeps historyReady and existing turns intact', async t => {
  const { bridge, client } = fixture([{ id: 'active' }]);
  t.after(() => bridge.close());
  await bridge.connect();
  const before = bridge.thread('active');
  assert.equal(before.historyReady, true);
  assert.ok(before.turns.length > 0);
  await bridge.openThread('active');
  await waitUntil(()=>client.historyRequests.length===2);
  const after = bridge.thread('active');
  assert.equal(after.historyReady, true);
  assert.ok(after.turns.length > 0);
});

test('mobileStateWindow omits turnOrder for unhydrated empty snapshots', () => {
  const unhydrated = [{ id: 'chat', ready: false, historyReady: false, metadataOnly: false, turns: [] }];
  const first = mobileStateWindow(unhydrated, null, 1, '');
  assert.equal('turnOrder' in first.payload.threads[0], false);

  const hydrated = [{ id: 'chat', ready: true, historyReady: true, metadataOnly: false, turns: [{ id: 't1', status: 'completed' }] }];
  const second = mobileStateWindow(hydrated, first.baseline, 2, '1');
  assert.deepEqual(second.payload.threads[0].turnOrder, ['t1']);
});

test('simultaneous sync requests share a catalog read and recover after a failed read', async t => {
  const { bridge } = fixture([]);
  t.after(() => bridge.close());
  let reads = 0;
  bridge.historyReader.list = async () => {
    if (++reads === 1) throw Error('desktop busy');
    return [{ id:'active' }];
  };
  await Promise.all([bridge.catalog(), bridge.catalog()]);
  assert.equal(reads, 1);
  const lists = await Promise.all([bridge.catalog(), bridge.catalog()]);
  assert.equal(reads, 2);
  for (const list of lists) assert.equal(list[0].id, 'active');
  await bridge.refreshCatalog({force:true});
  assert.equal(reads, 3);
});

test('catalog and openThread prune entries archived or deleted on desktop', async t => {
  let listed = [
    { id: 'active', name: 'Active', groupId: 'project:p', groupName: 'Project', groupOrder: 0, order: 0 },
    { id: 'archived-later', name: '新聊天', groupId: 'chats', groupName: '其他会话', groupOrder: 1, order: 0 },
  ];
  const unfollowed = [];
  const { bridge, client } = fixture([{ id: 'active' }, { id: 'archived-later' }]);
  t.after(() => bridge.close());
  bridge.historyReader.list = async () => listed;
  client.unfollowThread = id => unfollowed.push(id);
  await bridge.connect();
  assert.equal((await bridge.catalog()).length, 2);

  listed = [{ id: 'active', name: 'Active Renamed', groupId: 'project:p', groupName: 'Project', groupOrder: 0, order: 0 }];
  bridge.catalogAt = 0;
  const afterArchive = await bridge.catalog();
  assert.deepEqual(afterArchive.map(row => row.id), ['active']);
  assert.equal(afterArchive[0].name, 'Active Renamed');
  assert.deepEqual(unfollowed, ['archived-later']);
  assert.equal(bridge.entries.has('archived-later'), false);

  await assert.rejects(bridge.openThread('archived-later'), err => err.code === 'THREAD_NOT_FOUND');
});

test('thread management enforces allowlist, updates catalog, and bounds history export limit', async t => {
  const calls = [];
  let listed = [
    { id: 'active', name: 'Old Title', groupId: 'project:p', groupName: 'Project', pinned: false, groupOrder: 0, order: 0 },
    { id: 'other', name: 'Other', groupId: 'project:p', groupName: 'Project', pinned: false, groupOrder: 0, order: 1 },
  ];
  const chatCreator = {
    rename: async ({ threadId, name }) => { calls.push(['rename', threadId, name]); return { id: threadId, name: name.trim() }; },
    pin: async ({ threadId, pinned }) => {
      calls.push(['pin', threadId, pinned]);
      listed = listed.map(row => row.id === threadId ? { ...row, pinned, groupId: pinned ? 'pinned' : 'project:p', groupName: pinned ? '置顶' : 'Project', groupOrder: pinned ? -20000 : 0 } : row);
      return { id: threadId, pinned };
    },
    archive: async ({ threadId }) => {
      calls.push(['archive', threadId]);
      listed = listed.filter(row => row.id !== threadId);
      return { id: threadId, archived: true };
    },
    delete: async ({ threadId }) => {
      calls.push(['delete', threadId]);
      listed = listed.filter(row => row.id !== threadId);
      return { id: threadId, deleted: true };
    },
  };
  const blocked = fixture([{ id: 'active' }], { allowSelectedChats: false, chatCreator });
  t.after(() => blocked.bridge.close());
  await assert.rejects(blocked.bridge.renameThread('active', 'Blocked'), /允许/);

  const { bridge } = fixture([{ id: 'active' }], { allowSelectedChats: true, chatCreator });
  t.after(() => bridge.close());
  let seenLimit;
  bridge.historyReader.list = async () => listed;
  bridge.historyReader.turns = async (_id, options) => { seenLimit = options.limit; return stored; };
  await bridge.connect();

  await bridge.history('other', { limit: 99 });
  assert.equal(seenLimit, 50);

  const renamed = await bridge.renameThread('active', '  New Title  ');
  assert.equal(renamed.name, 'New Title');
  assert.equal(bridge.entries.get('active').name, 'New Title');
  assert.equal((await bridge.catalog()).find(row => row.id === 'active').name, 'New Title');

  await bridge.pinThread('active', true);
  assert.equal((await bridge.catalog()).find(row => row.id === 'active').groupId, 'pinned');

  await bridge.archiveThread('active');
  assert.equal(bridge.entries.has('active'), false);
  assert.equal((await bridge.catalog()).some(row => row.id === 'active'), false);

  await bridge.deleteThread('other');
  assert.deepEqual(await bridge.catalog(), []);
  await assert.rejects(bridge.renameThread('missing', 'Nope'), err => err.code === 'THREAD_NOT_FOUND');
  assert.deepEqual(calls.map(row => row[0]), ['rename', 'pin', 'archive', 'delete']);
});

test('newly created empty chats stay in catalog until materialized in desktop list', async t => {
  let listed = [{ id: 'active', name: 'Active', groupId: 'project:p', groupName: 'Project', groupOrder: 0, order: 0 }];
  const chatCreator = {
    create: async ({ name }) => ({ id: '019a0000-0000-7000-8000-000000000001', name: name || '新聊天' }),
    show: async () => {},
  };
  const { bridge } = fixture([{ id: 'active' }], { allowSelectedChats: true, chatCreator });
  t.after(() => bridge.close());
  bridge.historyReader.list = async () => listed;
  bridge.historyReader.threadDirectories = new Map([['active', 'test-project']]);
  await bridge.connect();

  const created = await bridge.createThread({ baseThreadId: 'active' });
  bridge.entries.get(created.id).createdAt = Date.now() - 60000;
  await bridge.refreshCatalog({ force: true });
  assert.equal(bridge.entries.has(created.id), true);
  assert.equal((await bridge.catalog()).some(row => row.id === created.id), true);

  listed = [...listed, { id: created.id, name: 'First Message', groupId: 'project:p', groupName: 'Project', groupOrder: 0, order: 1 }];
  await bridge.refreshCatalog({ force: true });
  assert.equal(bridge.entries.get(created.id).seenInCatalog, true);

  listed = listed.filter(row => row.id !== created.id);
  await bridge.refreshCatalog({ force: true });
  assert.equal(bridge.entries.has(created.id), false);
});

test('queued messages can be edited in place and sent immediately via steer or start', async t => {
  const { bridge, client } = fixture([{ id: 'active' }]);
  t.after(() => bridge.close());
  let queue = [
    { id: 'q1', prompt: 'first', context: { prompt: 'first' } },
    { id: 'q2', prompt: 'second', context: { prompt: 'second' } },
  ];
  const steered = [], removed = [];
  let editedQueue;
  client.refreshQueue = async () => structuredClone(queue);
  client.setQueuedFollowUps = async (_id, next) => { queue = next; editedQueue = next; client.emit('queuedMessages', { conversationId: 'active', messages: queue }); };
  client.removeQueuedMessage = async (_id, messageId) => { removed.push(messageId); queue = queue.filter(row => row.id !== messageId); client.emit('queuedMessages', { conversationId: 'active', messages: queue }); };
  client.steerTurn = async (_id, text) => { steered.push(text); };

  await bridge.connect();
  client.emit('threadState', { conversationId: 'active', change: { type: 'snapshot', revision: 2, conversationState: { turns: [{ turnId: 't1', status: 'inProgress', items: [] }], requests: [] } } });

  await bridge.command('active', { op: 'queue-edit', messageId: 'q2', text: 'second edited' });
  assert.deepEqual(editedQueue.map(row => row.prompt), ['first', 'second edited']);

  await bridge.command('active', { op: 'queue-send-now', messageId: 'q2' });
  assert.deepEqual(steered, ['second edited']);
  assert.deepEqual(removed, ['q2']);
  assert.deepEqual(queue.map(row => row.id), ['q1']);
});
