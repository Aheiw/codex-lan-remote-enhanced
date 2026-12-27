import {EventEmitter} from 'node:events';
import {readFile} from 'node:fs/promises';
import {existsSync} from 'node:fs';
import path from 'node:path';
import {randomUUID} from 'node:crypto';
import {setTimeout as delay} from 'node:timers/promises';
import {DesktopIpcClient,DEFAULT_PIPE} from './desktop-ipc.mjs';
import {visibleSummary} from './turn-timeline.mjs';
import {attachmentInput} from './attachment-input.mjs';
import {taskFailureDetail} from './task-failure.mjs';
import {taskEvent,goalChange,projectTasks} from './thread-tasks.mjs';

export function createDesktopClient(options) {
  return existsSync(DEFAULT_PIPE) ? new DesktopIpcClient(options) : new ModernDesktopClient(options);
}
export function normalizeTurn(turn) {
  return {...turn,turnId:turn.turnId||turn.id,turnStartedAtMs:turn.turnStartedAtMs??(turn.startedAt?turn.startedAt*1000:undefined),status:turn.status?.type||turn.status,items:turn.items||[]};
}
function requestRelayLabel(value) {
  const label = typeof value === 'string' ? value.trim() : '';
  if (/[:/@?=\\\r\n]|^(?:sk-|bearer |cpx-route-)/i.test(label)) return '';
  return label.slice(0, 80);
}
function requestRoute(route) {
  const value = String(route || '');
  const path = value.split(/[?#]/, 1)[0];
  return (path.startsWith('/') ? path : '/').slice(0, 160);
}
function cacheRequestStateSignature(state, signature) {
  Object.defineProperty(state, 'requestStateSignature', {value:signature, writable:true, configurable:true});
}
function preserveSummary(previous, item) {
  if (previous?.type === item.type && item.type === 'commandExecution' && previous.command && !item.command) {
    item = {...item, command:previous.command};
  }
  if (previous?.type === item.type && item.type === 'imageView' && previous.path && !item.path) {
    item = {...item, path:previous.path};
  }
  if (item.type === 'fileChange' && previous?.changes?.length && !item.changes?.length) {
    item = { ...item, changes: previous.changes };
  }
  if (item.type === 'reasoning' && previous?.type === 'reasoning' &&
      !visibleSummary(item) && visibleSummary(previous)) {
    item = {...item, summary:previous.summary};
  }
  if (previous && item && typeof item === 'object') {
    if (previous.startedAtMs && !item.startedAtMs) item = {...item, startedAtMs: previous.startedAtMs};
    if (previous.completedAtMs && !item.completedAtMs) item = {...item, completedAtMs: previous.completedAtMs};
  }
  return item;
}

export function applyNativeEvent(state,method,params) {
  const task=taskEvent(state,method,params);
  if(task!==undefined) {
    if(task && method==='serverRequest/resolved') cacheRequestStateSignature(state,JSON.stringify(state.requests));
    return task;
  }
  if(method==='error'&&!params.willRetry&&state.compaction?.status==='inProgress')state.compaction={status:'failed'};
  if(method==='thread/settings/updated') {state.latestThreadSettings={...params.threadSettings};state.latestModel=params.threadSettings?.model;return true;}
  if(method==='thread/status/changed') {state.threadRuntimeStatus=params.status;return true;}
  if(method==='error') {
    const turnId=params.turnId||params.turn?.id;
    const turn=(turnId&&state.turns.find(row=>row.turnId===turnId))||state.turns.at(-1);
    const err=params.error&&typeof params.error==='object'?params.error:{message:String(params.message||params.error||'error')};
    if(params.willRetry===true) {
      const retryError={...err,willRetry:true};
      state.liveError=retryError;
      if(turn)turn.liveError=retryError;
    } else {
      state.liveError=null;
      if(turn) {
        delete turn.liveError;
        turn.error={...err,willRetry:false};
      }
    }
    return true;
  }
  const turnId=params.turnId||params.turn?.id;
  if(!turnId)return false;
  let turn=state.turns.find(row=>row.turnId===turnId);
  if(method==='turn/started'||method==='turn/completed') {
    const next=normalizeTurn(params.turn);
    if(method==='turn/started'&&next.turnStartedAtMs===undefined)next.turnStartedAtMs=Date.now();
    if(method==='turn/completed'){
      state.liveError=null;
      if(state.compaction?.status==='inProgress'&&
          (state.compaction.turnId===turnId||next.items.some(item=>item.type==='contextCompaction'))){
        state.compaction={turnId,status:next.status==='completed'?'completed':'failed'};
      }
      if (next.status === 'failed' && !next.error && turn?.error) next.error = turn.error;
      // Completion notifications can carry only the final assistant message.
      // Preserve earlier user/tool items while the canonical turn is re-read.
      if(turn?.items?.length){
        const items=new Map(turn.items.map(item=>[item.id,item]));
        for(const item of next.items)items.set(item.id,preserveSummary(items.get(item.id),item));
        next.items=[...items.values()];
      }
    }
    if(turn){delete turn.liveError;Object.assign(turn,next);}else state.turns.push(next);
    state.turns=state.turns.slice(-50);return true;
  }
  if(!turn){turn={turnId,turnStartedAtMs:Date.now(),status:'inProgress',items:[]};state.turns.push(turn);}
  if(method==='item/started'||method==='item/completed') {
    if (!params.item?.id) return false;
    delete turn.liveError;state.liveError=null;
    const index=turn.items.findIndex(row=>row.id===params.item.id);
    const next = { ...params.item };
    if(method==='item/started'&&index>=0&&turn.items[index].status==='completed')return false;
    if(next.type==='plan'||next.type==='agentMessage')next.status=method==='item/completed'?'completed':'inProgress';
    if(next.type==='contextCompaction')state.compaction={turnId,status:next.status||(method==='item/started'?'inProgress':'completed')};
    if(next.type==='collabAgentToolCall')for(const id of Object.keys(next.agentsStates||{}))state.agentUpdates?.delete(id);
    if (Number.isSafeInteger(params.startedAtMs) && params.startedAtMs > 0) next.startedAtMs = params.startedAtMs;
    if (Number.isSafeInteger(params.completedAtMs) && params.completedAtMs > 0) next.completedAtMs = params.completedAtMs;
    if (['fileChange','commandExecution','webSearch','imageView','imageGeneration','mcpToolCall','dynamicToolCall','contextCompaction'].includes(next.type)) {
      next.status ||= method === 'item/started' ? 'inProgress' : 'completed';
    }
    if(index<0)turn.items.push(next);else turn.items[index]=preserveSummary(turn.items[index],next);
    return true;
  }
  let item=turn.items.find(row=>row.id===params.itemId);
  if(!item){
    const type=method==='item/plan/delta'?'plan':method.includes('agentMessage')?'agentMessage':method.includes('reasoning')?'reasoning':method.includes('commandExecution')?'commandExecution':null;
    if(!type)return false;
    item={id:params.itemId,type,text:'',summary:[],status:'inProgress'};turn.items.push(item);
  }
  if(method==='item/agentMessage/delta'){delete turn.liveError;state.liveError=null;item.text=(item.text||'')+(params.delta||'');}
  else if(method==='item/plan/delta'&&item.status!=='completed')item.text=(item.text||'')+(params.delta||'');
  else if(method==='item/reasoning/summaryTextDelta') {
    const index=params.summaryIndex??0;
    if(!Array.isArray(item.summary))item.summary=typeof item.summary==='string'?[item.summary]:[];
    const part=item.summary[index];
    const text=typeof part==='string'?part:part?.text;
    item.summary[index]=(typeof text==='string'?text:'')+(params.delta||'');
  }
  else if(method==='item/reasoning/summaryPartAdded')return false;
  else if(method==='item/commandExecution/outputDelta')item.aggregatedOutput=((item.aggregatedOutput||'')+(params.delta||'')).slice(-64000);
  else return false;
  return true;
}

export class ModernDesktopClient extends EventEmitter {
  constructor({controlThreadIds=[],timeoutMs=30000,readinessTimeoutMs=timeoutMs+2000,descriptorPath,historyReader}={}) {
    super();this.controls=new Set(controlThreadIds);this.states=new Map();this.revisions=new Map();this.loads=new Map();this.settings=new Map();this.dirty=new Set();this.timeoutMs=timeoutMs;this.readinessTimeoutMs=readinessTimeoutMs;this.requestLogs=[];this.metricsFetchedAt=0;
    this.historyReader=historyReader;
    this.watching=new Set();
    this.statusReads=new Map();
    this.initializing=new Set();
    this.watchOperations=new Map();
    this.wantedWatches=new Set();
    this.loadStates=new Map();
    this.pendingEvents=new Map();
    this.pendingEventOverflows=new Set();
    this.maxPendingEventsPerThread=512;
    this.descriptorPath=descriptorPath||path.join(process.env.LOCALAPPDATA,'CodexLAN','secrets','live-bridge.local.json');
    this.initialized=false;this.closed=false;this.cursor=0;this.lastEventSequence=0;this.clientId=randomUUID();
  }
  async readEndpoint(){
    this.endpoint=JSON.parse(await readFile(this.descriptorPath,'utf8'));
    if(!/^http:\/\/127\.0\.0\.1:\d+$/.test(this.endpoint.origin)||typeof this.endpoint.token!=='string')throw Error('本机实时桥地址无效');
  }
  async reloadDesktop(){
    if(!this.initialized)throw Error('电脑实时桥未连接');
    const {id}=await this.http('/reload',{}, {timeoutMs:3000,extraTimeoutMs:0});
    if(!/^[a-f0-9]{32}$/.test(id))throw Error('请先在电脑端热重载新版兼容桥');
    // A page refresh may replace the extension backend and its loopback endpoint.
    const probe=new ModernDesktopClient({descriptorPath:this.descriptorPath});
    const deadline=Date.now()+21000;
    while(Date.now()<deadline){
      await delay(400);
      try{
        await probe.readEndpoint();
        const result=await probe.http('/reload',undefined,{timeoutMs:1200,extraTimeoutMs:0});
        if(result.ready && result.receipt===id)return;
      }catch{/* Restarting. */}
    }
    throw Error('未收到新版页面回执，请先检查电脑端，避免重复刷新');
  }
  async connect(){
    await this.readEndpoint();
    const health=await this.http('/health',undefined,{timeoutMs:Math.min(this.timeoutMs,3000),extraTimeoutMs:0});if(!health.ready)throw Error('Codex++ 实时聊天兼容桥尚未就绪');
    this.archiveAvailable=health.methods?.includes('thread/archive')===true;
    this.tasksAvailable=health.tasks===true;
    this.statusOnlyAvailable=health.statusOnly===true;
    this.historyEditAvailable=health.methods?.includes('lan/history-edit')===true;
    this.queueResumeAvailable=Array.isArray(health.methods)&&health.methods.includes('thread/queue/start');
    this.initialized=true;this.closed=false;void this.poll();
    this.proxyTimer=setInterval(()=>void this.refreshProxyStatus(),1200);
    this.proxyTimer.unref();
  }
  // Read the same loopback helper as Codex++'s /proxy-status route. A renderer
  // reload is not required, even when another extension prevents hot reload.
  async refreshProxyStatus() {
    if (!this.initialized || this.closed || this.readingProxy || !this.watching.size) return;
    this.readingProxy=true;
    try {
      const response=await fetch('http://127.0.0.1:57321/proxy-status',{
        method:'POST',headers:{'content-type':'application/json'},body:'{}',redirect:'error',signal:AbortSignal.timeout(2000),
      });
      if (!response.ok) return;
      const data=await response.json();
      if(this.closed || !this.initialized || data?.status!=='ok' || !Array.isArray(data.requests))return;
      this.publishRequests(data.requests);
    } catch { /* The helper is optional. Previously reported phases expire on the bridge. */ }
    finally { this.readingProxy=false; }
  }
  publishRequests(requests) {
    const observedAtMs=Date.now();
    const grouped = new Map();
    for (const item of requests) {
      const conversationId = String(item?.threadId || '').replace(/^local:/,'').trim();
      if (!this.watching.has(conversationId)) continue;
      const entry = grouped.get(conversationId);
      if (entry) entry.count++;
      else grouped.set(conversationId, { request: item, count: 1 });
    }
    for(const conversationId of this.watching) {
      const match = grouped.get(conversationId);
      const request = match?.request;
      const last=Array.isArray(request?.attemptDetails) ? request.attemptDetails.at(-1) : null;
      const status=request ? {
        phase:String(request.phase || '').slice(0,32), model:String(request.upstreamModel || request.model || '').slice(0,180),
        relayName:requestRelayLabel(request.relayName),
        firstTokenMs:Math.max(0, Number(request.firstTokenMs) || 0),
        startedAtMs:Number(request.startedAtMs)||0, autoRetries:Number(request.autoRetries)||0,
        attempts:Number(request.attempts)||0, estimatedOutputTokens:Number(request.estimatedOutputTokens)||0,
        additional:match.count-1, lastError:taskFailureDetail({error:last?.code || last?.message}).slice(0,80),
      } : null;
      this.emit('proxyStatus',{conversationId,status,observedAtMs});
    }
  }
  async http(route,body,{timeoutMs=this.timeoutMs,extraTimeoutMs=2000}={}) {
    const safeRoute=requestRoute(route);
    let response;
    try {
      response=await fetch(this.endpoint.origin+route,{method:body===undefined?'GET':'POST',headers:{authorization:'Bearer '+this.endpoint.token,...body===undefined?{}:{'content-type':'application/json'}},body:body===undefined?undefined:JSON.stringify(body),signal:AbortSignal.timeout(timeoutMs+extraTimeoutMs),redirect:'error'});
    } catch (error) {
      error.route=safeRoute;
      error.stage='bridge-connect';
      throw error;
    }
    let result;
    try {
      result=await response.json();
    } catch (cause) {
      const error=Error('实时桥返回无效响应');
      error.status=response.status;
      error.route=safeRoute;
      error.stage='bridge-response';
      error.cause=cause;
      throw error;
    }
    if(!response.ok) {
      const error=Error((route==='/reload'||body?.method && /^(thread\/(goal\/|compact\/|fork)|lan\/answer)/.test(body.method)) && result?.error
        ? String(result.error).slice(0,220) : `实时桥请求失败（HTTP ${response.status}）`);
      error.status=response.status;
      error.route=safeRoute;
      error.stage='bridge-http';
      throw error;
    }
    return result;
  }
  async rpc(method,params,timeout={}){if(this.closed||!this.initialized)throw Error('桌面实时接口已断开');return(await this.http('/rpc',{method,params},timeout)).result;}
  async threadStatus(threadId) {
    if (!this.initialized || this.closed) return;
    if (!this.statusOnlyAvailable) return this.readThreadStatus(threadId,1800);
    // A throttled renderer can answer after the phone's sidebar request has ended.
    // Keep one read per chat, with a bounded lifetime and no extra subscription.
    const reads=this.statusReads;
    for(const [id,row] of reads)if(row.expiresAt<=Date.now() && !row.waiters)reads.delete(id);
    let row=reads.get(threadId);
    if(!row){
      if(reads.size>=32)return;
      row={expiresAt:Infinity,waiters:0};
      reads.set(threadId,row);
      row.pending=this.readThreadStatus(threadId,10000).then(value=>{
        row.expiresAt=Date.now()+3000;
        return value;
      }).catch(error=>{
        if(reads.get(threadId)===row)reads.delete(threadId);
        throw error;
      });
    }
    row.waiters++;
    let timer;
    const timeout=Symbol();
    try{
      const value=await Promise.race([row.pending,new Promise(resolve=>{timer=setTimeout(resolve,1800,timeout);})]);
      if(value===timeout || !this.initialized || this.closed || reads.get(threadId)!==row)return;
      row.expiresAt=0;
      return value;
    }finally{
      clearTimeout(timer);
      row.waiters--;
      if(row.waiters===0 && row.expiresAt===0 && reads.get(threadId)===row)reads.delete(threadId);
    }
  }
  async readThreadStatus(threadId,timeoutMs) {
    const timeout = {timeoutMs,extraTimeoutMs:0};
    const params = {threadId,includeTurns:false};
    // Older extensions require a watch even for a read. Its owner must never
    // overlap a real subscription started while this request is in flight.
    const watch = !this.statusOnlyAvailable && !this.watching.has(threadId)
      ? {threadId,clientId:randomUUID()} : null;
    try {
      if (watch) await this.http('/watch',{...watch,following:true},timeout);
      const result = this.statusOnlyAvailable
        ? (await this.http('/rpc',{method:'thread/read',params,statusOnly:true},timeout)).result
        : await this.rpc('thread/read',params,timeout);
      if (result?.thread?.id !== threadId) return;
      const type = result.thread.status?.type;
      if (type === 'active') return true;
      if (['idle','notLoaded','unloaded','systemError'].includes(type)) return false;
    } finally {
      if (watch) await this.http('/watch',{...watch,following:false},timeout).catch(()=>{});
    }
  }
  async discoverOwner(id){if(!this.initialized)throw Error('桌面实时接口未初始化');return 'codexpp-native-local';}
  enableThreadControl(id){this.controls.add(id);}
  guard(id){if(!this.controls.has(id))throw Error('此聊天未授权手机控制');}
  bufferPendingEvent(id,event){
    let events=this.pendingEvents.get(id);
    if(!events){events=[];this.pendingEvents.set(id,events);}
    if(events.length>=this.maxPendingEventsPerThread){
      events.shift();
      this.pendingEventOverflows.add(id);
    }
    events.push(event);
  }
  applyWatchedEvent(id,state,event){
    const {method,params}=event;
    if(method==='lan/refresh'||method==='thread/reverted'){
      void this.refreshAfterEdit(id).catch(()=>{});
      return false;
    }
    if(method==='thread/settings/updated')this.captureSettings(id,params);
    if(method==='thread/queue/changed'){
      void this.refreshQueue(id).catch(()=>{});
      return false;
    }
    const applied=applyNativeEvent(state,method,params);
    const latest=state.turns.at(-1);
    if(applied && latest && latest.turnId===(params.turnId||params.turn?.id) &&
        (method==='turn/started'||method==='turn/completed'||method==='item/started'||method.endsWith('/delta'))){
      if(method==='turn/started'||method==='turn/completed')latest.ownerEnded=method==='turn/completed';
      if(!latest.ownerEnded && ['interrupted','cancelled'].includes(latest.status))latest.status='inProgress';
      latest.activityEpoch=(state.timelineEpoch||0)+1;
      delete latest.confirmStop;
    }
    if(applied&&this.tasksAvailable&&method==='item/completed'&&params.item?.type==='collabAgentToolCall'){
      void this.readChildren(id,state,false);
    }
    if(applied && (method.startsWith('item/')||method.startsWith('turn/')))state.timelineEpoch=(state.timelineEpoch||0)+1;
    if(this.tasksAvailable && (method==='thread/status/changed'||method==='serverRequest/resolved')){
      void this.readTaskState(id,state).catch(()=>{});
    }
    if(applied&&method==='turn/completed'){
      void this.refreshCompletedTurn(id,params.turn.id||params.turn.turnId).catch(()=>{});
    }
    return applied;
  }
  async followThread(id){
    const operation={};
    this.watchOperations.set(id,operation);
    this.wantedWatches.add(id);
    const readinessDeadline=Date.now()+this.readinessTimeoutMs;
    const readinessHttp=(route,body)=>{
      const timeoutMs=readinessDeadline-Date.now();
      if(timeoutMs<=0)throw Error('桌面聊天就绪确认超时');
      return this.http(route,body,{timeoutMs,extraTimeoutMs:0});
    };
    const readinessRpc=(method,params)=>{
      const timeoutMs=readinessDeadline-Date.now();
      if(timeoutMs<=0)throw Error('桌面聊天就绪确认超时');
      return this.rpc(method,params,{timeoutMs,extraTimeoutMs:0});
    };
    const isCurrent=()=>!this.closed&&this.watchOperations.get(id)===operation&&this.wantedWatches.has(id);
    const cleanupIfUnwanted=async()=>{
      if(this.wantedWatches.has(id))return;
      this.watching.delete(id);
      await this.http('/watch',{threadId:id,following:false,clientId:this.clientId}).catch(()=>{});
    };
    this.initializing.add(id);
    try {
      await readinessHttp('/watch',{threadId:id,following:true,clientId:this.clientId});
      if(!isCurrent()){await cleanupIfUnwanted();return;}
      this.watching.add(id);
      let resumed=await readinessRpc('thread/read',{threadId:id,includeTurns:false});
      if(!isCurrent()){await cleanupIfUnwanted();return;}
      if(['notLoaded','unloaded'].includes(resumed.thread?.status?.type))resumed=await readinessRpc('thread/resume',{threadId:id,excludeTurns:true});
      if(!isCurrent()){await cleanupIfUnwanted();return;}
      this.captureSettings(id,resumed);
      const thread=resumed.thread;
      if(!thread?.id)throw Error('桌面未确认聊天已加载');
      if(['notLoaded','unloaded'].includes(thread.status?.type))throw Error('桌面聊天仍未加载');
      const state={id,cwd:thread.cwd,turns:[],requests:[],ownerPending:true,threadRuntimeStatus:thread.status,latestThreadSettings:this.settings.get(id),latestModel:this.settings.get(id)?.model};
      state.accessMode=resumed.accessMode;
      this.states.set(id,state);
      this.initializing.delete(id);
      const pending=this.pendingEvents.get(id)||[];
      this.pendingEvents.delete(id);
      for(const event of pending)this.applyWatchedEvent(id,state,event);
      if(this.pendingEventOverflows.delete(id))this.emit('protocolMismatch',{conversationId:id});
    } catch(error) {
      if(!isCurrent()){await cleanupIfUnwanted();return;}
      this.initializing.delete(id);
      if(!this.states.has(id))this.pendingEvents.delete(id);
      throw error;
    }
    if(!isCurrent())return;
    this.publish(id);
    if(this.tasksAvailable)void this.readGoal(id).catch(()=>{});
    void this.refresh(id).catch(()=>{});
  }
  async archiveThread(id){
    this.guard(id);
    // A sidebar action can target an unopened chat. Watch it without resuming it.
    const temporary=!this.watching.has(id);
    if(temporary)await this.http('/watch',{threadId:id,following:true,clientId:this.clientId});
    try{
      await this.rpc('thread/archive',{threadId:id});
      return {id,archived:true};
    }finally{
      if(temporary&&!this.watching.has(id))await this.http('/watch',{threadId:id,following:false,clientId:this.clientId}).catch(()=>{});
    }
  }
  captureSettings(id,response){
    const settings=response.threadSettings||response.settings||{};
    const previous=this.settings.get(id)||{};
    const model=settings.model||response.model||response.thread?.model;
    if(model)this.settings.set(id,{...previous,...settings,model,reasoningEffort:settings.reasoningEffort??settings.effort??response.reasoningEffort??response.thread?.reasoningEffort??previous.reasoningEffort,effort:settings.effort??settings.reasoningEffort??response.reasoningEffort??response.thread?.reasoningEffort??previous.effort,serviceTier:settings.serviceTier??response.serviceTier??previous.serviceTier??'default'});
  }
  async refreshCompletedTurn(id,turnId){
    const state=this.states.get(id);
    const result=await this.rpc('thread/turns/list',{threadId:id,limit:1,sortDirection:'desc',itemsView:'full'});
    let latest=result.data?.[0];
    if(latest?.id!==turnId)return;
    if(latest.localItems && this.historyReader?.rawTurns){
      [latest]=await this.historyReader.rawTurns(id,1);
    }
    if(this.states.get(id)!==state || latest?.id!==turnId || !latest.items?.length)return;
    const turn=state.turns.find(row=>row.turnId===turnId);
    if(!turn || normalizeTurn(latest).status!==turn.status)return;
    if (latest.error) turn.error = latest.error;
    const streamed=new Map(turn.items.map(item=>[item.id,item]));
    turn.items=latest.items.map(item=>preserveSummary(streamed.get(item.id),item));
    this.publish(id);
  }
  async refresh(id){
    const state=this.states.get(id);
    if(!state)return;
    if(this.loads.has(id)&&this.loadStates.get(id)===state)return this.loads.get(id);
    let operation;
    operation=(async()=>{
      const epoch=state.timelineEpoch;
      const initial=new Set(state.turns.map(turn=>turn.turnId));
      let result;
      try{result=await this.rpc('thread/turns/list',{threadId:id,limit:50,sortDirection:'desc',itemsView:'full'});}
      catch(error){if(!/not materialized yet.*before first user message/.test(error.message))throw error;result={data:[]};}
      if(this.states.get(id)!==state)return;
      const rows=result.data||[];
      if(rows.some(turn=>turn.localItems)&&this.historyReader?.rawTurns){
        const saved=await this.historyReader.rawTurns(id,rows.length).catch(()=>[]);
        if(this.states.get(id)!==state)return;
        const byId = new Map(saved.map(turn => [turn.id, turn]));
        for (const turn of rows) if (turn.localItems) {
          const stored = byId.get(turn.id);
          turn.items = stored?.items || [];
          if (stored?.error && turn.status === 'failed') turn.error = stored.error;
        }
      }
      const loaded=rows.slice().reverse().map(normalizeTurn);
      if(epoch!==state.timelineEpoch){
        // A slow history reply may predate a new turn or the last streamed plan delta.
        const byId=new Map(loaded.map(row=>[row.turnId,row]));
        for(const live of state.turns){
          const saved=byId.get(live.turnId);
          if(!saved){
            if(!initial.has(live.turnId)||live.activityEpoch>(epoch||0))loaded.push(live);
            continue;
          }
          const items=new Map(saved.items.map(item=>[item.id,item]));
          for(const item of live.items)if(!items.has(item.id)||item.type==='plan'||live.status==='inProgress')items.set(item.id,item);
          saved.items=[...items.values()];
          if(live.activityEpoch>(epoch||0)||(saved.status==='inProgress'&&live.status!=='inProgress'))saved.status=live.status;
        }
      }
      // A persisted interrupt can briefly precede the next owner event. Confirm
      // once, without delaying a real turn/completed, a failure or an edit.
      const last=loaded.at(-1), prior=state.turns.at(-1);
      if(last && last.turnId===prior?.turnId){
        last.ownerEnded=prior.ownerEnded;
        if(prior.status==='inProgress' && ['interrupted','cancelled'].includes(last.status) &&
            !prior.ownerEnded && !last.error && (!prior.confirmStop||Date.now()<prior.confirmStop)){
          const deadline=prior.confirmStop||Date.now()+2200;
          loaded[loaded.length-1]={...prior,confirmStop:deadline};
          if(!prior.confirmStop)setTimeout(async()=>{
            await this.loads.get(id)?.catch(()=>{});
            if(!this.closed&&this.states.get(id)===state&&state.turns.at(-1)?.confirmStop===deadline)
              void this.refresh(id).catch(()=>{});
          },2250).unref();
        }
      }
      state.turns=loaded.slice(-50);
      state.ownerPending=false;
      state.canonicalWindow=true;
      if(this.tasksAvailable){
        void this.readTaskState(id,state).catch(()=>{});
        void this.readChildren(id,state,true);
      }
      state.latestThreadSettings=this.settings.get(id)||state.latestThreadSettings;
      // A native roundtrip completed against the desktop-owned app-server.
      this.publish(id);
      if(this.states.get(id)===state)await this.refreshQueue(id,state).catch(()=>{});
    })().finally(()=>{
      if(this.loads.get(id)===operation){this.loads.delete(id);this.loadStates.delete(id);}
    });
    this.loads.set(id,operation);
    this.loadStates.set(id,state);
    return operation;
  }
  publish(id, urgent = false){
    const state=this.states.get(id);if(!state||this.closed)return;
    const revision=(this.revisions.get(id)||0)+1;this.revisions.set(id,revision);
    this.emit('threadState',{conversationId:id,urgent,change:{type:'snapshot',revision,conversationState:state}});
  }
  flush(){if(this.flushTimer)return;this.flushTimer=setTimeout(()=>{this.flushTimer=null;for(const id of this.dirty)this.publish(id);this.dirty.clear();},75);this.flushTimer.unref();}
  async poll(){
    if(this.closed)return;
    try{
      const batch=await this.http('/events?after='+this.cursor);this.cursor=batch.cursor;
      const transitions = new Set(), replies = new Set();
      for(const event of batch.events||[]){
        // The bridge assigns a monotonic sequence to every native event. A
        // repeated page (or a duplicated row in a recovered batch) must not
        // append the same text delta twice. A new client starts at zero, so a
        // restarted bridge gets a fresh sequence space with no stale state.
        const sequence=Number(event?.sequence);
        if(Number.isSafeInteger(sequence)&&sequence>0){
          if(sequence<=this.lastEventSequence)continue;
          this.lastEventSequence=sequence;
        }
        const id=event.params?.threadId,state=this.states.get(id);
        if(['thread/status/changed','turn/started','turn/completed'].includes(event.method))this.statusReads.delete(id);
        if(!state){
          if(id&&(this.initializing.has(id)||this.watching.has(id)))this.bufferPendingEvent(id,event);
          continue;
        }
        if(this.applyWatchedEvent(id,state,event)){
          const type = event.params.item?.type;
          if (event.method === 'item/agentMessage/delta') replies.add(id);
          if (event.method === 'turn/completed' || (event.method === 'item/completed' && type === 'agentMessage') ||
              (event.method === 'item/started' || event.method === 'item/completed') &&
              ['commandExecution','fileChange','imageView','contextCompaction'].includes(type)) transitions.add(id);
          this.dirty.add(id);
        }
      }
      // A native poll already batches tokens. Leave the final pacing to the phone stream.
      for (const id of replies) {
        if (transitions.has(id)) continue;
        this.dirty.delete(id);
        this.publish(id);
      }
      for (const id of transitions) {
        this.dirty.delete(id);
        this.publish(id, true);
      }
      if (this.dirty.size) this.flush();
      if(batch.gap||!this.checkedAt||Date.now()-this.checkedAt>5000){
        this.checkedAt=Date.now();const health=await this.http('/health');if(!health.ready)throw Error('Codex 实时桥已离线');
        // Repair missed notifications after an interrupted page/RPC connection.
        const changed=(this.tasksAvailable===true)!==(health.tasks===true);
        this.tasksAvailable=health.tasks===true;
        if(batch.gap||changed)for(const id of this.states.keys()){
          if(this.tasksAvailable)void this.readGoal(id).catch(()=>{});
          void this.refresh(id).catch(()=>{});
        }
      }
      if(this.states.size>0&&Date.now()-this.metricsFetchedAt>2000){
        this.metricsFetchedAt=Date.now();
        void this.http('/usage-metrics').then(res=>{if(Array.isArray(res?.requestLogs))this.requestLogs=res.requestLogs;}).catch(()=>{});
      }
    }catch(error){if(!this.closed){this.statusReads.clear();this.initialized=false;this.emit('transportError',error);this.emit('disconnected');}return;}
    const active = [...this.states.values()].some(state => state.turns.at(-1)?.status === 'inProgress');
    this.pollTimer=setTimeout(()=>void this.poll(),active ? 60 : 180);this.pollTimer.unref();
  }
  // Readiness is published from thread/read; history remains pending until
  // the canonical turn window is loaded independently.
  async loadHistory(id){
    if(!this.states.has(id))throw Error('桌面未加载此会话');
    await this.refresh(id);
    return {loaded:true};
  }
  async readModelSettings(id){return this.settings.get(id)||{};}
  async updateAccess(id,type){
    this.guard(id);
    if(!['readOnly','workspaceWrite','dangerFullAccess'].includes(type))throw Error('无效权限');
    const permissions={readOnly:':read-only',workspaceWrite:':workspace',dangerFullAccess:':danger-full-access'}[type];
    const approvalPolicy=type==='dangerFullAccess'?'never':'on-request';
    await this.rpc('thread/settings/update',{threadId:id,permissions,approvalPolicy,approvalsReviewer:'user'});
    const result=await this.rpc('thread/read',{threadId:id,includeTurns:false});
    const state=this.states.get(id);
    this.captureSettings(id,result);
    for(let i=0;i<20&&state?.latestThreadSettings?.sandboxPolicy?.type!==type;i++)
      await new Promise(resolve=>setTimeout(resolve,50));
    const actual=result.threadSettings??result.settings??state?.latestThreadSettings;
    if((actual?.sandboxPolicy?.type??result.accessMode)!==type||actual?.approvalPolicy!==approvalPolicy)
      throw Error('电脑未确认所选权限，请刷新核对');
    state.latestThreadSettings=actual;
    state.accessMode=type;
    this.publish(id);
  }
  async updateModelSettings(id,model,effort,{serviceTier}={}){
    this.guard(id);
    await this.rpc('thread/settings/update',{threadId:id,model,effort,...serviceTier===undefined?{}:{serviceTier:serviceTier==='default'?null:serviceTier}});
    // Re-read the desktop's effective settings; do not fabricate an applied ack.
    const resumed=await this.rpc('thread/read',{threadId:id,includeTurns:false});this.captureSettings(id,resumed);
    const actual=this.settings.get(id);const state=this.states.get(id);
    if(state){state.latestThreadSettings=actual;state.latestModel=actual?.model;this.publish(id);}
    return{applied:actual?.model===model&&actual?.reasoningEffort===effort};
  }
  async readChildren(id,state,restore){
    if(!this.historyReader?.childSummary)return;
    const agents=projectTasks(state).tasks.agents;
    if(!agents.length)return;
    const names=state.agentNames??=new Map();
    const pending=this.childReads??=new WeakMap();
    if(!pending.has(state))pending.set(state,new Set());
    const reading=pending.get(state);
    const wanted=new Set(agents.map(a=>a.id));
    for(const key of names.keys())if(!wanted.has(key))names.delete(key);
    // Background reads never hold up the first snapshot or run on every text delta.
    let changed=false;
    for(const agent of agents.reverse()){
      if(this.states.get(id)!==state)return;
      const child=agent.id;
      const recover=restore&&['pendingInit','running'].includes(agent.status);
      if(reading.has(child)||(!recover&&names.has(child)))continue;
      reading.add(child);
      const epoch=state.timelineEpoch,update=state.agentUpdates?.get(child);
      try{
        const info=await this.historyReader.childSummary(id,child,recover);
        if(this.states.get(id)!==state)return;
        if(info?.name&&names.get(child)!==info.name){names.set(child,info.name);changed=true;}
        if(recover&&info?.status&&state.timelineEpoch===epoch&&state.agentUpdates?.get(child)===update){
          changed=taskEvent(state,'lan/agent',{id:child,status:info.status,message:info.message})||changed;
        }
      }catch{/* A freshly spawned child may not have a persisted thread yet. */}
      finally{reading.delete(child);}
    }
    if(changed&&this.states.get(id)===state)this.publish(id);
  }
  async readTaskState(id,state){
    const epoch=state.taskRead=(state.taskRead||0)+1;
    const progress=state.progress;
    const data=await this.rpc('lan/task-state',{threadId:id});
    if(this.states.get(id)!==state||epoch!==state.taskRead)return;
    let changed=false;
    if(data.model&&!this.settings.get(id)?.model){
      this.captureSettings(id,{model:data.model,reasoningEffort:data.effort});
      state.latestThreadSettings=this.settings.get(id);
      changed=true;
    }
    if(Array.isArray(data.requests)){
      const nextSignature=JSON.stringify(data.requests);
      const previousSignature=state.requestStateSignature??JSON.stringify(state.requests);
      if(previousSignature!==nextSignature){state.requests=data.requests;changed=true;}
      cacheRequestStateSignature(state,nextSignature);
    }
    if(progress===state.progress&&data.steps?.length&&data.turnId===state.turns.at(-1)?.turnId&&state.progress?.turnId!==data.turnId){
      state.progress={turnId:data.turnId,steps:data.steps};changed=true;
    }
    if(changed)this.publish(id);
  }
  async readGoal(id,command){
    const state=this.states.get(id);
    if(!state||!this.tasksAvailable)throw Error('请升级电脑端插件和实时兼容桥');
    if(command)this.guard(id);
    const epoch=state.goalRead=(state.goalRead||0)+1;
    const previous=state.goalEpoch;
    const clear=command?.op==='goal-clear';
    const method=clear?'clear':command?'set':'get';
    const result=await this.rpc('thread/goal/'+method,{threadId:id,...(clear?{origin:'user'}:command?goalChange(command):{})});
    if(clear?!result.cleared:!Object.hasOwn(result,'goal'))throw Error('桌面未确认目标变更');
    if(this.states.get(id)!==state||epoch!==state.goalRead||previous!==state.goalEpoch)return;
    state.goal=clear?null:result.goal;
    this.publish(id);
  }
  async compact(id){
    this.guard(id);
    const state=this.states.get(id);
    if(state.compaction?.status==='inProgress')throw Error('上下文正在压缩');
    const pending=state.compaction={status:'inProgress'};
    this.publish(id);
    try{await this.rpc('thread/compact/start',{threadId:id});}
    catch(error){if(state.compaction===pending){state.compaction={status:'failed'};this.publish(id);}throw error;}
  }
  async fork(id){
    this.guard(id);
    const result=await this.rpc('thread/fork',{threadId:id,excludeTurns:true,deferGoalContinuation:true});
    if(!result.thread?.id||result.thread.id===id)throw Error('电脑未返回新分支');
    return result.thread;
  }
  async startTurn(id,text,{attachments=[],input,mode,expectedPlanTurn}={}){
    this.guard(id);
    const params={threadId:id,input:Array.isArray(input)&&input.length?input:attachmentInput(text,attachments)};
    if(expectedPlanTurn){
      params.expectedPlanTurn=expectedPlanTurn;
      params.turnTrigger='plan_implementation';
    }
    if(mode){
      if(!this.tasksAvailable)throw Error('请升级电脑端插件和实时兼容桥');
      const settings=this.settings.get(id);
      if(!settings?.model)throw Error('电脑模型尚未就绪，请稍后再试');
      params.collaborationMode={mode,settings:{model:settings.model,reasoning_effort:settings.reasoningEffort||null,developer_instructions:null}};
    }
    return this.rpc('turn/start',params);
  }
  async refreshAfterEdit(id) {
    // A read started before a history replacement can still be in flight.
    const pending = this.loads.get(id);
    if (pending) await pending.catch(() => {});
    if (!this.closed && this.states.has(id)) await this.refresh(id);
  }
  async editHistory(id, {turnId, messageId, latestTurnId, text}) {
    this.guard(id);
    if (!this.historyEditAvailable) throw Error('电脑端暂不支持历史消息编辑');
    try {
      const result = await this.rpc('lan/history-edit', {threadId:id, turnId, messageId, latestTurnId, text});
      if (!result?.accepted) throw Error('电脑尚未确认编辑结果，请同步后检查');
    } finally {
      // Re-read on uncertain delivery as well. Never retry a revert automatically.
      await this.refreshAfterEdit(id).catch(() => this.emit('protocolMismatch', {conversationId:id}));
    }
  }
  async steerTurn(id,text,{attachments=[],input}={}){this.guard(id);const turn=this.states.get(id)?.turns.at(-1);return this.rpc('turn/steer',{threadId:id,input:Array.isArray(input)&&input.length?input:attachmentInput(text,attachments),...(turn?.status==='inProgress'?{expectedTurnId:turn.turnId}:{})});}

  async interruptTurn(id,turnId){this.guard(id);return this.rpc('turn/interrupt',{threadId:id,turnId});}
  async refreshQueue(id,expectedState){
    const result=await this.rpc('thread/queue/list',{threadId:id,limit:100});
    if(expectedState&&this.states.get(id)!==expectedState)return [];
    const messages=(result.data||[]).map(row=>({id:row.id,clientUserMessageId:row.clientUserMessageId,prompt:(row.input||[]).filter(part=>part.type==='text').map(part=>part.text).join('\n'),input:row.input,serverQueued:true}));
    this.queues||=new Map();this.queues.set(id,messages);this.emit('queuedMessages',{conversationId:id,messages});return messages;
  }
  async setQueuedFollowUps(id,messages){
    this.guard(id);const current=await this.refreshQueue(id);const existing=new Set(current.map(row=>row.id));
    const additions=messages.filter(row=>!existing.has(row.id));
    if(additions.length!==1)throw Error('队列已变化，请刷新后重试');
    const row=additions[0],attachments=row.attachments||[];
    const text=row.context?.prompt??row.prompt??row.text??'';
    await this.rpc('thread/queue/add',{threadId:id,clientUserMessageId:row.id,input:attachmentInput(text,attachments)});await this.refreshQueue(id);
  }
  async removeQueuedMessage(id,messageId){this.guard(id);await this.rpc('thread/queue/delete',{threadId:id,queuedSubmissionId:messageId});await this.refreshQueue(id);}
  async editQueuedMessage(id,messageId,text){
    this.guard(id);
    const current=await this.refreshQueue(id),index=current.findIndex(row=>row.id===messageId);
    if(index<0)throw Error('排队消息已变化，请刷新');
    const tail=current.slice(index);
    for(let i=tail.length-1;i>=0;i--)await this.rpc('thread/queue/delete',{threadId:id,queuedSubmissionId:tail[i].id});
    for(let i=0;i<tail.length;i++){
      const item=tail[i];
      let nextInput=item.input;
      if(i===0){
        const preserved=(Array.isArray(item.input)?item.input:[]).filter(part=>part&&part.type!=='text');
        nextInput=[{type:'text',text},...preserved];
      }
      await this.rpc('thread/queue/add',{threadId:id,clientUserMessageId:item.clientUserMessageId||item.id,input:Array.isArray(nextInput)&&nextInput.length?nextInput:attachmentInput(i===0?text:item.prompt,[])});
    }
    return this.refreshQueue(id);
  }
  async continueTurn(id,turnId){
    this.guard(id);
    const latest=await this.rpc('thread/turns/list',{threadId:id,limit:1,sortDirection:'desc',itemsView:'full'});
    const last=latest.data?.[0];
    if(!last || last.id!==turnId || !['interrupted','cancelled','failed'].includes(last.status?.type||last.status)
       || await this.readThreadStatus(id,1800)!==false)throw Error('任务已变化，请重新同步');
    return this.startTurn(id,'继续');
  }
  async resumeQueue(id,messageId){
    this.guard(id);const latest=await this.rpc('thread/turns/list',{threadId:id,limit:1,sortDirection:'desc',itemsView:'full'});
    if((latest.data||[]).some(turn=>(turn.status?.type||turn.status)==='inProgress'))throw Error('当前仍在执行，请等待停止完成后再继续队列');
    const result=await this.rpc('thread/queue/list',{threadId:id,limit:100}),first=result.data?.[0];
    if(!first||first.id!==messageId)throw Error('队列首条已变化，请刷新后重试');
    // Native start atomically consumes the queued submission, including all attachment inputs.
    const response=await this.rpc('thread/queue/start',{threadId:id,queuedSubmissionId:messageId});
    await this.refreshQueue(id);return response;
  }
  async replyCommandApproval(){throw Error('当前兼容模式请在电脑处理审批');}
  async replyFileApproval(){throw Error('当前兼容模式请在电脑处理审批');}
  async replyUserInput(id,requestId,answers){
    this.guard(id);
    if(!this.tasksAvailable)throw Error('请升级电脑端插件和实时兼容桥');
    const result=await this.rpc('lan/answer',{threadId:id,requestId,answers});
    if(!result?.accepted)throw Error('回答尚未确认');
    const state=this.states.get(id);
    if(state)void this.readTaskState(id,state).catch(()=>{});
  }
  recentRequests(){return this.requestLogs||[];}
  unfollowThread(id){
    this.statusReads.delete(id);
    this.wantedWatches.delete(id);this.watchOperations.delete(id);this.watching.delete(id);
    this.initializing.delete(id);this.pendingEvents.delete(id);this.pendingEventOverflows.delete(id);
    this.states.delete(id);this.loads.delete(id);this.loadStates.delete(id);
    if(this.initialized)void this.http('/watch',{threadId:id,following:false,clientId:this.clientId}).catch(()=>{});
  }
  close(){
    if(this.closed)return;
    this.closed=true;
    this.initialized=false;
    this.statusReads.clear();
    clearInterval(this.proxyTimer);
    clearTimeout(this.pollTimer);
    clearTimeout(this.flushTimer);
    for(const id of new Set([...this.watching,...this.initializing])){
      this.wantedWatches.delete(id);this.watchOperations.delete(id);
      void this.http('/watch',{threadId:id,following:false,clientId:this.clientId}).catch(()=>{});
    }
    this.states.clear();
    this.loads.clear();this.loadStates.clear();
    this.initializing.clear();
    this.pendingEvents.clear();
    this.pendingEventOverflows.clear();
  }
}
