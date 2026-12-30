import {EventEmitter} from 'node:events';
import {readFile} from 'node:fs/promises';
import {existsSync} from 'node:fs';
import path from 'node:path';
import {randomUUID} from 'node:crypto';
import {setTimeout as delay} from 'node:timers/promises';
import {DesktopIpcClient,DEFAULT_PIPE} from './desktop-ipc.mjs';
import {turnStart,userText,visibleSummary} from './turn-timeline.mjs';
import {attachmentInput} from './attachment-input.mjs';
import {taskFailureDetail} from './task-failure.mjs';
import {taskEvent,goalChange,projectTasks} from './thread-tasks.mjs';

// Match the loopback RPC body budget in codexpp-live-bridge/backend.mjs.
const bridgeRequestBytes = 8 * 1024 * 1024;

export function createDesktopClient(options) {
  return existsSync(DEFAULT_PIPE) ? new DesktopIpcClient(options) : new ModernDesktopClient(options);
}
function sameAttempt(a,b) {
  const start=turnStart(a), other=turnStart(b);
  return !start || !other || start===other;
}
function observedModel(response) {
  const settings = response.threadSettings ?? response.settings ?? {};
  const tier = settings.serviceTier === undefined ? response.serviceTier : settings.serviceTier;
  return {
    model:settings.model || response.model || response.thread?.model,
    reasoningEffort:settings.reasoningEffort ?? settings.effort ?? response.reasoningEffort ?? response.thread?.reasoningEffort,
    serviceTier:tier === null ? 'default' : tier,
  };
}
export function normalizeTurn(turn) {
  return {...turn,turnId:turn.turnId||turn.id,turnStartedAtMs:turnStart(turn),status:turn.status?.type||turn.status,items:turn.items||[]};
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
  if (previous?.type === item.type && (item.type === 'agentMessage' || item.type === 'plan') &&
      previous.text && (!item.text || (item.type==='agentMessage' && item.text.length<previous.text.length &&
        previous.text.startsWith(item.text)))) item = {...item, text:previous.text};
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

// A completion read is supplementary. A persisted prefix can lag the owner
// even when the turn ID and its terminal status already match.
function missingReply(live, saved, supplementary=false) {
  // Saved history may fill gaps, but it must contain the visible replies in order.
  let cursor=0;
  for(const {type,id,text} of live){
    if(type!=='agentMessage' || !text)continue;
    while(cursor<saved.length && (saved[cursor].type!=='agentMessage' || saved[cursor].id!==id))cursor++;
    const body=saved[cursor++]?.text;
    if(!body || (supplementary ? !body.startsWith(text) : body.length<text.length && text.startsWith(body)))return true;
  }
  return false;
}

function stopAfterCompletion(live,next) {
  return live?.status==='completed' && !live.error && !next.error &&
    (next.status==='interrupted' || next.status==='cancelled');
}

// A stale stop can arrive as either a window or a sparse turn notification.
// A replacement answer, changed input or complete stop is still authoritative.
function lostFinalReply(live,next) {
  const final=live.items.findLast(item=>item.type==='agentMessage' && item.text);
  if(!final?.id || (next.replyId && next.replyId!==final.id))return false;
  const input=next.items.findLast(item=>item.type==='userMessage');
  if(input){
    const prior=live.items.findLast(item=>item.type==='userMessage');
    if(prior && (prior.id!==input.id || userText(prior.content)!==userText(input.content)))return false;
  }
  const last=next.items.findLast(item=>item.type==='agentMessage');
  if(!last)return true;
  if(last.id===final.id)return !last.text || (last.text.length<final.text.length && final.text.startsWith(last.text));
  // A window can end on earlier commentary with the final message missing.
  return live.items.some(item=>item.type==='agentMessage' && item.id===last.id && item.text===last.text) &&
    !next.items.some(item=>item.type==='agentMessage' && item.id===final.id);
}

// The owner may have more text from the outage between the old prefix and
// the deltas seen on the new watch. Accept a complete body, never splice guesses.
function extendsReply(stored, live, turnId, boundary) {
  if(stored?.type!=='agentMessage' || !live.text || !(stored.text?.length>live.text.length))return false;
  if(stored.text.startsWith(live.text))return true;
  return boundary?.turnId===turnId && boundary.id===live.id && live.text.length>boundary.length &&
    stored.text.startsWith(live.text.slice(0,boundary.length)) && stored.text.endsWith(live.text.slice(boundary.length));
}

function matchesLargeTurn(owner, stored) {
  if(!stored || stored.id!==owner.id || !Array.isArray(stored.items) || stored.items.length!==owner.itemCount)return false;
  const reply=stored.items.findLast(item=>item.type==='agentMessage');
  return reply?.id===owner.replyId && reply?.text?.length===owner.replyLength;
}

function hydrateLocalTurn(turn,local,prior,afterEdit) {
  // The owner supplies status; a terminal notification may precede completion.
  // An explicit replacement must not inherit data from the pre-edit attempt.
  if(!afterEdit && prior && sameAttempt(turn,prior)){
    turn.turnStartedAtMs??=turnStart(prior);
    if(turn.status==='failed' && !turn.error && prior.error && !prior.error.willRetry &&
        (prior.status==='failed' || prior.status==='inProgress'))turn.error=prior.error;
  }
  const stored=local && sameAttempt(turn,local) ? local : undefined;
  const legacy=turn.itemCount===undefined;
  turn.replyPending=!matchesLargeTurn(turn,stored) && (!afterEdit || !legacy);
  turn.items=stored?.items || [];
  if(turn.status!=='failed' || turn.error || !stored?.error || stored.error.willRetry ||
      (stored.status?.type||stored.status)!=='failed')return;
  // Legacy bridges omit the shape proof. Check the visible replies instead.
  if(legacy ? afterEdit || !prior || !missingReply(prior.items,turn.items,true) : !turn.replyPending){
    turn.error=stored.error;
  }
}

export function applyNativeEvent(state,method,params) {
  const task=taskEvent(state,method,params);
  if(task!==undefined) {
    if(task && method==='serverRequest/resolved') cacheRequestStateSignature(state,JSON.stringify(state.requests));
    return task;
  }
  if(method==='thread/settings/updated') {state.latestThreadSettings={...params.threadSettings};state.latestModel=params.threadSettings?.model;return true;}
  if(method==='thread/status/changed') {state.threadRuntimeStatus=params.status;return true;}
  if(method==='error') {
    const turnId=params.turnId||params.turn?.id||params.turn?.turnId;
    const latest=state.turns.at(-1);
    const turn=turnId?state.turns.find(row=>row.turnId===turnId):latest;
    if(turn && params.turn && !sameAttempt(turn,params.turn))return false;
    const compact=state.compaction;
    const failedCompact=!params.willRetry && compact?.status==='inProgress' &&
      (!turnId || (compact.turnId ? compact.turnId===turnId : turn===latest && !!turn));
    if(failedCompact)state.compaction={...compact,status:'failed'};
    // Only an unscoped error can fall back to the tip. Its explicit target
    // may have left the window, even while its compaction is still pending.
    if(turnId && !turn)return failedCompact;
    // A retry or terminal error can arrive while the owner history is in flight.
    state.timelineEpoch=(state.timelineEpoch||0)+1;
    if(turn)turn.activityEpoch=state.timelineEpoch;
    const err=params.error&&typeof params.error==='object'?params.error:{message:String(params.message||params.error||'error')};
    if(params.willRetry===true) {
      const retryError={...err,willRetry:true};
      if(turn===latest)state.liveError=retryError;
      if(turn)turn.liveError=retryError;
    } else {
      if(turn===latest)state.liveError=null;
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
  // A replay outside the retained window must not be appended as a new tip.
  if(!turn && params.turn && (state.resuming || state.unconfirmedTail) && state.turns.length &&
      turnStart(params.turn)<turnStart(state.turns.at(-1)))return false;
  if(method==='turn/started'||method==='turn/completed') {
    const next=normalizeTurn(params.turn);
    // A newer start owns a fresh row at the same position. A replay from
    // before it must not reopen or finish that row.
    if(turn && !sameAttempt(turn,next)){
      if(turnStart(next)<turnStart(turn))return false;
      const index=state.turns.indexOf(turn);
      turn={};
      state.turns[index]=turn;
    }
    if(method==='turn/started' && turn?.ownerEnded)return false;
    if(method==='turn/completed' && stopAfterCompletion(turn,next) && lostFinalReply(turn,next))return false;
    if(turn)next.turnStartedAtMs??=turnStart(turn);
    if(method==='turn/started' && next.turnStartedAtMs===undefined){
      next.turnStartedAtMs=turn?.turnStartedAtMs??Date.now();
      next.startEstimated=true;
    }
    if(!turn || turn===state.turns.at(-1))state.liveError=null;
    if(method==='turn/completed'){
      if(turn && next.items.some(item=>item.type==='agentMessage' && item.text))delete turn.replyPending;
      if(state.compaction?.status==='inProgress'&&
          (state.compaction.turnId===turnId||next.items.some(item=>item.type==='contextCompaction'))){
        state.compaction={turnId,status:next.status==='completed'?'completed':'failed'};
      }
      if (next.status === 'failed' && !next.error && turn?.error) next.error = turn.error;
      if (next.status === 'completed' && turn && !next.error) delete turn.error;
    }
    // A repeated start can follow the first delta, and completion can contain
    // only the final message. Neither notification is a replacement window.
    if(turn?.items?.length){
      const [first,second]=method==='turn/started'?[next.items,turn.items]:[turn.items,next.items];
      const items=new Map(first.map(item=>[item.id,item]));
      for(const item of second)items.set(item.id,preserveSummary(items.get(item.id),item));
      next.items=[...items.values()];
    }
    if(turn){
      delete turn.liveError;
      if(!next.startEstimated)delete turn.startEstimated;
      Object.assign(turn,next);
    }else state.turns.push(next);
    state.turns=state.turns.slice(-50);return true;
  }
  // Item notifications can update an attempt, but cannot replace an existing one.
  if(turn && params.turn && !sameAttempt(turn,params.turn))return false;
  if(!turn){
    const start=params.turn ? turnStart(params.turn) : undefined;
    turn={turnId,turnStartedAtMs:start??Date.now(),status:'inProgress',items:[]};
    if(start===undefined)turn.startEstimated=true;
    state.turns.push(turn);
  }
  if(method==='item/started'||method==='item/completed') {
    if (!params.item?.id) return false;
    delete turn.liveError;
    if(turn===state.turns.at(-1))state.liveError=null;
    const index=turn.items.findIndex(row=>row.id===params.item.id);
    const next = { ...params.item };
    if(method==='item/completed' && next.type==='agentMessage' && next.text)delete turn.replyPending;
    if(method==='item/started'&&index>=0&&(turn.items[index].status==='completed'||
        (next.type==='agentMessage'&&turn.items[index].text)))return false;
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
  if(method==='item/agentMessage/delta'){
    delete turn.liveError;
    if(turn===state.turns.at(-1))state.liveError=null;
    item.text=(item.text||'')+(params.delta||'');
  }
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
    const health=await this.readPoll('/health');
    if(this.closed)return;
    if(!health.ready)throw Error('Codex++ 实时聊天兼容桥尚未就绪');
    this.archiveAvailable=health.methods?.includes('thread/archive')===true;
    this.tasksAvailable=health.tasks===true;
    this.statusOnlyAvailable=health.statusOnly===true;
    this.historyEditAvailable=health.methods?.includes('lan/history-edit')===true;
    this.queueResumeAvailable=Array.isArray(health.methods)&&health.methods.includes('thread/queue/start');
    // Establish the event boundary before any watch can buffer the old bridge
    // backlog. Those deltas may already be in the last displayed timeline.
    // Even older helpers return the current cursor when the filter matches no rows.
    const boundary=await this.readPoll('/events?after='+Number.MAX_SAFE_INTEGER);
    if(this.closed)return;
    if(!Number.isSafeInteger(boundary.cursor) || boundary.cursor<0)throw Error('实时桥事件游标无效');
    this.lastEventSequence=this.cursor=boundary.cursor;
    this.checkedAt=Date.now();
    this.initialized=true;
    this.schedulePoll();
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
      if (body?.method === 'thread/settings/update' && result?.error?.startsWith?.('桌面操作超时'))
        error.reason='OUTCOME_UNCONFIRMED';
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
    if (method==='turn/started' || method==='turn/completed') {
      const turnId = params.turn?.turnId || params.turn?.id;
      if (!turnId || (params.turnId && params.turnId!==turnId) ||
          (params.turn.items != null && !Array.isArray(params.turn.items))) {
        throw Error('实时轮次通知不完整');
      }
    }
    if(method==='lan/refresh'||method==='thread/reverted'){
      // Oversized events also request a refresh, without replacing history.
      const replaced=method==='thread/reverted'||params.historyReplaced===true;
      void this.refreshAfterEdit(id,replaced).catch(()=>{
        if(replaced && this.states.get(id)===state && !state.resuming)this.emit('protocolMismatch',{conversationId:id});
      });
      return false;
    }
    if(method==='thread/settings/updated'){
      this.captureSettings(id,params);
      this.emit('modelSettings',id,state,params);
    }
    if(method==='thread/queue/changed'){
      void this.refreshQueue(id).catch(()=>{});
      return false;
    }
    const becameIdle=method==='thread/status/changed' && params.status?.type==='idle' &&
      state.threadRuntimeStatus?.type!=='idle';
    const applied=applyNativeEvent(state,method,params);
    const latest=state.turns.at(-1);
    if(applied && latest && latest.turnId===(params.turnId||params.turn?.id) &&
        (method==='turn/started'||method==='turn/completed'||method==='item/started'||method==='item/completed'||method.endsWith('/delta'))){
      if(method==='turn/started'||method==='turn/completed')latest.ownerEnded=method==='turn/completed';
      if(method!=='item/completed' && !latest.ownerEnded && ['interrupted','cancelled'].includes(latest.status))latest.status='inProgress';
      latest.activityEpoch=(state.timelineEpoch||0)+1;
      delete latest.confirmStop;
      delete state.unconfirmedTail;
    }
    if(becameIdle && state.unconfirmedTail){
      // A read started while active cannot certify a later idle window.
      state.unconfirmedTail={anchor:state.unconfirmedTail.anchor,epoch:state.timelineEpoch};
      this.confirmMissingTail(id,state);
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
  async followThread(id,owner,retained){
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
      if(thread?.id!==id)throw Error('桌面未确认聊天已加载');
      if(['notLoaded','unloaded'].includes(thread.status?.type))throw Error('桌面聊天仍未加载');
      const state={id,cwd:thread.cwd,turns:[],requests:[],ownerPending:true,threadRuntimeStatus:thread.status,latestThreadSettings:this.settings.get(id),latestModel:this.settings.get(id)?.model};
      // Reopening a watched chat can race events applied during thread/read.
      // Keep only this subscription's timeline, never its previous permissions.
      const current=this.states.get(id);
      const previous=current || (retained?.id===id && (retained.replacementPending || retained.canonicalWindow ||
        (retained.ownerPending && retained.turns?.length)) ? retained : null);
      if(previous){
        // A new transport owns no requests or controls from the old one.
        // Its event handlers mutate turns, so the bridge's snapshot must stay independent.
        state.turns=current ? previous.turns : structuredClone(previous.turns);
        state.timelineEpoch=previous.timelineEpoch;
        state.canonicalWindow=previous.canonicalWindow;
        state.historyReplaced=previous.historyReplaced;
        state.editEpoch=previous.editEpoch;
        state.replacementPending=previous.replacementPending;
        if(previous.unconfirmedTail){
          // Carry the read-only boundary, not the old watch's timer or retry flags.
          state.unconfirmedTail={anchor:previous.unconfirmedTail.anchor,epoch:state.timelineEpoch};
        }
        if(!current || current.resuming || current.unconfirmedTail){
          state.resuming=true;
          state.resumeEpoch=previous.resumeEpoch ?? previous.timelineEpoch ?? 0;
          const tip=previous.turns.at(-1);
          const reply=tip?.items?.findLast(item=>item.type==='agentMessage' && item.text);
          if(reply)state.resumeReply=previous.resumeReply ?? {turnId:tip.turnId,id:reply.id,length:reply.text.length};
        }
      }
      state.accessMode=resumed.accessMode;
      this.states.set(id,state);
      this.initializing.delete(id);
      const pending=this.pendingEvents.get(id)||[];
      this.pendingEvents.delete(id);
      let repair = this.pendingEventOverflows.delete(id);
      for (const event of pending) {
        try { this.applyWatchedEvent(id,state,event); }
        catch { repair = true; }
      }
      if (repair) {
        this.emit('protocolMismatch',{conversationId:id});
        return;
      }
      // The bridge may display new text while the watch is still read-only.
      if(state.resuming){
        this.publish(id);
        await this.refresh(id);
      }
    } catch(error) {
      if(!isCurrent()){await cleanupIfUnwanted();return;}
      this.initializing.delete(id);
      if(!this.states.has(id))this.pendingEvents.delete(id);
      throw error;
    }
    if(!isCurrent())return;
    if(this.states.get(id)?.ownerPending)this.publish(id);
    if(this.tasksAvailable)void this.readGoal(id).catch(()=>{});
    if(this.states.get(id)?.ownerPending)void this.refresh(id).catch(()=>{});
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
    const {model,reasoningEffort,serviceTier}=observedModel(response);
    if(model)this.settings.set(id,{...previous,...settings,model,
      reasoningEffort:reasoningEffort??previous.reasoningEffort,effort:settings.effort??reasoningEffort??previous.effort,
      serviceTier:serviceTier??previous.serviceTier??'default'});
  }
  async refreshCompletedTurn(id,turnId){
    const state=this.states.get(id);
    const turn=state?.turns.find(row=>row.turnId===turnId);
    if(!turn)return;
    const epoch=state.timelineEpoch, edit=state.editEpoch;
    const result=await this.rpc('thread/turns/list',{threadId:id,limit:1,sortDirection:'desc',itemsView:'full'});
    let latest=result.data?.[0];
    if(latest?.id!==turnId || normalizeTurn(latest).status!==turn.status || !sameAttempt(turn,latest))return;
    if(latest.localItems && this.historyReader?.rawTurns){
      const [stored]=await this.historyReader.rawTurns(id,1);
      if(!stored || !sameAttempt(latest,stored) || !sameAttempt(turn,stored) ||
          (latest.itemCount!==undefined && !matchesLargeTurn(latest,stored)))return;
      latest=latest.error?{...stored,error:latest.error}:stored;
    }
    if(this.states.get(id)!==state || state.timelineEpoch!==epoch || state.editEpoch!==edit ||
        !state.turns.includes(turn) || latest?.id!==turnId || !latest.items?.length ||
        normalizeTurn(latest).status!==turn.status || missingReply(turn.items,latest.items,true))return;
    if (turn.status === 'failed' && !turn.error && latest.error && !latest.error.willRetry) turn.error = latest.error;
    const streamed=new Map(turn.items.map(item=>[item.id,item]));
    turn.items=latest.items.map(item=>preserveSummary(streamed.get(item.id),item));
    this.publish(id);
  }
  confirmMissingTail(id,state){
    const pending=state.unconfirmedTail;
    if(pending.scheduled || (pending.checkedActive && state.threadRuntimeStatus?.type!=='idle'))return;
    pending.scheduled=true;
    setTimeout(async()=>{
      if(this.states.get(id)!==state || state.unconfirmedTail!==pending)return;
      await this.loads.get(id)?.catch(()=>{});
      if(this.closed || this.states.get(id)!==state || state.unconfirmedTail!==pending)return;
      pending.scheduled=false;
      if(state.threadRuntimeStatus?.type!=='idle')pending.checkedActive=true;
      try {
        await this.refresh(id,pending);
      } catch (error) {
        if(this.closed || this.states.get(id)!==state || state.unconfirmedTail!==pending)return;
        // A quiet chat may have no further events to wake a failed read.
        // Retry once, then let the bridge repair only this subscription.
        if(pending.retried || (error.status>=400 && error.status<500)){
          this.emit('protocolMismatch',{conversationId:id});
          return;
        }
        pending.retried=true;
        pending.checkedActive=false;
        this.confirmMissingTail(id,state);
      }
    },3000).unref();
  }
  async refresh(id,confirmation){
    const state=this.states.get(id);
    if(!state)return;
    if(this.loads.has(id)&&this.loadStates.get(id)===state)return this.loads.get(id);
    let operation;
    operation=(async()=>{
      const afterEdit=state.replacementPending===true;
      const epoch=afterEdit ? state.timelineEpoch : state.resumeEpoch ?? state.timelineEpoch;
      const edit=state.editEpoch;
      const initial=new Map(state.turns.map(turn=>[turn.turnId,turn]));
      let result;
      try{result=await this.rpc('thread/turns/list',{threadId:id,limit:50,sortDirection:'desc',itemsView:'full'});}
      catch(error){if(!/not materialized yet.*before first user message/.test(error.message))throw error;result={data:[]};}
      if(this.states.get(id)!==state || edit!==state.editEpoch)return;
      // The same exchange can deliver a history response and queue its last
      // delta. Drain that page against the retained prefix before installing it.
      if(state.resuming && this.pollTimer){
        if(this.polling)await this.polling;
        if(this.initialized)await this.poll();
        if(!this.initialized || this.states.get(id)!==state || edit!==state.editEpoch)return;
      }
      const loaded=(result.data||[]).slice().reverse().map(normalizeTurn);
      if(loaded.some(turn=>turn.localItems)){
        const saved=await this.historyReader?.rawTurns?.(id,loaded.length).catch(()=>[]) || [];
        if(this.states.get(id)!==state || edit!==state.editEpoch)return;
        const byId = new Map(saved.map(turn => [turn.id, turn]));
        for (const turn of loaded) if (turn.localItems) {
          hydrateLocalTurn(turn,byId.get(turn.id),initial.get(turn.turnId),afterEdit);
        }
      }
      if(state.turns.length){
        const byId=new Map(loaded.map(row=>[row.turnId,row]));
        const tip=loaded.at(-1);
        const oldTip=tip ? state.turns.findIndex(turn=>turn.turnId===tip.turnId) : -1;
        // On the first read, buffered notifications can be the entire live
        // window. They need not share any IDs with the preceding history.
        const firstWindow=state.ownerPending && !state.canonicalWindow && oldTip<0;
        const earlierTip=oldTip>=0 && oldTip<state.turns.length-1 && sameAttempt(state.turns[oldTip],tip);
        const recovering=state.resuming || !!state.unconfirmedTail;
        // A reused ID can still point to an earlier attempt. With no shared ID,
        // compare the incoming tip to the oldest retained turn.
        const boundary=state.turns[oldTip<0 ? 0 : oldTip];
        const olderWindow=recovering && tip && turnStart(tip)<turnStart(boundary);
        const lagging=!afterEdit && (!tip || firstWindow || earlierTip || olderWindow);
        // Earlier turns can still receive tool results. They invalidate an
        // idle confirmation but cannot establish that the missing tip is live.
        const tailUpdated=state.turns.at(-1).activityEpoch>(epoch??0);
        const anchor=state.unconfirmedTail?.anchor;
        const sameBoundary=anchor && tip ? anchor.turnId===tip.turnId && sameAttempt(anchor,tip) : anchor===tip;
        const confirmed=confirmation && state.unconfirmedTail===confirmation &&
          state.threadRuntimeStatus?.type==='idle' && confirmation.epoch===state.timelineEpoch && sameBoundary;
        if(!lagging || confirmed || tailUpdated)delete state.unconfirmedTail;
        else if(recovering){
          if(!state.unconfirmedTail || !sameBoundary){
            state.unconfirmedTail={anchor:tip && {turnId:tip.turnId,turnStartedAtMs:turnStart(tip)}};
          }
          state.unconfirmedTail.epoch=state.timelineEpoch;
        }
        for(const [index,live] of state.turns.entries()){
          const saved=byId.get(live.turnId);
          const newer=live.activityEpoch>(epoch||0) || !initial.has(live.turnId);
          if(!saved){
            if(newer || (lagging && !confirmed && index>oldTip &&
                (live.activityEpoch || live.status==='inProgress' || live.status==='completed' || recovering)))loaded.push(live);
            continue;
          }
          if(!sameAttempt(live,saved)){
            // Different attempts cannot supply each other's items or outcome.
            const confirmedTip=confirmed && saved===tip;
            if(!afterEdit && (newer || (recovering && !confirmedTip)) && turnStart(live)>turnStart(saved)){
              loaded[loaded.indexOf(saved)]=live;
            }
            continue;
          }
          if(!afterEdit)saved.turnStartedAtMs??=turnStart(live);
          const protect=!afterEdit &&
            (recovering || live.activityEpoch || live.status==='inProgress' || live.status==='completed' || saved.replyPending);
          const stop=protect && stopAfterCompletion(live,saved);
          const incomplete=protect && (stop ? lostFinalReply(live,saved) : missingReply(live.items,saved.items,saved.replyPending));
          if(!newer && !incomplete)continue;
          if(incomplete){
            // Appending a missing early message after the final reply would
            // make it the visible tail. Keep the known live sequence intact.
            saved.items=live.items;
          }else{
            const items=new Map(saved.items.map(item=>[item.id,item]));
            for(const item of live.items){
              const stored=items.get(item.id);
              if(item.type==='agentMessage' && extendsReply(stored,item,live.turnId,state.resumeReply))continue;
              if(!stored || item.type==='plan' || live.status==='inProgress' || item.type==='agentMessage')items.set(item.id,item);
            }
            saved.items=[...items.values()];
          }
          saved.activityEpoch=live.activityEpoch;
          if(newer || (stop && incomplete) || (saved.status==='inProgress'&&live.status!=='inProgress')){
            // A late read cannot pair the live outcome with a different attempt's error.
            saved.status=live.status;
            saved.turnStartedAtMs??=turnStart(live);
            if(live.error)saved.error=live.error;
            else delete saved.error;
            if(live.liveError)saved.liveError=live.liveError;
            else delete saved.liveError;
          }
        }
      }
      // A persisted interrupt can briefly precede the next owner event. Confirm
      // once, without delaying a real turn/completed, a failure or an edit.
      const last=loaded.at(-1), prior=state.turns.at(-1);
      const sameTip=last && prior && last.turnId===prior.turnId && sameAttempt(last,prior) &&
        (!afterEdit || prior.activityEpoch>(epoch||0));
      if(last?.replyPending && last.itemCount!==undefined && !(sameTip && prior.replyPending)){
        // One read-only catch-up per missing tip, never retry a command.
        setTimeout(async()=>{
          if(this.states.get(id)!==state)return;
          await this.loads.get(id)?.catch(()=>{});
          if(!this.closed && this.states.get(id)===state && state.turns.at(-1)===last && last.replyPending)
            void this.refresh(id).catch(()=>{});
        },900).unref();
      }
      if(sameTip){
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
      if(!sameTip || loaded.at(-1)?.status!=='inProgress')state.liveError=null;
      state.turns=loaded.slice(-50);
      if(afterEdit){
        state.historyReplaced=true;
        delete state.replacementPending;
      }
      delete state.resuming;
      delete state.resumeEpoch;
      delete state.resumeReply;
      if(state.unconfirmedTail)this.confirmMissingTail(id,state);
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
    const state=this.states.get(id);if(!state||state.replacementPending||this.closed)return;
    const revision=(this.revisions.get(id)||0)+1;this.revisions.set(id,revision);
    this.emit('threadState',{conversationId:id,urgent,change:{type:'snapshot',revision,conversationState:state}});
  }
  flush(){if(this.flushTimer)return;this.flushTimer=setTimeout(()=>{this.flushTimer=null;for(const id of this.dirty)this.publish(id);this.dirty.clear();},75);this.flushTimer.unref();}
  async readPoll(route) {
    try {
      const result=await this.http(route,undefined,{timeoutMs:Math.min(this.timeoutMs,3000),extraTimeoutMs:0});
      // An expired heartbeat has no explicit renderer failure reason.
      if(route!=='/health' || result.ready!==false || result.reason)return result;
    } catch(error) {
      const brokenBody=error.stage==='bridge-response' && error.status>=200 && error.status<300;
      if(error.stage!=='bridge-connect' && !brokenBody && !(error.status>=500 && error.status<600))throw error;
    }
    // Only retry this GET, never a whole event batch or a desktop command.
    await delay(400);
    if(this.closed)return;
    return this.http(route,undefined,{timeoutMs:Math.min(this.timeoutMs,2000),extraTimeoutMs:0});
  }
  poll(){
    if(this.closed)return;
    if(!this.polling){
      clearTimeout(this.pollTimer);
      this.polling=this.pollOnce().finally(()=>{this.polling=null;});
    }
    return this.polling;
  }
  async pollOnce(){
    try{
      const batch=await this.readPoll('/events?after='+this.cursor);
      if(this.closed)return;
      if(!Number.isSafeInteger(batch.cursor) || batch.cursor<this.cursor)throw Error('实时桥事件游标无效');
      this.cursor=batch.cursor;
      const transitions = new Set(), replies = new Set(), repairs = new Set();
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
        const id=event?.params?.threadId;
        if (!id) continue;
        const state=this.states.get(id);
        if(['thread/status/changed','turn/started','turn/completed'].includes(event.method))this.statusReads.delete(id);
        if(!state){
          if(this.initializing.has(id)||this.watching.has(id))this.bufferPendingEvent(id,event);
          continue;
        }
        try {
          if (!this.applyWatchedEvent(id,state,event)) continue;
        } catch {
          // The cursor covers the entire page. Drain other chats and repair only this watch.
          repairs.add(id);
          continue;
        }
        const type = event.params.item?.type;
        if (event.method === 'item/agentMessage/delta') replies.add(id);
        if (event.method === 'turn/completed' || (event.method === 'item/completed' && type === 'agentMessage') ||
            (event.method === 'item/started' || event.method === 'item/completed') &&
            ['commandExecution','fileChange','imageView','contextCompaction'].includes(type)) transitions.add(id);
        this.dirty.add(id);
      }
      for (const id of repairs) {
        this.dirty.delete(id);
        replies.delete(id);
        transitions.delete(id);
        this.emit('protocolMismatch',{conversationId:id});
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
        this.checkedAt=Date.now();
        const health=await this.readPoll('/health');
        if(this.closed)return;
        if(!health.ready)throw Error('Codex 实时桥已离线');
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
    this.schedulePoll();
  }
  schedulePoll(){
    const active = [...this.states.values()].some(state => state.turns.at(-1)?.status === 'inProgress');
    this.pollTimer=setTimeout(()=>void this.poll(),active ? 60 : 180);this.pollTimer.unref();
  }
  // Readiness is published from thread/read; history remains pending until
  // the canonical turn window is loaded independently.
  async loadHistory(id){
    const state=this.states.get(id);
    if(!state)throw Error('桌面未加载此会话');
    if(state.ownerPending || !state.canonicalWindow)await this.refresh(id);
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
    const state=this.states.get(id);
    if(!state)throw Error('桌面未加载此会话');
    const current=()=>!this.closed && this.states.get(id)===state;
    const matches=actual=>actual.model===model && actual.reasoningEffort===effort &&
      (serviceTier===undefined || actual.serviceTier===serviceTier);
    // A notification can arrive before the RPC reply, or while thread/read is stalled.
    // Only fields from one fresh observation count, never inherited cache values.
    const confirmed=Promise.withResolvers();
    let notification, timer;
    const observe=(threadId,source,params)=>{
      if(threadId!==id || source!==state || params.threadId!==id)return;
      notification=observedModel(params);
      if(matches(notification))confirmed.resolve();
    };
    this.on('modelSettings',observe);
    try {
      await this.rpc('thread/settings/update',{threadId:id,model,effort,...serviceTier===undefined?{}:{serviceTier:serviceTier==='default'?null:serviceTier}});
      if(!current())return {applied:false};
      if(!notification || !matches(notification)){
        const before=notification;
        const read=this.rpc('thread/read',{threadId:id,includeTurns:false}).catch(()=>null);
        const response=await Promise.race([read,confirmed.promise]);
        if(!current())return {applied:false};
        if(response?.thread?.id===id && before===notification && matches(observedModel(response))){
          this.captureSettings(id,response);
          notification=observedModel(response);
        }
        if(!notification || !matches(notification)){
          await Promise.race([confirmed.promise,new Promise(resolve=>{timer=setTimeout(resolve,1000);})]);
        }
      }
      if(!current() || !notification || !matches(notification))return {applied:false};
      state.latestThreadSettings=this.settings.get(id);
      state.latestModel=state.latestThreadSettings.model;
      this.publish(id,true);
      return {applied:true,verifiedSettings:state.latestThreadSettings};
    } finally {
      clearTimeout(timer);
      this.off('modelSettings',observe);
    }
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
  async refreshAfterEdit(id,replaced=true) {
    // A read started before a history replacement can still be in flight.
    const state=this.states.get(id);
    if(!state)return false;
    if(replaced){
      state.editEpoch=(state.editEpoch||0)+1;
      state.replacementPending=true;
      // The bridge holds the last published snapshot. Start incoming events
      // on a fresh timeline so reused IDs cannot append to pre-edit text.
      state.turns=[];
      delete state.resumeReply;
      delete state.unconfirmedTail;
      this.emit('historyReplacing',{conversationId:id,editEpoch:state.editEpoch});
    }
    const pending = this.loads.get(id);
    if (pending) await pending.catch(() => {});
    if (this.closed || this.states.get(id)!==state) return false;
    const edit = state.editEpoch;
    await this.refresh(id);
    return !this.closed && this.states.get(id)===state && state.editEpoch===edit;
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
    await this.rpc('thread/queue/add',{threadId:id,clientUserMessageId:row.id,input:attachmentInput(text,attachments)});
    return this.refreshAfterQueueWrite(id);
  }
  async refreshAfterQueueWrite(id){
    // The owner already confirmed the mutation. Never report a failed read as a failed write.
    try { return await this.refreshQueue(id); }
    catch { return {queueRefreshPending:true}; }
  }
  async removeQueuedMessage(id,messageId){this.guard(id);await this.rpc('thread/queue/delete',{threadId:id,queuedSubmissionId:messageId});await this.refreshQueue(id);}
  async editQueuedMessage(id,messageId,text){
    this.guard(id);
    const current=await this.refreshQueue(id),index=current.findIndex(row=>row.id===messageId);
    if(index<0)throw Error('排队消息已变化，请刷新');
    const tail=current.slice(index);
    // Validate the entire replacement before the first destructive request.
    const replacements=tail.map((item,i)=>{
      let nextInput=item.input;
      if(i===0){
        const preserved=(Array.isArray(item.input)?item.input:[]).filter(part=>part&&part.type!=='text');
        nextInput=[{type:'text',text},...preserved];
      }
      const params={threadId:id,clientUserMessageId:item.clientUserMessageId||item.id,input:Array.isArray(nextInput)&&nextInput.length?nextInput:attachmentInput(item.prompt,[])};
      if(Buffer.byteLength(JSON.stringify({method:'thread/queue/add',params}))>bridgeRequestBytes)
        throw Error('排队消息请求过大，未修改队列，请改用文本附件');
      return params;
    });
    for(let i=tail.length-1;i>=0;i--)await this.rpc('thread/queue/delete',{threadId:id,queuedSubmissionId:tail[i].id});
    for(const params of replacements)await this.rpc('thread/queue/add',params);
    return this.refreshAfterQueueWrite(id);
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
