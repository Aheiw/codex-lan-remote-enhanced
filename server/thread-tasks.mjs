import {hash} from 'node:crypto';

const digest = value => hash('sha256', JSON.stringify(value), 'hex').slice(0,24);
const emptyGoalVersion = digest(null);
const text = (value,limit=8000) => typeof value==='string' ? value.slice(0,limit) : '';

// Some desktop builds advertise plan events but provide no update_plan tool.
// Only use explicit, completed assistant reports in a phone-confirmed turn.
const progressRequest='如无原生计划工具，请在开始、调整和结束时单独回复完整的「执行进度」清单，每行用「待执行」「执行中」或「已完成」加空格和步骤名，如实汇报。';
export function planInstruction(body){
  return `${body.trim()}\n\n${progressRequest}`;
}
function readReport(message,streaming){
  let steps,latest,fence=false;
  for(const raw of message.split(/\r?\n/)){
    const line=raw.trim().replaceAll('**','');
    if(/^(?:```|~~~)/.test(line)){fence=!fence;steps=undefined;continue;}
    if(fence)continue;
    if(/^(?:#{1,4} )?执行进度[：:]?$/.test(line)){steps=[];continue;}
    if(!steps)continue;
    if(!line){
      if(steps.length){latest=steps;steps=undefined;}
      continue;
    }
    const match=/^(?:[-*] |\d+[.)、] *)?[「【]?(待执行|执行中|已完成)[」】]?[：: ]+(.{1,1000})$/.exec(line);
    if(!match||!match[2].trim()||steps.length>=100){steps=undefined;continue;}
    steps.push({step:match[2].trim(),status:({待执行:'pending',执行中:'inProgress',已完成:'completed'})[match[1]]});
  }
  return !streaming&&steps?.length?steps:latest;
}

export function taskEvent(state,method,params) {
  if(state.id&&params.threadId&&state.id!==params.threadId)return false;
  switch(method) {
    case 'thread/goal/updated':
    case 'thread/goal/cleared':
      if(method==='thread/goal/updated'&&!params.goal)return false;
      if(params.goal && (params.goal.threadId!==state.id || params.goal.updatedAt<state.goal?.updatedAt))return false;
      state.goal=params.goal??null;
      state.goalEpoch=(state.goalEpoch||0)+1;
      return true;
    case 'turn/plan/updated': {
      if(!Array.isArray(params.plan))return false;
      const last=state.turns.at(-1);
      if(last && last.turnId!==params.turnId && state.turns.some(t=>t.turnId===params.turnId))return false;
      state.progress={turnId:params.turnId,steps:params.plan,explanation:params.explanation};
      return true;
    }
    case 'serverRequest/resolved':
      state.requests=state.requests.filter(r=>r.id!==params.requestId);
      return true;
    case 'thread/compacted':
      if(state.compaction?.turnId && state.compaction.turnId!==params.turnId &&
        state.turns.some(turn=>turn.turnId===params.turnId)&&params.turnId!==state.turns.at(-1)?.turnId)return false;
      state.compaction={status:'completed',turnId:params.turnId};
      return true;
    case 'thread/tokenUsage/updated': {
      const usage=params.tokenUsage;
      if(!(usage?.modelContextWindow>0 && usage.last?.totalTokens>=0))return false;
      state.contextPercent=Math.min(100,Math.round(usage.last.totalTokens*1000/usage.modelContextWindow)/10);
      return true;
    }
    case 'lan/agent': {
      if(!/^[\w-]{1,128}$/.test(params.id))return false;
      const status=({active:'running',inProgress:'running',failed:'errored',interrupted:'interrupted',completed:'completed'})[params.status];
      if(!status)return false;
      state.agentUpdates??=new Map();
      state.agentUpdates.set(params.id,{status,message:text(params.message)});
      if(state.agentUpdates.size>256)state.agentUpdates.delete(state.agentUpdates.keys().next().value);
      return true;
    }
    default:return undefined;
  }
}

export function projectTasks(state, reports) {
  const agents=new Map();
  let plan={},compaction=state.compaction,lastCompaction,lastCompactionTurn;
  for(const turn of state.turns){
    let requested,reported;
    for(const item of turn.items||[]){
      if(item.type==='userMessage'){
        const input=item.content?.find(part=>part.type==='text'&&part.text?.endsWith(progressRequest));
        if(input)requested=input.text.slice(0,-progressRequest.length).trim().replace(/^请(?:按以下计划执行，并同步步骤进度。|根据以下修改调整当前任务，先更新实际执行计划，再继续。)\s*/,'');
      }
      if(requested&&item.type==='agentMessage'&&item.text?.includes('执行进度')){
        const streaming=item.status==='inProgress'&&turn.status==='inProgress';
        let cached=reports?.get(item);
        if(!cached||cached.text!==item.text||cached.streaming!==streaming){
          cached={text:item.text,streaming,steps:readReport(item.text,streaming)};
          reports?.set(item,cached);
        }
        const steps=cached.steps;
        if(steps)reported={body:requested,steps};
      }
      if(item.type==='plan')plan={turnId:turn.turnId,body:item.text||'',streaming:turn.status==='inProgress',
        awaitingApproval:turn===state.turns.at(-1)&&turn.status==='completed'};
      if(item.type==='contextCompaction'){
        lastCompaction=item;
        lastCompactionTurn=turn;
      }
      if(item.type!=='collabAgentToolCall'||item.senderThreadId!==state.id)continue;
      for(const id of item.receiverThreadIds||[]){
        if(id===state.id)continue;
        const current=item.agentsStates?.[id]||{};
        const agent=agents.get(id)||{id,name:state.agentNames?.get(id)||current.agentNickname||current.name||`子代理 ${agents.size+1}`,task:'',records:[]};
        if(item.prompt&&(!agent.task||item.tool==='spawnAgent'))agent.task=text(item.prompt);
        agent.status=current.status||agent.status||(item.status==='failed'?'errored':'pendingInit');
        if(current.message)agent.result=text(current.message);
        agent.records.push({tool:item.tool,status:current.status||item.status,message:text(current.message||item.prompt,1200)});
        if(agent.records.length>24)agent.records.shift();
        agents.set(id,agent);
      }
    }
    if(state.progress?.turnId===turn.turnId) {
      if(plan.turnId!==turn.turnId)plan=requested?{body:requested}:{};
      Object.assign(plan,state.progress);
    }else if(reported){
      plan={turnId:turn.turnId,...reported,explanation:'来自电脑端的执行进度回复'};
    }
  }
  for(const [id,update] of state.agentUpdates||[]){
    const agent=agents.get(id);
    if(!agent)continue;
    agent.status=update.status;
    if(update.message)agent.result=update.message;
  }
  // A completion notification alone has no clock. Never borrow an older item's time.
  if(lastCompaction){
    const {turnId}=lastCompactionTurn;
    const {status,startedAtMs,completedAtMs}=lastCompaction;
    const timed=Number.isSafeInteger(completedAtMs) && completedAtMs>=1e12 && completedAtMs<1e13 &&
      (!startedAtMs || (Number.isSafeInteger(startedAtMs) && completedAtMs>=startedAtMs));
    compaction??={turnId,status:status||(timed?'completed':lastCompactionTurn.status)};
    if(timed && (!status || status==='completed') && compaction.status==='completed' &&
        typeof turnId==='string' && turnId && turnId===compaction.turnId){
      compaction={...compaction,completedAtMs};
    }
  }
  plan.version=digest(plan);
  const data={goal:state.goal,goalReady:state.goal!==undefined,goalVersion:state.goal == null ? emptyGoalVersion : digest(state.goal),plan,compaction,contextPercent:state.contextPercent,
    agents:[...agents.values()].map(({records,...agent})=>agent)};
  return {tasks:{...data,version:digest(data)},agents};
}

export function goalChange(command) {
  const change={origin:'user'};
  if(command.objective!==undefined){
    if(typeof command.objective!=='string'||!command.objective.trim()||command.objective.length>64000)throw Error('目标内容为空或过长');
    change.objective=command.objective.trim();
  }
  if(command.status!==undefined){
    if(!['active','paused'].includes(command.status))throw Error('目标状态无效');
    change.status=command.status;
  }
  if(command.tokenBudget!==undefined){
    if(command.tokenBudget!==null&&(!Number.isSafeInteger(command.tokenBudget)||command.tokenBudget<1))throw Error('请输入正整数预算');
    change.tokenBudget=command.tokenBudget;
  }
  if(Object.keys(change).length===1)throw Error('目标没有变化');
  return change;
}
