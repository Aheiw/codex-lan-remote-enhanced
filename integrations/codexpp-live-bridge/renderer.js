// AppServerManager capability lookup follows Codex++'s 91-extension-runtime.js:
// https://github.com/BigPizzaV3/CodexPlusPlus (read-only discovery, local host).
codexPlus.extension((ctx) => {
  const receiptKey='codex-lan-reload';
  let receipt,canReload=false;
  try {
    receipt=sessionStorage.getItem(receiptKey);
    sessionStorage.removeItem(receiptKey);
    canReload=true;
  }catch{/* Desktop storage may be unavailable. */}
  let client, subscription, handle, disposed=false, timer, busy=false, atom;
  let outgoing=[], results=[], connecting, lastLogFetchAt=0, fetchingLogs=false, pendingLogs;
  let pendingEvents, retryWake, retryDelay = 0;
  let watched = new Set();
  const children = new Map();
  function trackChildren(threadId,items) {
    for(const item of items||[]){
      if(item.type!=='collabAgentToolCall'||item.senderThreadId!==threadId)continue;
      for(const id of item.receiverThreadIds||[]){
        if(id===threadId)continue;
        children.set(id,threadId);
        if(children.size>256)children.delete(children.keys().next().value);
      }
    }
  }
  async function taskState(owner,threadId){
    const metadata=await owner.getConversationHistoryMetadata(threadId);
    const requests=(metadata?.requests||[]).filter(r=>r.method==='item/tool/requestUserInput'&&r.params?.threadId===threadId)
      .map(({method,id,params})=>({method,id,params:{turnId:params.turnId,questions:params.questions}}));
    const history=await owner.getLoadedConversationHistory(threadId,{omitFileDiffs:true});
    const latest=history?.turns?.at(-1);
    const steps=latest?.plan?.plan??latest?.plan;
    return {requests,model:metadata?.latestModel,effort:metadata?.latestReasoningEffort,
      ...(Array.isArray(steps)?{steps,turnId:latest.turnId}:{})};
  }
  async function answer(owner,{threadId,requestId,answers}){
    const pending=await taskState(owner,threadId);
    if(!pending.requests.some(r=>r.id===requestId))throw Error('问题已处理或已过期');
    await owner.replyWithUserInputResponse(threadId,requestId,{answers});
    return {accepted:true};
  }
  let urgent = false;
  // Codex++ serializes the entire exchange through its extension transport.
  // Bound each queue separately, including after a long disconnection.
  const batchLimit = 384 * 1024;
  function takeBatch(queue) {
    let size = 0, count = 0;
    for (const row of queue) {
      const length = JSON.stringify(row).length;
      if (count && size + length > batchLimit) break;
      size += length;
      count++;
    }
    return queue.splice(0, count);
  }
  function queueResult(id, result) {
    const json = JSON.stringify(result);
    if (json.length <= batchLimit) {
      results.push({id,result});
      return;
    }
    const maxBytes = 8 * 1024 * 1024;
    if (json.length > maxBytes || new TextEncoder().encode(json).length > maxBytes)
      throw Error('排队消息列表过大，请在电脑确认');
    // JSON is escaped again by exchange. Leave space for escapes and the envelope.
    const size = 128 * 1024;
    const total = Math.ceil(json.length / size);
    for (let index = 0; index < total; index++) {
      results.push({id,index,total,queuePart:json.slice(index * size, (index + 1) * size)});
    }
  }
  function smallResult(method, value) {
    if (method === 'thread/turns/list') {
      let remaining = batchLimit - 4096;
      const data = value.data.map(turn => {
        const size = JSON.stringify(turn).length;
        if (size <= remaining) {
          remaining -= size;
          return turn;
        }
        // Keep the desktop's authoritative status. The read-only history client
        // supplies large item bodies locally without another desktop round trip.
        const reply=turn.items?.findLast(item=>item.type==='agentMessage');
        return {id:turn.id, status:turn.status, startedAt:turn.startedAt, localItems:true,
          ...(Number.isSafeInteger(turn.turnStartedAtMs) && turn.turnStartedAtMs>0 ? {turnStartedAtMs:turn.turnStartedAtMs} : {}),
          itemCount:turn.items?.length, replyId:reply?.id, replyLength:reply?.text?.length};
      });
      return {data};
    }
    if (method === 'thread/fork') return {thread:{id:value.thread.id,name:value.thread.name}};
    if (method === 'thread/resume' || method === 'thread/read') {
      const {thread, model, reasoningEffort, serviceTier, threadSettings, settings} = value;
      const {id, cwd, status} = thread;
      const policy=value.sandbox??value.sandboxPolicy??threadSettings?.sandboxPolicy??settings?.sandboxPolicy;
      const accessMode=typeof policy==='string'?policy:policy?.type;
      return {thread:{id,cwd,status,model:thread.model,reasoningEffort:thread.reasoningEffort},
        ...(['dangerFullAccess','workspaceWrite','readOnly'].includes(accessMode)?{accessMode}:{}),
        model,reasoningEffort,serviceTier,threadSettings,settings};
    }
    if (method === 'turn/start' || method === 'turn/steer' || method === 'thread/queue/add' || method === 'thread/queue/start') return {};
    if (JSON.stringify(value ?? null).length > batchLimit) throw Error('桌面返回的数据过大，请在电脑确认');
    return value;
  }
  const methods=new Set(['thread/read','thread/archive','thread/resume','thread/turns/list','thread/settings/update','turn/start','turn/steer','turn/interrupt','thread/queue/start','thread/queue/list','thread/queue/add','thread/queue/delete']);
  for (const name of ['thread/goal/get','thread/goal/set','thread/goal/clear','thread/fork','thread/compact/start']) methods.add(name);
  const notifications=['turn/started','turn/completed','item/started','item/completed','item/agentMessage/delta','item/reasoning/summaryTextDelta','item/reasoning/summaryPartAdded','item/commandExecution/outputDelta','thread/settings/updated','thread/status/changed','thread/queue/changed','thread/reverted','error',
    'thread/goal/updated','thread/goal/cleared','item/plan/delta','turn/plan/updated','thread/compacted','thread/tokenUsage/updated','serverRequest/resolved'];

  // Limit changes to the two Codex++ status labels, never model IDs or chat text.
  function presentRoute(node) {
    if (!node?.matches?.('.codex-plus-proxy-meta,.rt-model')) return;
    const text=node.textContent;
    const label=text.replace(/cpx-route-[a-z0-9-]+\/([^\s·]+)/ig,(_,model)=>model
      .replace(/^gpt-/i,'GPT-').replace(/-(astra|luna|terra|sol)$/i,(_,family)=>' '+family[0].toUpperCase()+family.slice(1)));
    if(label!==text)node.textContent=label;
  }
  function watchRouteLabels() {
    if(typeof MutationObserver==='undefined'||!document.body)return;
    const selector='.codex-plus-proxy-meta,.rt-model';
    document.querySelectorAll(selector).forEach(presentRoute);
    const observer=new MutationObserver(records=>{
      for(const record of records){
        presentRoute(record.target);
        for(const node of record.addedNodes){
          if(node.nodeType!==1)continue;
          presentRoute(node);
          if(node.childElementCount)node.querySelectorAll(selector).forEach(presentRoute);
        }
      }
    });
    observer.observe(document.body,{childList:true,subtree:true});
    return observer;
  }
  function replaceRequest(original, text) {
    // Keep the desktop's attachment references and replace only the visible request.
    if (!/^\s*# Files (?:mentioned|pasted) by the user:[ \t]*\r?\n/.test(original)) return text;
    const header = /^## My request:[ \t]*(?:\r?\n|$)/m.exec(original);
    if (!header) throw Error('原消息缺少可编辑的正文，请重新选择');
    return original.slice(0, header.index + header[0].length) + text;
  }
  async function editHistory(owner, {threadId, turnId, messageId, latestTurnId, text}) {
    if (typeof text !== 'string' || !text.trim() || !turnId || !messageId || !latestTurnId) throw Error('历史消息参数无效');
    const [page, subscribed] = await Promise.all([
      owner.sendRequest('thread/turns/list',{threadId,limit:50,sortDirection:'desc',itemsView:'full'}),
      owner.hasLocalHistorySubscription?.(threadId),
    ]);
    const index = page.data.findIndex(row => row.id === turnId);
    if (index < 0 || page.data[0]?.id !== latestTurnId) throw Error('历史已变化，请重新选择消息');
    if (page.data.slice(0,index+1).some(row => (row.status?.type || row.status) === 'inProgress')) throw Error('模型正在工作，请等待本轮完成');
    const users = page.data[index].items.filter(item => item.type === 'userMessage');
    const selected = users.findIndex(item => item.id === messageId);
    if (selected < 0) throw Error('找不到原始消息，请刷新对话');
    const target = users[selected].content;
    const original = target.filter(part => part.type === 'text').map(part => part.text).join('\n');
    if (!original.trim() || original.trimStart().startsWith('<send_user_message_question_reply>')) throw Error('此条消息无法编辑');
    const updated = replaceRequest(original, text);
    if (updated === original) throw Error('消息内容没有变化');
    // A follow-up may share a turn with earlier user input. Reconstruct that
    // prefix using only desktop-owned input, including native image parts.
    const input = users.slice(0,selected).flatMap(item => item.content);
    const firstText = target.findIndex(part => part.type === 'text');
    target.forEach((part, i) => {
      if (i === firstText) input.push({type:'text',text:updated,text_elements:[]});
      else if (part.type !== 'text') input.push(part);
    });
    const loaded = subscribed ? await owner.getLoadedConversationHistory?.(threadId) : null;
    const cached = loaded?.turns?.find(row => row.turnId === turnId)?.params?.input;
    const useDesktopEditor = selected === 0 && updated === text && target.length === 1 &&
      cached?.length === 1 && cached[0].type === 'text' && cached[0].text === original &&
      typeof owner.editLastUserTurn === 'function';
    // Recheck the tip immediately before the only destructive step. The phone
    // never supplies a history length, a replacement path or arbitrary RPC.
    const [live, tip, queue] = await Promise.all([
      owner.sendRequest('thread/read',{threadId,includeTurns:false}),
      owner.sendRequest('thread/turns/list',{threadId,limit:1,sortDirection:'desc',itemsView:'notLoaded'}),
      owner.sendRequest('thread/queue/list',{threadId,limit:1}),
    ]);
    if (!Array.isArray(queue.data) || queue.data.length) throw Error('请先处理排队消息，再编辑历史消息');
    if (live.thread?.status?.type !== 'idle' || tip.data?.[0]?.id !== latestTurnId ||
        (tip.data[0].status?.type || tip.data[0].status) === 'inProgress' || !watched.has(threadId) || disposed) throw Error('会话正在工作或已有新消息，请刷新后重试');
    const clientUserMessageId = crypto.randomUUID();
    try {
      if (useDesktopEditor) {
        const outcome = await owner.editLastUserTurn(threadId, {turnId, message:text, clientUserMessageId, allowEarlierMessages:true});
        if (outcome === 'superseded') throw Error('编辑已被新请求取代，请刷新对话');
      } else {
        // The UI may only hold a placeholder for a paginated or image-heavy turn.
        await owner.sendRequest('thread/revert', {threadId,beforeTurnId:turnId});
        try {
          await owner.sendRequest('turn/start',{threadId,clientUserMessageId,turnTrigger:'edit_user_message',input});
        } catch (error) {
          throw Error('已退回到所选轮次之前，重新发送未确认。请保留编辑内容并检查会话。'+error.message);
        }
      }
      return {accepted:true};
    } finally {
      outgoing.push({method:'lan/refresh',params:{threadId,historyReplaced:true}});
    }
  }
  function scope() {
    for(const node of document.querySelectorAll('[data-app-action-sidebar-thread-id], [data-codex-composer-root], main, aside')){
      const key=Object.getOwnPropertyNames(node).find(name=>name.startsWith('__reactFiber$'));
      for(let fiber=key?node[key]:null,depth=0;fiber&&depth<128;fiber=fiber.return,depth++){
        const contextValue=fiber.memoizedProps?.value;
        if(contextValue?.node&&typeof contextValue.get==='function')return contextValue;
        for(let hook=fiber.memoizedState,index=0;hook&&index<64;hook=hook.next,index++){
          const value=hook.memoizedState?.current;if(value?.node&&typeof value.get==='function')return value;
        }
      }
    }
    throw Error('Codex 界面尚未就绪');
  }
  async function findClient(){
    const current=scope();
    const from=value=>{try{const manager=current.get(value);return typeof manager?.forHost==='function'?manager.forHost('local'):null;}catch{return null;}};
    if(atom){const found=from(atom);if(found)return found;}
    const urls=[...new Set([...Array.from(document.scripts,script=>script.src),...performance.getEntriesByType('resource').map(entry=>entry.name)])]
      .filter(url=>/\/assets\/[^/]+\.js(?:\?|$)/.test(url)&&new URL(url,location.href).origin===location.origin)
      .sort((a,b)=>Number(!/app-shared-|app-initial-|app-main-|index.client-|chatg/.test(a))-Number(!/app-shared-|app-initial-|app-main-|index.client-|chatg/.test(b)));
    for(const url of urls.slice(0,24)){
      let module;try{module=await import(url);}catch{continue;}
      const runtime=module.__webpack_require__;
      if(runtime?.m&&runtime?.c){
        for(const[key,factory]of Object.entries(runtime.m)){
          if(!runtime.c[key]||typeof factory!=='function'||!Function.prototype.toString.call(factory).includes('AppServerManager RPC is unavailable for hostId:'))continue;
          for(const value of Object.values(runtime.c[key].exports||{})){const found=from(value);if(found){atom=value;return found;}}
        }
      }
      for(const value of Object.values(module)){if(!value||!['object','function'].includes(typeof value))continue;const found=from(value);if(found){atom=value;return found;}}
    }
    throw Error('未找到当前 Codex 会话接口');
  }
  async function connect(){
    if(client)return;if(connecting)return connecting;
    connecting=(async()=>{
      const found=await findClient();
      const pending=found.subscribe({type:'notification',key:{hostId:'local'},methods:notifications,listener:({method,params})=>{
        if(disposed||!params?.threadId)return;
        const parent=children.get(params.threadId);
        if(watched.has(parent)&&['thread/status/changed','turn/started','turn/completed'].includes(method)){
          outgoing.push({method:'lan/agent',params:{threadId:parent,id:params.threadId,
            status:params.turn?.status?.type||params.turn?.status||params.status?.type,
            message:params.turn?.items?.filter(row=>row.type==='agentMessage').at(-1)?.text?.slice(-8000)}});
        }
        if(!watched.has(params.threadId))return;
        if(params.item)trackChildren(params.threadId,[params.item]);
        const event={method,params};
        if(JSON.stringify(event).length > batchLimit){
          outgoing.push({method:'lan/refresh',params:{threadId:params.threadId}});
        }else outgoing.push(event);
        if(outgoing.length>2048)outgoing=[...watched].map(threadId=>({method:'lan/refresh',params:{threadId}}));
        if (method === 'item/started' || method === 'item/completed') wakeExchange();
      }});
      const active=await pending;
      if(disposed){active?.[Symbol.dispose]?.();pending?.[Symbol.dispose]?.();return;}
      subscription=pending;handle=active;client=found;
      active.onRpcBroken(()=>{if(handle===active){client=null;handle=null;active[Symbol.dispose]?.();subscription?.[Symbol.dispose]?.();subscription=null;}});
    })().finally(()=>{connecting=null;});
    return connecting;
  }
  async function refreshLogs(){
    if(fetchingLogs || Date.now()-lastLogFetchAt<1500)return;
    fetchingLogs=true;
    lastLogFetchAt=Date.now();
    try {
      const logResp = await ctx.call('/request-log/recent', { limit: 60 });
      if (logResp?.status === 'ok' && Array.isArray(logResp.entries)) {
        const logs = logResp.entries.slice(0, 60).map(entry => ({
          threadId: String(entry?.threadId || ''),
          success: entry?.success === true,
          durationMs: Number(entry?.durationMs) || 0,
          firstTokenMs: entry?.firstTokenMs == null ? null : Number(entry.firstTokenMs),
          outputTokens: Number(entry?.usage?.outputTokens) || 0,
          timestamp: entry?.timestamp || entry?.createdAt || '',
          finalResponseId: String(entry?.finalResponseId || ''),
          relayId: String(entry?.relayId || ''),
          relayName: String(entry?.relayName || ''),
          model: String(entry?.model || ''),
          upstreamModel: String(entry?.upstreamModel || ''),
          startedAtMs: Number(entry?.startedAtMs) || 0,
          timestampMs: Number(entry?.timestampMs) || 0,
          route: entry?.route?.steps ? { steps: entry.route.steps } : undefined,
        }));
        if(JSON.stringify(logs).length<=batchLimit)pendingLogs=logs;
      }
    } catch { /* Usage is optional. */ }
    finally { fetchingLogs=false; }
  }
  function wakeExchange() {
    if (disposed || retryWake) return;
    if (busy) { urgent = true; return; }
    clearTimeout(timer);
    timer = setTimeout(exchange, 0);
  }
  function visibilityChanged() {
    if (disposed) return;
    retryWake = undefined;
    retryDelay = 0;
    clearTimeout(timer);
    if (!busy) void exchange();
  }
  async function waitForRetry(delayMs) {
    // Only the current wait can start an exchange, even after hide/show/hide.
    function resume() {
      if (retryWake !== resume) return;
      retryWake = undefined;
      void exchange();
    }
    retryWake = resume;
    try {
      const reply = await ctx.backend.call('waitForRetry', {delayMs});
      if (reply?.waited === true) return resume();
    } catch { /* Older helpers or an unavailable extension transport. */ }
    if (retryWake !== resume) return;
    const signal = globalThis.AbortSignal?.timeout?.(delayMs);
    if (signal) signal.addEventListener('abort', resume, {once:true});
    else timer = setTimeout(resume, delayMs);
  }
  async function exchange(){
    if(disposed||busy)return;
    busy=true;
    const background = globalThis.document?.hidden === true;
    let work;
    try{
      try{await connect();}catch(error){
        if (!disposed) work=await ctx.backend.call('exchange',{ready:false,background,reason:String(error?.message||error)});
        return;
      }
      if(disposed)return;
      void refreshLogs();
      // Keep new notifications out of a batch whose reply may have been lost.
      if (!pendingEvents && outgoing.length) {
        pendingEvents = {id:globalThis.crypto?.randomUUID?.(),events:takeBatch(outgoing)};
      }
      const resultBatch=takeBatch(results);
      const requestLogs=pendingLogs;
      try{
        work=await ctx.backend.call('exchange',{ready:!!client,background,historyEdit:true,tasks:true,canReload,receipt,
          eventBatchId:pendingEvents?.id,events:pendingEvents?.events ?? [],results:resultBatch,requestLogs});
      }finally{
        if (work) pendingEvents = undefined;
        else results.unshift(...resultBatch);
      }
      if(disposed||!work)return;
      if(canReload && /^[a-f0-9]{32}$/.test(work.reload)){
        sessionStorage.setItem(receiptKey,work.reload);
        location.reload();
        return;
      }
      if(pendingLogs===requestLogs)pendingLogs=undefined;
      watched=new Set(work.watched||[]);
      for(const [child,parent] of children)if(!watched.has(parent))children.delete(child);
      for(const command of work.commands||[]){
        void(async()=>{try{
          if (command.method === 'lan/history-edit') {
            const result = await editHistory(client, command.params);
            results.push({id:command.id,result});
            return;
          }
          if(command.method==='lan/task-state'||command.method==='lan/answer'){
            const result=command.method==='lan/task-state'?await taskState(client,command.params.threadId):await answer(client,command.params);
            results.push({id:command.id,result:smallResult(command.method,result)});
            return;
          }
          if(!methods.has(command.method))throw Error('不支持的桌面操作');
          const {expectedPlanTurn,...params}=command.params||{};
          if(command.method==='turn/start'&&expectedPlanTurn){
            const latest=await client.sendRequest('thread/turns/list',{threadId:params.threadId,limit:1,sortDirection:'desc',itemsView:'notLoaded'});
            const turn=latest.data?.[0];
            if(turn?.id!==expectedPlanTurn||(turn.status?.type??turn.status)!=='completed')throw Error('电脑已开始下一轮，请刷新计划');
          }
          const result=await client.sendRequest(command.method,params);
          if(command.method==='thread/queue/list' && work.queueParts === true) {
            queueResult(command.id,result);
            return;
          }
          if(command.method==='thread/turns/list')for(const turn of result.data||[])trackChildren(command.params.threadId,turn.items);
          results.push({id:command.id,result:smallResult(command.method,result)});
        }catch(error){results.push({id:command.id,error:String(error?.message||error).slice(0,500)});}})();
      }
    }catch{/* The desktop adapter reports unavailability; do not log chat content. */}
    finally {
      busy=false;
      const wait=urgent ? 0 : 150;
      urgent=false;
      if (!disposed) {
        const hidden = globalThis.document?.hidden === true;
        if (background && hidden && !work) {
          // Retry once immediately, then back off independently of page timers.
          const delayMs = retryDelay;
          retryDelay = delayMs ? Math.min(delayMs * 2, 1200) : 150;
          if (delayMs) void waitForRetry(delayMs);
          else void exchange();
        } else {
          retryDelay = 0;
          if ((!background && hidden) || work?.paced === true) void exchange();
          else timer=setTimeout(exchange,wait);
        }
      }
    }
  }
  ctx.effect(()=>{
    const labels=watchRouteLabels();
    globalThis.document?.addEventListener('visibilitychange',visibilityChanged);
    void exchange();
    return ()=>{
      disposed=true;
      retryWake = undefined;
      globalThis.document?.removeEventListener('visibilitychange',visibilityChanged);
      labels?.disconnect();
      clearTimeout(timer);
      handle?.[Symbol.dispose]?.();
      subscription?.[Symbol.dispose]?.();
    };
  });
});
