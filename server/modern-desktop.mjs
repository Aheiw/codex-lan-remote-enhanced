import {EventEmitter} from 'node:events';
import {readFile} from 'node:fs/promises';
import {existsSync} from 'node:fs';
import path from 'node:path';
import {randomUUID} from 'node:crypto';
import {DesktopIpcClient,DEFAULT_PIPE} from './desktop-ipc.mjs';
import {attachmentInput} from './attachment-input.mjs';

export function createDesktopClient(options) {
  return existsSync(DEFAULT_PIPE) ? new DesktopIpcClient(options) : new ModernDesktopClient(options);
}
export function normalizeTurn(turn) {
  return {...turn,turnId:turn.turnId||turn.id,turnStartedAtMs:turn.turnStartedAtMs??(turn.startedAt?turn.startedAt*1000:undefined),status:turn.status?.type||turn.status,items:turn.items||[]};
}
export function applyNativeEvent(state,method,params) {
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
    if(method==='turn/completed')state.liveError=null;
    if(turn){delete turn.liveError;Object.assign(turn,next);}else state.turns.push(next);
    state.turns=state.turns.slice(-50);return true;
  }
  if(!turn){turn={turnId,turnStartedAtMs:Date.now(),status:'inProgress',items:[]};state.turns.push(turn);}
  if(method==='item/started'||method==='item/completed') {
    delete turn.liveError;state.liveError=null;
    const index=turn.items.findIndex(row=>row.id===params.item?.id);
    if(index<0)turn.items.push(params.item);else turn.items[index]=params.item;
    return true;
  }
  let item=turn.items.find(row=>row.id===params.itemId);
  if(!item){
    const type=method.includes('agentMessage')?'agentMessage':method.includes('reasoning')?'reasoning':method.includes('commandExecution')?'commandExecution':null;
    if(!type)return false;
    item={id:params.itemId,type,text:'',summary:[],status:'inProgress'};turn.items.push(item);
  }
  if(method==='item/agentMessage/delta'){delete turn.liveError;state.liveError=null;item.text=(item.text||'')+(params.delta||'');}
  else if(method==='item/reasoning/summaryTextDelta') {const index=params.summaryIndex||0;if(!Array.isArray(item.summary))item.summary=[];item.summary[index]=(item.summary[index]||'')+(params.delta||'');}
  else if(method==='item/reasoning/summaryPartAdded')return false;
  else if(method==='item/commandExecution/outputDelta')item.aggregatedOutput=((item.aggregatedOutput||'')+(params.delta||'')).slice(-64000);
  else return false;
  return true;
}

export class ModernDesktopClient extends EventEmitter {
  constructor({controlThreadIds=[],timeoutMs=30000,descriptorPath}={}) {
    super();this.controls=new Set(controlThreadIds);this.states=new Map();this.revisions=new Map();this.loads=new Map();this.settings=new Map();this.dirty=new Set();this.timeoutMs=timeoutMs;this.requestLogs=[];this.metricsFetchedAt=0;
    this.descriptorPath=descriptorPath||path.join(process.env.LOCALAPPDATA,'CodexLAN','secrets','live-bridge.local.json');
    this.initialized=false;this.closed=false;this.cursor=0;this.clientId=randomUUID();
  }
  async connect(){
    this.endpoint=JSON.parse(await readFile(this.descriptorPath,'utf8'));
    if(!/^http:\/\/127\.0\.0\.1:\d+$/.test(this.endpoint.origin)||typeof this.endpoint.token!=='string')throw Error('本机实时桥地址无效');
    const health=await this.http('/health');if(!health.ready)throw Error('Codex++ 实时聊天兼容桥尚未就绪');
    this.queueResumeAvailable=Array.isArray(health.methods)&&health.methods.includes('thread/queue/start');
    this.initialized=true;this.closed=false;void this.poll();
  }
  async http(route,body) {
    const response=await fetch(this.endpoint.origin+route,{method:body===undefined?'GET':'POST',headers:{authorization:'Bearer '+this.endpoint.token,...body===undefined?{}:{'content-type':'application/json'}},body:body===undefined?undefined:JSON.stringify(body),signal:AbortSignal.timeout(this.timeoutMs+2000),redirect:'error'});
    const result=await response.json();if(!response.ok)throw Error(result.error||'实时桥请求失败');return result;
  }
  async rpc(method,params){if(this.closed||!this.initialized)throw Error('桌面实时接口已断开');return(await this.http('/rpc',{method,params})).result;}
  async discoverOwner(id){if(!this.initialized)throw Error('桌面实时接口未初始化');return 'codexpp-native-local';}
  enableThreadControl(id){this.controls.add(id);}
  guard(id){if(!this.controls.has(id))throw Error('此聊天未授权手机控制');}
  async followThread(id){
    await this.http('/watch',{threadId:id,following:true,clientId:this.clientId});
    let resumed=await this.rpc('thread/read',{threadId:id,includeTurns:false});
    if(['notLoaded','unloaded'].includes(resumed.thread?.status?.type))resumed=await this.rpc('thread/resume',{threadId:id,excludeTurns:true});
    this.captureSettings(id,resumed);
    const thread=resumed.thread;
    if(!thread?.id)throw Error('桌面未确认聊天已加载');
    this.states.set(id,{id,cwd:thread.cwd,turns:[],requests:[],threadRuntimeStatus:thread.status,latestThreadSettings:this.settings.get(id),latestModel:this.settings.get(id)?.model});
    await this.refresh(id);
  }
  captureSettings(id,response){
    const settings=response.threadSettings||response.settings||{};
    const previous=this.settings.get(id)||{};
    const model=settings.model||response.model||response.thread?.model;
    if(model)this.settings.set(id,{...previous,...settings,model,reasoningEffort:settings.reasoningEffort??settings.effort??response.reasoningEffort??response.thread?.reasoningEffort??previous.reasoningEffort,effort:settings.effort??settings.reasoningEffort??response.reasoningEffort??response.thread?.reasoningEffort??previous.effort,serviceTier:settings.serviceTier??response.serviceTier??previous.serviceTier??'default'});
  }
  async refresh(id){
    if(this.loads.has(id))return this.loads.get(id);
    const operation=(async()=>{
      let result;
      try{result=await this.rpc('thread/turns/list',{threadId:id,limit:50,sortDirection:'desc',itemsView:'full'});}
      catch(error){if(!/not materialized yet.*before first user message/.test(error.message))throw error;result={data:[]};}
      const state=this.states.get(id);if(!state)return;
      state.turns=(result.data||[]).slice().reverse().map(normalizeTurn);
      state.latestThreadSettings=this.settings.get(id)||state.latestThreadSettings;
      // A native roundtrip completed against the desktop-owned app-server.
      this.publish(id);
      await this.refreshQueue(id).catch(()=>{});
    })().finally(()=>this.loads.delete(id));
    this.loads.set(id,operation);return operation;
  }
  publish(id){
    const state=this.states.get(id);if(!state||this.closed)return;
    const revision=(this.revisions.get(id)||0)+1;this.revisions.set(id,revision);
    this.emit('threadState',{conversationId:id,change:{type:'snapshot',revision,conversationState:state}});
  }
  flush(){if(this.flushTimer)return;this.flushTimer=setTimeout(()=>{this.flushTimer=null;for(const id of this.dirty)this.publish(id);this.dirty.clear();},75);this.flushTimer.unref();}
  async poll(){
    if(this.closed)return;
    try{
      const batch=await this.http('/events?after='+this.cursor);this.cursor=batch.cursor;
      for(const event of batch.events||[]){
        const id=event.params?.threadId,state=this.states.get(id);if(!state)continue;
        if(event.method==='thread/settings/updated')this.captureSettings(id,event.params);
        if(event.method==='thread/queue/changed'){void this.refreshQueue(id).catch(()=>{});continue;}
        if(applyNativeEvent(state,event.method,event.params)){this.dirty.add(id);this.flush();}
      }
      if(batch.gap||!this.checkedAt||Date.now()-this.checkedAt>5000){
        this.checkedAt=Date.now();const health=await this.http('/health');if(!health.ready)throw Error('Codex 实时桥已离线');
        // Repair missed notifications after an interrupted page/RPC connection.
        if(batch.gap)for(const id of this.states.keys())void this.refresh(id).catch(()=>{});
      }
      if(this.states.size>0&&Date.now()-this.metricsFetchedAt>2000){
        this.metricsFetchedAt=Date.now();
        void this.http('/usage-metrics').then(res=>{if(Array.isArray(res?.requestLogs))this.requestLogs=res.requestLogs;}).catch(()=>{});
      }
    }catch(error){if(!this.closed){this.initialized=false;this.emit('transportError',error);this.emit('disconnected');}return;}
    this.pollTimer=setTimeout(()=>void this.poll(),180);this.pollTimer.unref();
  }
  async loadHistory(id){await this.refresh(id);return{loaded:true};}
  async readModelSettings(id){return this.settings.get(id)||{};}
  async updateModelSettings(id,model,effort,{serviceTier}={}){
    this.guard(id);
    await this.rpc('thread/settings/update',{threadId:id,model,effort,...serviceTier===undefined?{}:{serviceTier:serviceTier==='default'?null:serviceTier}});
    // Re-read the desktop's effective settings; do not fabricate an applied ack.
    const resumed=await this.rpc('thread/read',{threadId:id,includeTurns:false});this.captureSettings(id,resumed);
    const actual=this.settings.get(id);const state=this.states.get(id);
    if(state){state.latestThreadSettings=actual;state.latestModel=actual?.model;this.publish(id);}
    return{applied:actual?.model===model&&actual?.reasoningEffort===effort};
  }
  async startTurn(id,text,{attachments=[],input}={}){this.guard(id);return this.rpc('turn/start',{threadId:id,input:Array.isArray(input)&&input.length?input:attachmentInput(text,attachments)});}
  async steerTurn(id,text,{attachments=[],input}={}){this.guard(id);const turn=this.states.get(id)?.turns.at(-1);return this.rpc('turn/steer',{threadId:id,input:Array.isArray(input)&&input.length?input:attachmentInput(text,attachments),...(turn?.status==='inProgress'?{expectedTurnId:turn.turnId}:{})});}

  async interruptTurn(id,turnId){this.guard(id);return this.rpc('turn/interrupt',{threadId:id,turnId});}
  async refreshQueue(id){
    const result=await this.rpc('thread/queue/list',{threadId:id,limit:100});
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
  async replyUserInput(){throw Error('当前兼容模式请在电脑处理原生问题卡片');}
  recentRequests(){return this.requestLogs||[];}
  unfollowThread(id){this.states.delete(id);if(this.initialized)void this.http('/watch',{threadId:id,following:false,clientId:this.clientId}).catch(()=>{});}
  close(){if(this.closed)return;this.closed=true;this.initialized=false;clearTimeout(this.pollTimer);clearTimeout(this.flushTimer);for(const id of this.states.keys())void this.http('/watch',{threadId:id,following:false,clientId:this.clientId}).catch(()=>{});this.states.clear();}
}
