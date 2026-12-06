// AppServerManager capability lookup follows Codex++'s 91-extension-runtime.js:
// https://github.com/BigPizzaV3/CodexPlusPlus (read-only discovery, local host).
codexPlus.extension((ctx) => {
  let client, subscription, handle, disposed=false, timer, busy=false, atom;
  let outgoing=[], results=[], connecting, lastLogFetchAt=0, cachedLogs=[];
  const methods=new Set(['thread/read','thread/resume','thread/turns/list','thread/settings/update','turn/start','turn/steer','turn/interrupt','thread/queue/start','thread/queue/list','thread/queue/add','thread/queue/delete']);
  const notifications=['turn/started','turn/completed','item/started','item/completed','item/agentMessage/delta','item/reasoning/summaryTextDelta','item/reasoning/summaryPartAdded','item/commandExecution/outputDelta','thread/settings/updated','thread/status/changed','thread/queue/changed','error'];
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
        if(disposed)return;outgoing.push({method,params});if(outgoing.length>2048)outgoing=outgoing.slice(-2048);
      }});
      const active=await pending;
      if(disposed){active?.[Symbol.dispose]?.();pending?.[Symbol.dispose]?.();return;}
      subscription=pending;handle=active;client=found;
      active.onRpcBroken(()=>{if(handle===active){client=null;handle=null;active[Symbol.dispose]?.();subscription?.[Symbol.dispose]?.();subscription=null;}});
    })().finally(()=>{connecting=null;});
    return connecting;
  }
  async function exchange(){
    if(disposed||busy)return;busy=true;
    try{
      try{await connect();}catch(error){await ctx.backend.call('exchange',{ready:false,reason:String(error?.message||error)});throw error;}
      const eventBatch=outgoing.splice(0),resultBatch=results.splice(0);
      let requestLogsPayload;
      if (Date.now() - lastLogFetchAt > 1500) {
        lastLogFetchAt = Date.now();
        try {
          const logResp = await ctx.call('/request-log/recent', { limit: 60 });
          if (logResp?.status === 'ok' && Array.isArray(logResp.entries)) {
            cachedLogs = logResp.entries.slice(0, 60).map(entry => ({
              threadId: String(entry?.threadId || ''),
              success: entry?.success === true,
              durationMs: Number(entry?.durationMs) || 0,
              firstTokenMs: entry?.firstTokenMs == null ? null : Number(entry.firstTokenMs),
              outputTokens: Number(entry?.usage?.outputTokens) || 0,
              timestamp: entry?.timestamp || entry?.createdAt || '',
            }));
            requestLogsPayload = cachedLogs;
          }
        } catch { /* Optional telemetry route; keep chat bridge functional without it. */ }
      }
      let work;
      try{work=await ctx.backend.call('exchange',{ready:!!client,events:eventBatch,results:resultBatch,...(requestLogsPayload ? { requestLogs: requestLogsPayload } : {})});}
      catch(error){results.unshift(...resultBatch);outgoing.unshift(...eventBatch);throw error;}
      for(const command of work.commands||[]){
        void(async()=>{try{
          if(!methods.has(command.method))throw Error('不支持的桌面操作');
          const result=await client.sendRequest(command.method,command.params);
          results.push({id:command.id,result});
        }catch(error){results.push({id:command.id,error:String(error?.message||error)});}})();
      }
    }catch{/* The desktop adapter reports unavailability; do not log chat content. */}
    finally{busy=false;if(!disposed)timer=setTimeout(exchange,150);}
  }
  ctx.effect(()=>{void exchange();return()=>{disposed=true;clearTimeout(timer);handle?.[Symbol.dispose]?.();subscription?.[Symbol.dispose]?.();};});
});
