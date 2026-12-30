import test from 'node:test';
import assert from 'node:assert/strict';
import {hash} from 'node:crypto';
import {mkdtemp,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {DesktopBridge} from '../server/desktop-bridge.mjs';
import {HistoryReader} from '../server/history-reader.mjs';
import {applyNativeEvent,ModernDesktopClient} from '../server/modern-desktop.mjs';
import {projectTasks,goalChange,planInstruction} from '../server/thread-tasks.mjs';
import {compactLiveReply,prioritizeThreads,mobileStateWindow} from '../server/state-sync.mjs';
import createBridge from '../integrations/codexpp-live-bridge/backend.mjs';

const fresh=()=>({id:'main',requests:[],turns:[{turnId:'t',status:'inProgress',items:[]}]});
const tasks=state=>projectTasks(state).tasks;
test('reply compacting keeps distinct baselines and picks up in-place edits', () => {
  const message = {type:'message',text:'first'};
  const turn = {id:'t',timeline:[message],agentMessages:['first']};
  const send = (value, previous, version, compact) =>
    mobileStateWindow([{id:'main',turns:[value]}],previous,version,String(version-1),compact);
  const frozen = Object.freeze(structuredClone(turn));
  const first = send(frozen,null,1,true);
  assert.equal(first.payload.threads[0].turns[0].repliesFromTimeline,1);
  const full = send(frozen,first.baseline,2,false);
  assert.deepEqual(full.payload.threads[0].turns[0].agentMessages,['first']);
  const compact = send(frozen,full.baseline,3,true);
  assert.equal(compact.payload.threads[0].turns[0].repliesFromTimeline,1);
  const same = send(turn,compact.baseline,4,true);
  assert.deepEqual(same.payload.threads[0].turns,[]);
  turn.agentMessages[0] = message.text = 'changed';
  const next = send(turn,same.baseline,5,true);
  assert.equal(next.payload.threads[0].turns[0].timeline[0].text,'changed');
});
test('only a matching negotiated live reply can reuse a verified prefix', () => {
  const prefix = '文'.repeat(8191), tail = '\u{20000}end';
  const send = (text, previous, {chat='main', turn='t', id='a', after='1', prefixMin=8192, compact=true, status='inProgress', activeTurnId=turn, metadataOnly=false}={}) => {
    const item = {id, type:'message', text, files:[{id:'file'}]};
    const row = Object.freeze({id:turn, status, timeline:[item], agentMessages:[text]});
    return mobileStateWindow([{id:chat, turns:[row],activeTurnId,metadataOnly}], previous, previous ? 2 : 1, after, compact, prefixMin);
  };
  const first = send(prefix + tail);
  const row = result => result.payload.threads[0].turns[0];
  assert.equal(row(first).timeline[0].text, prefix + tail);
  assert.ok(!first.baseline.livePrefix.includes(prefix));
  const same = send(prefix + tail, first.baseline);
  assert.equal(row(same), undefined);
  const next = row(send(prefix + tail + '!', same.baseline, {after:'2'}));
  assert.equal(next.replyPrefix.length, prefix.length);
  assert.equal(next.timeline[0].text, tail + '!');
  assert.deepEqual(next.timeline[0].files, [{id:'file'}]);
  for (const options of [{after:'0'}, {id:'other'}, {chat:'other'}, {turn:'other'}, {status:'completed'}, {prefixMin:0}, {compact:false}, {activeTurnId:''}, {metadataOnly:true}]) {
    const full = row(send(prefix + tail + '!', first.baseline, options));
    assert.equal(full.replyPrefix, undefined);
    assert.equal(full.timeline[0].text, prefix + tail + '!');
  }
  for (const text of ['edit' + prefix + tail, 'shorter', 'a'.repeat(262145), 'x\ud800' + prefix, prefix + tail + '\ud800']) {
    assert.equal(row(send(text, first.baseline)).timeline[0].text, text);
  }
  for (const length of [4095,4096,8191,8192,262143,262144]) {
    const text = 'x'.repeat(length-1);
    for (const prefixMin of [4096,8192]) {
      const prior = send(text + '1', null, {prefixMin});
      const next = row(send(text + '2', prior.baseline, {prefixMin}));
      const expected = length >= prefixMin && length % 4096 ? length - length % 4096 : 0;
      assert.equal(next.replyPrefix?.length ?? 0, expected);
      assert.equal(next.timeline[0].text, (text + '2').slice(expected));
    }
  }
});
test('long live replies verify each new body across appends, edits and split surrogate boundaries', () => {
  let baseline, prior, revision = 0;
  function send(text) {
    const item = {type:'message', id:'m', text};
    const turn = {id:'t', status:'inProgress', timeline:[item], agentMessages:[text]};
    const thread = {id:'main', ready:true, historyReady:true, activeTurnId:'t', revision:++revision, turns:[turn]};
    const result = mobileStateWindow([thread], baseline, revision, String(revision - 1), true, 4096);
    baseline = result.baseline;
    prior = compactLiveReply(thread, result.payload, prior);
    assert.equal(prior.sha256, hash('sha256', text));
    assert.equal(prior.length, text.length);
    return result.payload.threads[0];
  }

  const prefix = '文'.repeat(8191);
  const initial = prefix + 'x';
  send(initial);
  // The old length now falls between the two halves of a new character.
  const edited = prefix + '\u{20000}';
  assert.equal(send(edited).replyAppend, undefined);
  const suffix = '字'.repeat(4094) + '\u{20001}';
  assert.deepEqual(send(edited + suffix).replyAppend, {
    base:2, turn:'t', id:'m', length:edited.length, sha256:hash('sha256', edited), text:suffix,
  });
  assert.equal(send(edited + suffix + '!').replyAppend.text, '!');
  const rewritten = '改' + edited.slice(1) + suffix + '!!';
  assert.equal(send(rewritten).replyAppend, undefined);
  assert.equal(send(rewritten + '尾').replyAppend.sha256, hash('sha256', rewritten));
});
test('report cache respects edits, streaming completion and native progress', () => {
  const state = fresh(), cache = new WeakMap();
  const report = {type:'agentMessage',status:'inProgress',text:'执行进度\n执行中 A'};
  state.turns[0].items.push({type:'userMessage',content:[{type:'text',text:planInstruction('test')}]},report);
  const plan = () => projectTasks(state, cache).tasks.plan;
  assert.equal(plan().steps,undefined);
  state.turns[0].status = 'completed';
  const initial = plan();
  assert.equal(initial.steps[0].step,'A');
  assert.equal(plan().steps,initial.steps);
  report.text = '执行进度\n已完成 B';
  assert.equal(plan().steps[0].step,'B');
  assert.equal(initial.steps[0].step,'A');
  state.progress = {turnId:'t', steps:[{step:'native',status:'completed'}]};
  assert.deepEqual(plan(),tasks(state).plan);
});
test('concurrent confirmations start one turn and preserve historical proposal cards',async t=>{
  const bridge=new DesktopBridge([{id:'main'}]);
  t.after(()=>bridge.close());
  const state=fresh(),entry=bridge.entries.get('main');
  entry.ready=true;
  entry.store.state=state;
  state.turns[0].status='completed';
  state.turns[0].items=[{type:'plan',id:'p',text:'# proposal'}];
  const {turnTimeline}=await import('../server/turn-timeline.mjs');
  assert.deepEqual(turnTimeline(state.turns[0].items),[{type:'plan',id:'p',text:'# proposal'}]);
  const calls=[];
  bridge.client={initialized:true,tasksAvailable:true,close(){},startTurn(id,text,options){calls.push([options.expectedPlanTurn,text]);}};
  const submit=()=>bridge.command('main',{op:'plan-apply',turnId:'',version:tasks(state).plan.version,text:'go',confirmOriginal:true});
  const results=await Promise.allSettled([submit(),submit()]);
  assert.deepEqual(calls,[['t','Please implement the plan.']]);
  assert.match(results[1].reason.message,/已提交/);
  state.turns.push({turnId:'later',status:'completed',items:[]});
  await assert.rejects(submit(),/过期/);
});

test('desktop approval uses the native trigger and verified permission profiles',async t=>{
  const client=new ModernDesktopClient({controlThreadIds:['main']});
  t.after(()=>client.close());
  client.tasksAvailable=true;
  const state=fresh();
  client.states.set('main',state);
  client.settings.set('main',{model:'test'});
  const calls=[];
  client.rpc=async(method,params)=>{calls.push({method,params});return {};};
  await client.startTurn('main','Please implement the plan.',{mode:'default',expectedPlanTurn:'t'});
  assert.equal(calls[0].params.turnTrigger,'plan_implementation');
  assert.equal(calls[0].params.collaborationMode.mode,'default');
  await assert.rejects(client.updateAccess('main','invalid'),/无效/);
  for(const [type,permissions,approvalPolicy] of [['readOnly',':read-only','on-request'],['workspaceWrite',':workspace','on-request'],['dangerFullAccess',':danger-full-access','never']]){
    client.rpc=async(method,params)=>{
      if(method==='thread/settings/update'){
        assert.deepEqual(params,{threadId:'main',permissions,approvalPolicy,approvalsReviewer:'user'});
        state.latestThreadSettings={sandboxPolicy:{type},approvalPolicy};
      }
      return {};
    };
    await client.updateAccess('main',type);
    assert.equal(state.accessMode,type);
  }
});

test('task-state request snapshots cache the previous signature without changing detection',async t=>{
  const client=new ModernDesktopClient({descriptorPath:'unused'});
  t.after(()=>client.close());
  const state={id:'main',requests:[],turns:[]};
  client.states.set('main',state);
  let snapshot;
  client.rpc=async()=>snapshot;
  let publishes=0;
  client.publish=()=>{publishes++;};
  const first=[{method:'item/tool/requestUserInput',id:7,params:{
    turnId:'t1',questions:[{id:'q1',header:'Pick',question:'Choose',options:[{label:'A',description:'a'}]}],
  }}];
  snapshot={requests:first};
  await client.readTaskState('main',state);
  assert.deepEqual(state.requests,first);
  assert.equal(Object.keys(state).includes('requestStateSignature'),false);
  assert.equal(publishes,1);

  snapshot={requests:structuredClone(first)};
  await client.readTaskState('main',state);
  assert.equal(publishes,1);

  snapshot={requests:structuredClone(first)};
  snapshot.requests[0].params.questions[0].options[0].description='changed';
  await client.readTaskState('main',state);
  assert.equal(publishes,2);

  snapshot={requests:[{params:state.requests[0].params,id:7,method:'item/tool/requestUserInput'}]};
  await client.readTaskState('main',state);
  assert.equal(publishes,3);

  assert.equal(applyNativeEvent(state,'serverRequest/resolved',{threadId:'main',requestId:7}),true);
  snapshot={requests:[]};
  await client.readTaskState('main',state);
  assert.equal(publishes,3);
});

test('foreground history uses native opaque cursors without waiting for catalog or metrics',async t=>{
  const reader=new HistoryReader();
  reader.connect=async()=>{};
  reader.request=async(method,params)=>{
    assert.equal(method,'thread/turns/list');
    assert.equal(params.limit,20);
    assert.equal(params.cursor,'opaque+/=');
    return {data:[{id:'b',items:[]},{id:'a',items:[]}],nextCursor:'earlier'};
  };
  const bridge=new DesktopBridge([{id:'main'}],{historyReader:reader});
  t.after(()=>bridge.close());
  const page=await bridge.history('main',{paged:true,cursor:'opaque+/=',limit:100});
  assert.deepEqual(page.turns.map(r=>r.id),['a','b']);
  assert.equal(page.nextCursor,'earlier');
  await assert.rejects(bridge.history('other',{paged:true}),/打开聊天/);
});

test('goal events reject another conversation and an older snapshot, clear is explicit',()=>{
  const state=fresh();
  const update=(threadId,updatedAt)=>applyNativeEvent(state,'thread/goal/updated',{goal:{threadId,updatedAt,status:'active'}});
  assert.equal(tasks(state).goalReady,false);
  assert.equal(update('main',5),true);
  assert.equal(update('main',4),false);
  assert.equal(update('other',6),false);
  assert.equal(tasks(state).goal.updatedAt,5);
  assert.equal(applyNativeEvent(state,'thread/goal/cleared',{threadId:'main'}),true);
  assert.equal(tasks(state).goal,null);
  assert.equal(tasks(state).goalReady,true);
  assert.deepEqual(goalChange({objective:' hi ',status:'paused',tokenBudget:null}),{origin:'user',objective:'hi',status:'paused',tokenBudget:null});
  assert.throws(()=>goalChange({status:'complete'}));
  assert.throws(()=>goalChange({tokenBudget:0}));
});

test('compaction time comes only from the matching desktop item and changes the task delta',()=>{
  const state=fresh(), completedAtMs=1_800_000_012_345;
  const send=(previous,version)=>mobileStateWindow([{id:'main',tasks:tasks(state),turns:[]}],
    previous,version,String(version-1));
  applyNativeEvent(state,'thread/compacted',{turnId:'t'});
  const initial=send(null,1);
  assert.deepEqual(initial.payload.threads[0].tasks.compaction,{status:'completed',turnId:'t'});
  const item={type:'contextCompaction',id:'c',privateText:'not projected'};
  applyNativeEvent(state,'item/completed',{turnId:'t',item,completedAtMs});
  applyNativeEvent(state,'thread/compacted',{turnId:'t'});
  const updated=send(initial.baseline,2);
  assert.deepEqual(updated.payload.threads[0].tasks.compaction,{status:'completed',turnId:'t',completedAtMs});
  assert.equal(state.compaction.completedAtMs,undefined);
  assert.equal(send(updated.baseline,3).payload.threads[0].tasksUnchanged,true);
  applyNativeEvent(state,'turn/started',{turn:{id:'next',status:'inProgress'}});
  applyNativeEvent(state,'thread/compacted',{turnId:'next'});
  assert.equal(tasks(state).compaction.completedAtMs,undefined);
  assert.equal(applyNativeEvent(state,'thread/compacted',{threadId:'other',turnId:'t'}),false);
});

test('compaction never reuses a previous time for a later incomplete, failed or untimed item',()=>{
  const state=fresh(), turn=state.turns[0];
  const item={type:'contextCompaction',status:'completed',completedAtMs:1_800_000_000_000};
  turn.items=[item];
  assert.equal(tasks(state).compaction.completedAtMs,item.completedAtMs);
  turn.items=[{...item,status:undefined}];
  assert.deepEqual(tasks(state).compaction,{turnId:'t',status:'completed',completedAtMs:item.completedAtMs});
  for(const status of ['inProgress','failed','interrupted']){
    state.compaction={turnId:'t',status};
    assert.deepEqual(tasks(state).compaction,{turnId:'t',status});
  }
  state.compaction={turnId:'t',status:'completed'};
  for(const completedAtMs of [undefined,null,0,-1,1_800_000_000,1e15,1_800_000_000_000.5,'1800000000000']){
    turn.items=[item,{...item,completedAtMs}];
    assert.equal(tasks(state).compaction.completedAtMs,undefined);
  }
  turn.items=[item,{...item,startedAtMs:item.completedAtMs+1}];
  assert.equal(tasks(state).compaction.completedAtMs,undefined);
  turn.items=[item,{...item,status:'failed'}];
  assert.equal(tasks(state).compaction.completedAtMs,undefined);
});

test('newer native goal beats a pending get and compact rejects repeated submission',async t=>{
  const client=new ModernDesktopClient({controlThreadIds:['main'],descriptorPath:'unused'});
  t.after(()=>client.close());
  const state=fresh();
  client.states.set('main',state);
  client.tasksAvailable=true;
  let resolve;
  client.rpc=()=>new Promise(r=>{resolve=r;});
  const read=client.readGoal('main');
  applyNativeEvent(state,'thread/goal/updated',{goal:{threadId:'main',status:'paused'}});
  resolve({goal:null});
  await read;
  assert.equal(state.goal.status,'paused');
  const compact=client.compact('main');
  await assert.rejects(client.compact('main'),/正在压缩/);
  resolve({});
  await compact;
  applyNativeEvent(state,'thread/compacted',{turnId:'t'});
  applyNativeEvent(state,'thread/tokenUsage/updated',{tokenUsage:{last:{totalTokens:25},modelContextWindow:200}});
  assert.equal(tasks(state).compaction.status,'completed');
  assert.equal(tasks(state).contextPercent,12.5);
});

test('final plan wins over late deltas and later progress cannot re-prompt the old proposal',()=>{
  const state=fresh();
  const delta=()=>applyNativeEvent(state,'item/plan/delta',{turnId:'t',itemId:'p',delta:'draft'});
  delta();
  assert.equal(tasks(state).plan.streaming,true);
  applyNativeEvent(state,'item/completed',{turnId:'t',item:{id:'p',type:'plan',text:'final'}});
  delta();
  applyNativeEvent(state,'turn/completed',{turn:{id:'t',status:'completed'}});
  assert.equal(tasks(state).plan.body,'final');
  assert.equal(tasks(state).plan.awaitingApproval,true);
  applyNativeEvent(state,'turn/started',{turn:{id:'next',status:'inProgress'}});
  assert.equal(tasks(state).plan.awaitingApproval,false);
  applyNativeEvent(state,'turn/plan/updated',{turnId:'next',plan:[{step:'A',status:'pending'}]});
  assert.equal(applyNativeEvent(state,'turn/plan/updated',{turnId:'t',plan:[]}),false);
  assert.equal(tasks(state).plan.steps[0].step,'A');
  assert.equal(tasks(state).plan.body,undefined);
});

test('only children of the selected conversation have records and idle frames omit unchanged tasks',()=>{
  const state=fresh();
  for(const [sender,id] of [['main','a'],['main','b'],['other','c']]){
    state.turns[0].items.push({type:'collabAgentToolCall',senderThreadId:sender,receiverThreadIds:[id],prompt:id,
      agentsStates:{[id]:{status:'running'}}});
  }
  applyNativeEvent(state,'lan/agent',{id:'a',status:'completed',message:'done'});
  applyNativeEvent(state,'lan/agent',{id:'b',status:'failed'});
  const projected=tasks(state);
  assert.deepEqual(projected.agents.map(r=>r.status),['completed','errored']);
  assert.equal(projected.agents[0].result,'done');
  const rows=prioritizeThreads([{id:'other',tasks:projected},{id:'main',tasks:projected}],'main');
  assert.equal(rows[1].tasks,undefined);
  const first=mobileStateWindow(rows,null,1);
  const next=mobileStateWindow(rows,first.baseline,2,'1');
  assert.equal(next.payload.threads[0].tasksUnchanged,true);
  assert.equal(next.payload.threads[0].tasks,undefined);
  assert.equal(mobileStateWindow(rows,first.baseline,3,'0').payload.threads[0].tasks.version,projected.version);
});

test('phone execution reports use the latest full block, never overwrite native progress or infer completion',()=>{
  const state=fresh(),items=state.turns[0].items;
  const progress='**执行进度**\n执行中 第一步\n待执行 第二步\n\n';
  items.push({type:'agentMessage',text:progress});
  assert.equal(tasks(state).plan.steps,undefined);
  items.push({type:'userMessage',content:[{type:'text',text:planInstruction('请按以下计划执行，并同步步骤进度。\n\n测试')} ]});
  items.push({type:'agentMessage',text:'```\n'+progress+'```'});
  assert.equal(tasks(state).plan.steps,undefined);
  applyNativeEvent(state,'item/started',{turnId:'t',item:{id:'a',type:'agentMessage',text:''}});
  const delta=text=>applyNativeEvent(state,'item/agentMessage/delta',{turnId:'t',itemId:'a',delta:text});
  delta(progress+'内容\n\n执行进度\n已完成 第一');
  assert.deepEqual(tasks(state).plan.steps.map(s=>s.status),['inProgress','pending']);
  delta('步\n执行中 第二步\n\n');
  assert.deepEqual(tasks(state).plan.steps.map(s=>s.status),['completed','inProgress']);
  assert.equal(tasks(state).plan.body,'测试');
  state.turns[0].status='completed';
  assert.equal(tasks(state).plan.steps[1].status,'inProgress');
  applyNativeEvent(state,'turn/plan/updated',{turnId:'t',plan:[{step:'原生',status:'pending'}]});
  assert.equal(tasks(state).plan.steps[0].step,'原生');
});

test('child summaries use read-only metadata, enforce parent identity and recover missed results',async t=>{
  const reader=new HistoryReader();
  reader.connect=async()=>{};
  const calls=[];
  reader.request=async(method,params)=>{
    calls.push(method);
    if(method==='thread/read'){
      assert.equal(params.includeTurns,false);
      return {thread:{id:params.threadId,agentNickname:'Parfit',parentThreadId:'main'}};
    }
    assert.equal(method,'thread/turns/list');
    assert.equal(params.limit,1);
    return {data:[{status:'completed',items:[{type:'agentMessage',text:'BETA'}]}]};
  };
  assert.equal(await reader.childSummary('other','b',true),null);
  assert.deepEqual(calls,['thread/read']);
  const client=new ModernDesktopClient({historyReader:reader});
  t.after(()=>client.close());
  const state=fresh();
  client.states.set('main',state);
  state.turns[0].items.push({type:'collabAgentToolCall',senderThreadId:'main',receiverThreadIds:['b'],
    agentsStates:{b:{status:'pendingInit'}}});
  await client.readChildren('main',state,true);
  const [agent]=tasks(state).agents;
  assert.deepEqual([agent.name,agent.status,agent.result],['Parfit','completed','BETA']);
  await client.readChildren('main',state,true);
  assert.deepEqual(calls,['thread/read','thread/read','thread/turns/list']);
});

test('a late child lookup never replaces live status or a newly selected state',async t=>{
  let resolve;
  const client=new ModernDesktopClient({historyReader:{childSummary:()=>new Promise(r=>{resolve=r;})}});
  t.after(()=>client.close());
  const state=fresh();
  client.states.set('main',state);
  state.turns[0].items.push({type:'collabAgentToolCall',senderThreadId:'main',receiverThreadIds:['a']});
  const loading=client.readChildren('main',state,true);
  applyNativeEvent(state,'lan/agent',{id:'a',status:'inProgress'});
  resolve({name:'Beauvoir',status:'completed',message:'old'});
  await loading;
  assert.equal(tasks(state).agents[0].status,'running');
  assert.equal(tasks(state).agents[0].result,undefined);
  const later=client.readChildren('main',state,true);
  client.states.set('main',fresh());
  resolve({name:'wrong',status:'completed',message:'late'});
  await later;
  assert.equal(tasks(state).agents[0].name,'Beauvoir');
  assert.deepEqual(tasks(client.states.get('main')).agents,[]);
});

test('plan adjustments steer only a matching active turn, idle confirmations start default mode',async t=>{
  const bridge=new DesktopBridge([{id:'main'}]);
  t.after(()=>bridge.close());
  const state=fresh(),entry=bridge.entries.get('main');
  entry.ready=true;
  entry.store.state=state;
  const calls=[];
  bridge.client={initialized:true,tasksAvailable:true,close(){},steerTurn(){calls.push('steer');},startTurn(id,text,options){calls.push(options.mode);}};
  const submit=(turnId,version=tasks(state).plan.version)=>bridge.command('main',{op:'plan-apply',turnId,version,text:'adjust'});
  await assert.rejects(submit('t','outdated'),/计划有更新/);
  await assert.rejects(submit(''),/状态已变化/);
  await assert.rejects(bridge.command('main',{op:'agent-records',agentId:'other'}),/不属于/);
  await submit('t');
  state.turns[0].status='completed';
  await submit('');
  assert.deepEqual(calls,['steer','default']);
  bridge.client.tasksAvailable=false;
  await assert.rejects(submit(''),/升级/);
});

test('page refresh requires a new renderer receipt and dispatches exactly once',async t=>{
  const root=await mkdtemp(join(tmpdir(),'codexlan-reload-'));
  const backend=await createBridge({root});
  const client=new ModernDesktopClient({descriptorPath:join(root,'secrets','live-bridge.local.json')});
  t.after(async()=>{client.close();await backend.dispose();await rm(root,{recursive:true,force:true});});
  backend.exchange({ready:true});
  await client.readEndpoint();
  client.initialized=true;
  await assert.rejects(client.reloadDesktop(),/新版兼容桥/);
  const current={ready:true,canReload:true,tasks:true};
  backend.exchange(current);
  const {id}=await client.http('/reload',{});
  assert.equal(backend.exchange(current).reload,id);
  assert.equal(backend.exchange(current).reload,undefined);
  assert.notEqual((await client.http('/reload')).receipt,id);
  backend.exchange({...current,receipt:id});
  assert.equal((await client.http('/reload')).receipt,id);
  const timer=setInterval(()=>{
    const {reload}=backend.exchange(current);
    if(reload)backend.exchange({...current,receipt:reload});
  },30);
  try{await client.reloadDesktop();}finally{clearInterval(timer);}
});
