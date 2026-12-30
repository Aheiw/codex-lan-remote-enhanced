import https from 'node:https';
import { randomBytes, createHash, timingSafeEqual } from 'node:crypto';
import { gzipSync } from 'node:zlib';
import { compactLiveReply, mobileStateWindow, prioritizeThreads } from './state-sync.mjs';
import { chatFiles, fileReference, findChatFile, openChatFile, htmlAsset } from './chat-files.mjs';
import { ComputerFiles } from './computer-files.mjs';
import { pipeline } from 'node:stream/promises';
import { lanPeer } from './lan-access.mjs';
import { streamState } from './state-stream.mjs';
import { approveWorkspaceRoot, WorkspaceCreator } from './workspace-creator.mjs';

const hash = value => createHash('sha256').update(value).digest('hex');
const MAX_PAIRED_DEVICES = 16;
const MAX_DIRECT_DEVICES = 128;
const MAX_HISTORY_FILES_PER_DEVICE = 1024;
const hasOwn = Object.prototype.hasOwnProperty;
function fail(status, message) { return Object.assign(new Error(message), { status }); }
function operationFailure(error) {
  const failure=fail(error.status || 409,error.message);
  if(error.reason==='OUTCOME_UNCONFIRMED')failure.reason=error.reason;
  return failure;
}
export function sameShallowFields(left, right, ignored) {
  const leftValue = left || {};
  const rightValue = right || {};
  const leftKeys = Object.keys(leftValue);
  const rightKeys = Object.keys(rightValue);
  if (ignored === undefined && leftKeys.length !== rightKeys.length) return false;
  for (const key of leftKeys) {
    if (key === ignored) continue;
    if (!hasOwn.call(rightValue, key) || leftValue[key] !== rightValue[key]) return false;
  }
  if (ignored !== undefined) {
    for (const key of rightKeys) {
      if (key !== ignored && !hasOwn.call(leftValue, key)) return false;
    }
  }
  return true;
}
export function sameConnectionAddresses(left, right) { return sameShallowFields(left, right); }
export function sameNetworkPath(left, right) {
  if (left === right) return true;
  if (!left || !right || typeof left !== 'object' || typeof right !== 'object') return false;
  const leftKeys = Object.keys(left), rightKeys = Object.keys(right);
  let leftCount = 0, rightCount = 0;
  for (const key of leftKeys) if (key !== 'updatedAt') leftCount++;
  for (const key of rightKeys) if (key !== 'updatedAt') rightCount++;
  if (leftCount !== rightCount) return false;
  for (const key of leftKeys) {
    if (key === 'updatedAt') continue;
    if (!hasOwn.call(right, key)) return false;
    if (key !== 'paths') {
      if (left[key] !== right[key]) return false;
      continue;
    }
    const leftPaths = Array.isArray(left[key]) ? left[key] : [];
    const rightPaths = Array.isArray(right[key]) ? right[key] : [];
    if (leftPaths === rightPaths && Object.isFrozen(leftPaths)) continue;
    if (leftPaths.length !== rightPaths.length) return false;
    for (let j = 0; j < leftPaths.length; j++) {
      if (leftPaths[j] === rightPaths[j] && Object.isFrozen(leftPaths[j])) continue;
      if (!sameShallowFields(leftPaths[j] || {}, rightPaths[j] || {}, 'updatedAt')) return false;
    }
  }
  return true;
}
async function body(request,maxBytes=65536) {
  if (!request.headers['content-type']?.startsWith('application/json')) throw fail(415, '需要 JSON 请求');
  let size = 0; const chunks = [];
  for await (const chunk of request) {
    size += chunk.length;
    if (size > maxBytes) throw fail(413, '请求过大');
    chunks.push(chunk);
  }
  try { const value = JSON.parse(Buffer.concat(chunks)); if (!value || Array.isArray(value) || typeof value !== 'object') throw 0; return value; }
  catch { throw fail(400, '无效 JSON'); }
}
function reply(response, status, value) {
  if (response.destroyed || response.writableEnded) return;
  let bytes = Buffer.from(JSON.stringify(value));
  const acceptsGzip = String(response.req?.headers['accept-encoding'] || '').split(',').some(part => {
    const [encoding, ...params] = part.trim().split(';');
    return encoding === 'gzip' && !params.some(p => /^\s*q\s*=\s*0(?:\.0*)?\s*$/.test(p));
  });
  const compressed = acceptsGzip && bytes.length >= 2048;
  if (compressed) bytes = gzipSync(bytes, { level: 1 });
  response.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store', 'x-content-type-options': 'nosniff',
    vary: 'Accept-Encoding', 'content-length': bytes.length, ...(compressed ? { 'content-encoding': 'gzip' } : {}) });
  response.end(bytes);
}

// No generic RPC proxy. Only explicitly configured chats and supported operations.
export function createGateway({ tls, bridge, workspaceClient, uploadStore, computerFiles = new ComputerFiles(), desktopVersion = '', deviceName = 'Codex 电脑', deviceId, connectionAddresses = {}, networkPathProvider = () => ({}), fastNetworkPathProvider = () => networkPathProvider(), lanNoPair = false, lanHost = '', directHosts = [], devices = [], saveDevices = async () => {}, pairingCode = randomBytes(16).toString('hex'), pairingTtlMs = 600000, maxIdempotencyEntries = 2000, idempotencyTtlMs = 86400000, maxCommandBytes = 16 * 1024 * 1024, now = Date.now }) {
  const allowsDirect = request => lanNoPair && [lanHost,...directHosts].some(host => lanPeer(request.socket.remoteAddress,request.socket.localAddress,host));
  const sessions = new Map(devices.map(device => [device.tokenHash, device]));
  const workspaceGrants = new Map();
  const workspaceReceipts = new Map();
  const workspaceSession = randomBytes(16).toString('hex');
  const eligible = device => device?.direct === false && typeof workspaceClient?.runSession === 'function';
  const deviceById = id => [...sessions.values()].find(device => device.tokenHash.slice(0, 24) === id);
  function forgetWorkspace(device) {
    const grant = workspaceGrants.get(device);
    if (!grant) return;
    for (const key of grant.keys) workspaceReceipts.delete(key);
    workspaceGrants.delete(device);
  }
  const historyFiles = new WeakMap();
  function rememberHistoryPage(device, thread, options) {
    let files = historyFiles.get(device);
    if (!files) {
      files = new Map();
      historyFiles.set(device, files);
    }
    // Store only the page location. Edits can remove a link while the chat stays open.
    const page = {options, cwd:bridge.fileRoot?.(thread.id), scope:bridge.historyFileScope?.(thread.id)};
    for (const {turnId, file} of chatFiles(thread)) {
      const key = `${thread.id}:${file.id}`;
      files.delete(key);
      files.set(key, {turnId, page});
      if (files.size > MAX_HISTORY_FILES_PER_DEVICE) files.delete(files.keys().next().value);
    }
  }
  const currentThread = id => bridge.thread ? bridge.thread(id) : bridge.snapshot().find(thread => thread.id === id);
  const hasThread = id => bridge.hasThread ? bridge.hasThread(id) : bridge.snapshot().some(thread => thread.id === id);
  const syncWindows = new Map();
  const streams = new Map();
  const listenerOptions = { ...tls, minVersion: 'TLSv1.2', maxHeaderSize: 8192,
    handshakeTimeout: 12000, headersTimeout: 10000, connectionsCheckingInterval: 5000,
    requestTimeout: 0, keepAliveTimeout: 3000, keepAlive: true, keepAliveInitialDelay: 15000 };
  function manageStreams(listener) {
    listener.maxConnections = 128;
    listener.setTimeout(90000);
    listener.on('tlsClientError', (_error, socket) => socket.destroy());
    // A peer can complete TLS and then disappear before sending any HTTP bytes.
    listener.on('secureConnection', socket => socket.setTimeout(15000));
    const close = listener.close;
    listener.close = function (...args) {
      if (listener === server) for (const device of workspaceGrants.keys()) forgetWorkspace(device);
      for (const stream of streams.values()) if (stream.listener === listener || listener === server) stream.stop();
      return close.apply(this, args);
    };
    return listener;
  }
  // A user may leave a chat and select it again while creation is pending.
  const selections = new Map();
  const selectThread = (sessionHash, id) => selections.set(sessionHash, {id});
  const selectedThread = sessionHash => selections.get(sessionHash)?.id;
  let reloadBusy=false, nextReload=0;
  const sidebarReads = new Set();
  let pairingUntil = now() + pairingTtlMs;
  const attempts = new Map(); const idempotency = new Map(); const locks = new Map();
  const pruneIdempotency = current => {
    for (const [entryKey, entry] of idempotency) {
      if (entry.settled && current - entry.settledAt >= idempotencyTtlMs) idempotency.delete(entryKey);
    }
    if (idempotency.size < maxIdempotencyEntries) return;
    for (const [entryKey, entry] of idempotency) {
      if (entry.settled) {
        idempotency.delete(entryKey);
        if (idempotency.size < maxIdempotencyEntries) return;
      }
    }
  };
  const lookupOperation = (key, current) => {
    const operation = idempotency.get(key);
    if (operation && operation.settled && current - operation.settledAt >= idempotencyTtlMs) {
      idempotency.delete(key);
      return undefined;
    }
    return operation;
  };
  const runIdempotent = (key, payloadHash, execute, {commandThread,workspace,creationTarget} = {}) => {
    const current = now();
    const operation = workspaceReceipts.get(key) ?? lookupOperation(key, current);
    if (operation) {
      if (operation.payloadHash !== payloadHash || operation.workspace !== workspace) throw fail(409, '操作编号已被其他请求使用');
      if (!workspace) {
        idempotency.delete(key);
        idempotency.set(key, operation);
      }
      return operation.promise;
    }
    if (workspace) {
      // Retain uncertain outcomes for the grant lifetime without evicting chat receipts.
      if (workspace.keys.size >= 64) throw fail(429, '本次工作区授权已达操作上限，请在电脑重新授权');
      workspace.keys.add(key);
    } else {
      pruneIdempotency(current);
      if (idempotency.size >= maxIdempotencyEntries) throw fail(429, '并发操作过多，请稍后重试');
    }
    const entry = { payloadHash, commandThread, workspace, creationTarget, settled: false, settledAt: 0, promise: null };
    let pending;
    try { pending = Promise.resolve(execute()); }
    catch (error) { pending = Promise.reject(error); }
    entry.promise = pending.finally(() => {
      entry.settled = true;
      entry.settledAt = now();
    });
    (workspace ? workspaceReceipts : idempotency).set(key, entry);
    return entry.promise;
  };
  // Only clients that understand pending receipts opt in. The original operation
  // continues under its lock and idempotency key even if the HTTP peer leaves.
  async function replyToWrite(response, sessionHash, id, operation, defer, canRead) {
    const canReply = result => {
      if (response.writableEnded || response.destroyed) return false;
      const paired = sessions.has(sessionHash);
      if (paired && (!canRead || canRead(result))) return true;
      // Losing access after dispatch says nothing about whether the write took effect.
      reply(response, paired ? 403 : 401, canRead
        ? {error:'操作授权已变化，请在电脑核对结果', reason:'OUTCOME_UNCONFIRMED'}
        : {error:'设备授权已撤销'});
      return false;
    };
    let timer;
    if (defer) {
      timer=setTimeout(()=>{
        if (canReply()) reply(response,202,{state:'pending',id});
      },1200);
    }
    let result;
    try {
      result=await operation;
    } catch (error) {
      if (canReply()) throw error;
      return;
    } finally { clearTimeout(timer); }
    if (canReply(result)) reply(response,200,result);
  }
  function waitForReceipt(entry) {
    if (!entry.receiptWait) {
      // Concurrent readers share one bounded wait. A rejected operation is
      // reported only after the session and chat have been checked again.
      let timer;
      const timeout=new Promise(resolve=>{timer=setTimeout(resolve,3000);});
      entry.receiptWait=Promise.race([entry.promise.catch(()=>{}),timeout]).finally(()=>{
        clearTimeout(timer);
        delete entry.receiptWait;
      });
    }
    return entry.receiptWait;
  }
  let persistence = Promise.resolve();
  const mutateSessions = change => {
    const operation = persistence.catch(() => {}).then(async () => {
      const previous = new Map(sessions);
      try { change(); await saveDevices([...sessions.values()]); }
      catch (error) { sessions.clear(); for (const [key, value] of previous) sessions.set(key, value); throw error; }
    });
    persistence = operation;
    return operation;
  };
  let version = 0, fileReads = 0, historyReads = 0;
  const waiters = new Set();
  let fastMetadata, fastMetadataRevision = 0;
  function getFastMetadata() {
    const previousAddresses = fastMetadata?.connectionAddresses;
    const sameAddresses = fastMetadata && sameConnectionAddresses(previousAddresses, connectionAddresses);
    const addresses = sameAddresses ? previousAddresses : { ...connectionAddresses };
    const networkPath = fastNetworkPathProvider(sameAddresses ? fastMetadata.networkPath : null) || {};
    if (!sameAddresses || !sameNetworkPath(fastMetadata.networkPath, networkPath)) {
      fastMetadata = { desktopVersion, deviceId, connectionAddresses: addresses, networkPath };
      fastMetadataRevision++;
    }
    return { value: fastMetadata, revision: fastMetadataRevision };
  }
  let publishTimer, replyTimer, replyImmediate, lastReplyAt = -Infinity, dirty = false, pendingUrgent = false;
  const replying = new Set();
  function cancelReply() {
    if (replyTimer) clearTimeout(replyTimer);
    if (replyImmediate) clearImmediate(replyImmediate);
    replyTimer = replyImmediate = null;
  }
  function queueReply() {
    replyTimer = null;
    // Let already-ready deltas join this frame instead of waiting another 95 ms.
    // Keep this one turn referenced so an idle poll need not wait for other I/O.
    replyImmediate = setImmediate(publish, true);
  }
  // Fast readers can advance before the next regular batch. Other streams and long
  // polls catch up from their own baseline, without repeating the same version.
  function publish(fast = false) {
    cancelReply();
    if (dirty) version++;
    dirty = false;
    if (!fast) {
      publishTimer = null;
      pendingUrgent = false;
      for (const wake of [...waiters]) wake();
    }
    if (replying.size) lastReplyAt = performance.now();
    for (const stream of streams.values()) {
      if (stream.version === version) continue;
      if (fast && (!stream.fastReplies || stream.backlogged || !replying.has(stream.threadId))) continue;
      stream.send();
    }
    replying.clear();
  }
  const changed = (urgent = false, replyThread) => {
    dirty = true;
    if (pendingUrgent) return;
    if (urgent === true) {
      pendingUrgent = true;
      clearTimeout(publishTimer);
      cancelReply();
      publishTimer = setTimeout(publish, 0).unref();
      return;
    }
    publishTimer ??= setTimeout(publish, 250).unref();
    if (!replyThread) return;
    for (const stream of streams.values()) {
      if (!stream.fastReplies || stream.threadId !== replyThread || stream.backlogged) continue;
      replying.add(replyThread);
      if (!replyTimer && !replyImmediate) {
        const remaining = lastReplyAt + 95 - performance.now();
        if (remaining <= 0) queueReply();
        else replyTimer = setTimeout(queueReply, remaining).unref();
      }
      break;
    }
  };
  bridge.on('changed', changed);
  const server = https.createServer(listenerOptions, handleRequest);
  async function handleRequest(request, response, confirmDirect) {
    let uploadScope;
    try {
      request.socket.setTimeout(90000);
      // Native client only. Prevent browser-origin requests and CSRF pairing.
      if (request.headers.origin || request.headers['sec-fetch-site']) throw fail(403, '仅允许已配对客户端');
      const url = new URL(request.url, 'https://localhost');
      if (request.method === 'GET' && url.pathname === '/v1/info') {
        reply(response, 200, { protocol: 1, desktopVersion, deviceName, deviceId, pairingOpen: now() < pairingUntil,
          lanNoPair: allowsDirect(request), capabilities:{uploads:!!uploadStore,resumableUploads:!!uploadStore?.chunk,computerFiles:!!uploadStore,maxUploadBytes:null,maxAttachments:null,unlimitedUploads:true} }); return;
      }
      if (request.method === 'POST' && ['/v1/pair','/v1/lan-connect'].includes(url.pathname)) {
        const direct = url.pathname === '/v1/lan-connect';
        if (direct && !allowsDirect(request)) throw fail(403, '电脑未开放此网络的免扫码连接');
        if (!direct && now() >= pairingUntil) throw fail(403, '配对码已过期，请重启连接服务生成新码');
        const ip = request.socket.remoteAddress;
        let rate = attempts.get(ip);
        if (!rate || now() - rate.start > 60000) {
          rate = { start: now(), count: 0 };
          if (attempts.size >= 256) attempts.delete(attempts.keys().next().value);
          attempts.set(ip, rate);
        }
        if (++rate.count > 5) throw fail(429, '配对尝试过多，请一分钟后重试');
        const input = await body(request);
        // DHCP can reuse an address on another network between two adapter checks.
        if (direct && confirmDirect && (!await confirmDirect() || !allowsDirect(request))) throw fail(403, '有线网络已变化，请重新连接');
        if (!direct && (typeof input.code !== 'string' || !timingSafeEqual(Buffer.from(hash(input.code)), Buffer.from(hash(pairingCode))))) throw fail(403, '配对码不正确');
        const token = randomBytes(32).toString('hex');
        const device = { tokenHash: hash(token), name: String(input.name || 'Android').slice(0, 60), createdAt: now(), direct };
        // Persist hashes only. Never log tokens or put them in URLs.
        try { await mutateSessions(() => {
          // Older records have no admission type. Preserve them in the original pool.
          const count = [...sessions.values()].filter(row => (row.direct === true) === direct).length;
          if (direct && count >= MAX_DIRECT_DEVICES) throw fail(409, '免授权设备数量已达上限，请在电脑清理不用的设备');
          if (!direct && count >= MAX_PAIRED_DEVICES) throw fail(409, '扫码配对设备数量已达上限，请在电脑清理授权');
          sessions.set(device.tokenHash, device);
        }); } catch (error) { throw error.status ? error : fail(500, '保存配对失败'); }
        reply(response, 200, { token, deviceId, deviceName, protocol: 1 }); return;
      }
      const token = request.headers.authorization?.match(/^Bearer ([a-f0-9]{64})$/)?.[1];
      const sessionHash = token && hash(token);
      if (!sessionHash || !sessions.has(sessionHash)) throw fail(401, '请先配对');
      sessions.get(sessionHash).lastSeen = now();
      if (request.method === 'GET' && url.pathname === '/v1/session') {
        reply(response, 200, { authenticated: true }); return;
      }
      if (request.method === 'POST' && ['/v1/computer-files/list', '/v1/computer-files/attach'].includes(url.pathname)) {
        if (!uploadStore) throw fail(503, '电脑端尚未启用附件');
        const { threadId, id, offset,query,descending } = await body(request);
        const thread = currentThread(threadId);
        if (typeof threadId !== 'string' || !thread?.writable) throw fail(403, '请先连接可发送消息的会话');
        const cwd = bridge.fileRoot?.(threadId);
        const scope = JSON.stringify([sessionHash, threadId, cwd]);
        const authorized = () => sessions.has(sessionHash) && !response.destroyed;
        try {
          if (url.pathname.endsWith('/list')) {
            const listing = await computerFiles.list(scope, cwd, id, offset,query,descending===true);
            if (!authorized()) throw fail(401, '设备授权已撤销');
            reply(response, 200, listing);
          } else {
            const file = await computerFiles.attach(scope, id, uploadStore, {
              session: sessionHash, threadId, key: request.headers['idempotency-key'], authorized,
            });
            reply(response, 200, { file });
          }
        } catch (error) {
          if (error.status) throw error;
          throw fail(409, '电脑文件无法读取或已移动，请重新选择');
        }
        return;
      }
      const chunked = url.pathname === '/v1/upload/chunk' && ['GET','POST'].includes(request.method);
      if (chunked || (url.pathname === '/v1/upload' && ['POST','DELETE'].includes(request.method))) {
        if(!uploadStore)throw fail(503,'电脑端尚未启用附件上传');
        const threadId=url.searchParams.get('threadId'),thread=currentThread(threadId);
        if(!thread||thread.writable===false)throw fail(403,'此聊天未授权上传附件');
        if(request.method==='DELETE'){reply(response,200,await uploadStore.discard(url.searchParams.get('id'),sessionHash,threadId));return;}
        if(request.method==='POST'&&!request.headers['content-type']?.startsWith('application/octet-stream'))throw fail(415,'文件上传需要二进制请求');
        request.setTimeout(60000,()=>request.destroy());
        const options={session:sessionHash,threadId,name:url.searchParams.get('name'),mime:url.searchParams.get('mime'),key:url.searchParams.get('key')||request.headers['idempotency-key'],authorized:()=>sessions.has(sessionHash)};
        if (request.method === 'POST') uploadScope = {session:sessionHash, threadId};
        if (chunked) {
          const result = await uploadStore.chunk(request.method==='GET'?null:request, {...options, total:Number(request.headers['upload-length']),
            digest:request.headers['upload-sha256'], offset:request.method==='POST'?Number(request.headers['upload-offset']):null,
            batch:request.headers['upload-batch']==='1', length:Number(request.headers['content-length'])});
          reply(response,200,result);
        } else reply(response,200,{file:await uploadStore.receive(request,options)});
        return;
      }
      if (request.method === 'GET' && url.pathname === '/v1/file') {
        const threadId=url.searchParams.get('threadId');
        const thread=currentThread(threadId);
        if(!thread)throw fail(403,'聊天不在授权范围内');
        const id = url.searchParams.get('id');
        const cwd = bridge.fileRoot?.(threadId);
        let reference;
        let history;
        if(url.searchParams.get('computer')==='1'){
          if(!thread.writable)throw fail(403,'当前聊天无法下载电脑文件');
          reference=await computerFiles.download(JSON.stringify([sessionHash,threadId,cwd]),id);
        }else if (url.searchParams.get('draft') === '1') {
          if (!uploadStore || !thread.writable) throw fail(403, '当前聊天无法查看附件草稿');
          const [draft] = await uploadStore.resolve([id], sessionHash, threadId);
          if (draft.kind !== 'image' || draft.committed) throw fail(403, '请选择草稿中的图片');
          reference = fileReference(draft.path);
        } else {
          reference = findChatFile(thread, id);
          if (!reference) history = historyFiles.get(sessions.get(sessionHash))?.get(`${threadId}:${id}`);
        }
        const asset=url.searchParams.get('asset');
        if(fileReads>=(asset?8:2))throw fail(429,'文件正在读取，请稍后重试');
        fileReads++;
        try{
          const checkHistory = () => {
            if (!history) return;
            const live = currentThread(threadId);
            if (!live || history.page.scope !== bridge.historyFileScope?.(threadId) ||
                history.page.cwd !== bridge.fileRoot?.(threadId) || live.turns.some(turn => turn.id === history.turnId)) {
              throw fail(403, '聊天已变化，请重新加载历史');
            }
          };
          if (history) {
            checkHistory();
            const {page, turnId} = history;
            // Concurrent HTML subresources share one read of the original opaque cursor.
            page.pending ??= bridge.history(threadId, page.options).finally(() => { page.pending = null; });
            const previous = await page.pending.catch(() => { throw fail(403, '请重新加载聊天历史'); });
            checkHistory();
            reference = findChatFile(previous, id, turnId);
          }
          if(asset)reference=await htmlAsset(reference,cwd,asset);
          const {handle,size}=await openChatFile(reference,cwd);
          try{
            if(asset&&size>8*1024*1024)throw fail(413,'预览资源超过 8 MiB');
            if(response.destroyed)return;
            const info=await handle.stat({bigint:true});
            if(!sessions.has(sessionHash))throw fail(401,'设备授权已撤销');
            checkHistory();
            const etag='"'+hash(`${id}:${info.ino}:${info.size}:${info.mtimeNs}:${info.ctimeNs}`)+'"';
            const range=request.headers.range;
            const resume=range && (!request.headers['if-range']||request.headers['if-range']===etag);
            const start=resume?Number(/^bytes=(\d+)-$/.exec(range)?.[1]):0;
            if(resume&&(!Number.isSafeInteger(start)||start>=size)){
              response.writeHead(416,{'content-range':`bytes */${size}`});response.end();return;
            }
            response.writeHead(resume?206:200,{'content-type':'application/octet-stream','cache-control':'no-store','x-content-type-options':'nosniff','content-length':size-start,
              etag,'accept-ranges':'bytes',...(resume?{'content-range':`bytes ${start}-${size-1}/${size}`}:{})});
            if(size===0)response.end();
            else await pipeline(handle.createReadStream({autoClose:false,start,end:size-1,highWaterMark:Math.min(size-start,256*1024)}),response);
            return;
          }finally{await handle.close();}
        }finally{fileReads--;}
      }
      if (request.method === 'DELETE' && url.pathname === '/v1/session') {
        forgetWorkspace(sessions.get(sessionHash));
        try { await mutateSessions(() => sessions.delete(sessionHash)); } catch { throw fail(500, '撤销失败'); }
        syncWindows.delete(sessionHash);selections.delete(sessionHash);
        streams.get(sessionHash)?.stop();
        changed(); reply(response, 200, { revoked: true }); return;
      }
      if (request.method === 'POST' && url.pathname === '/v1/thread-status') {
        const {ids} = await body(request, 8192);
        if (!Array.isArray(ids) || !ids.length || ids.length > 32 ||
            ids.some(id => typeof id !== 'string' || !/^[a-zA-Z0-9_-]{1,128}$/.test(id))) {
          throw fail(400,'无效的会话列表');
        }
        if (sidebarReads.size >= 2 || sidebarReads.has(sessionHash)) throw fail(429,'正在查询会话状态');
        sidebarReads.add(sessionHash);
        try {
          const working = await bridge.sidebarStatus([...new Set(ids)]);
          if (!sessions.has(sessionHash)) throw fail(401,'设备授权已撤销');
          reply(response,200,{working});
        } finally { sidebarReads.delete(sessionHash); }
        return;
      }
      if (request.method === 'GET' && url.pathname === '/v1/threads') {
        let reload;
        const scope = url.searchParams.get('reload');
        if (scope !== null) {
          const id = url.searchParams.get('threadId');
          if (scope === 'one' ? !/^[a-zA-Z0-9_-]{1,128}$/.test(id || '') : scope !== 'all' || id !== null)
            throw fail(400, '请选择要重新加载的会话');
          if (!bridge.reloadThreads) throw fail(501, '当前版本不支持重新加载会话');
          const device = sessions.get(sessionHash);
          reload = await bridge.reloadThreads(id, () => sessions.get(sessionHash) === device && !response.destroyed);
        }
        const threads=await bridge.catalog(), canCreateThreads=!!bridge.allowSelectedChats&&!!bridge.chatCreator;
        if (!sessions.has(sessionHash)) throw fail(401, '设备授权已撤销');
        const workspaces=canCreateThreads ? Array.from(bridge.historyReader?.workspaces?.values()||[],({id,name})=>({id,name})) : [];
        const grant = workspaceGrants.get(sessions.get(sessionHash));
        reply(response, 200, { threads,workspaces,canCreateThreads,canManageThreads:canCreateThreads,reload,
          ...(grant && {canCreateWorkspaces:true,workspaceRoots:[grant.creator.root]}) }); return;
      }
      const workspaceReceipt = request.method === 'GET' && url.pathname === '/v1/workspaces/receipt';
      if (workspaceReceipt || request.method === 'POST' && url.pathname === '/v1/workspaces/new') {
        const device = sessions.get(sessionHash), grant = workspaceGrants.get(device);
        const authorized = () => !!grant && sessions.get(sessionHash) === device &&
          workspaceGrants.get(device) === grant && !response.destroyed;
        if (!authorized()) throw fail(403, '请先在电脑授权新建工作区');
        const id = request.headers['idempotency-key'];
        if (url.search || typeof id !== 'string' || !/^[a-zA-Z0-9-]{16,80}$/.test(id))
          throw fail(400, '需要有效的工作区操作编号');
        const key = `${sessionHash}:${id}`;
        let result;
        if (workspaceReceipt) {
          const entry = workspaceReceipts.get(key);
          if (entry?.workspace !== grant) { reply(response, 200, {state:'unknown'}); return; }
          if (!entry.settled) { reply(response, 200, {state:'pending'}); return; }
          result = await entry.promise;
        } else {
          const input = await body(request, 1024);
          if (!authorized()) throw fail(403, '工作区创建授权已撤销');
          grant.creator.validate(input);
          const payloadHash = hash(JSON.stringify(['new-workspace',input.rootId,input.name]));
          result = await runIdempotent(key, payloadHash, async () => {
            const action = {at:new Date().toISOString(),deviceName:device.name,op:'new-workspace'};
            let created;
            try {
              created = await grant.creator.create(input, authorized);
            } catch (error) {
              server.emit('controlAction', {...action,ok:false});
              throw error;
            }
            server.emit('controlAction', {...action,ok:true});
            const receipt = {directoryCreated:true,projectRegistered:true,sidebarVisible:null};
            // Only a fresh desktop sidebar snapshot can confirm visibility, not project/list alone.
            let deadline;
            try {
              const timeout = new Promise(resolve => { deadline = setTimeout(resolve, 2500, false); });
              if (authorized() && await Promise.race([bridge.refreshCatalog?.({force:true}),timeout])
                  && bridge.historyReader?.desktopWorkspaceCatalog) {
                receipt.sidebarVisible = false;
                for (const row of bridge.historyReader.workspaces.values()) {
                  if (row.nativeId !== created.nativeId) continue;
                  receipt.sidebarVisible = true;
                  if (bridge.allowSelectedChats && bridge.chatCreator) receipt.workspaceId = row.id;
                  break;
                }
              }
            } catch { /* A failed read cannot undo a confirmed registration. */ }
            finally { clearTimeout(deadline); }
            return receipt;
          }, {workspace:grant});
        }
        if (!authorized()) throw fail(403, '工作区创建授权已撤销，请先在电脑检查结果');
        reply(response, 200, workspaceReceipt ? {state:'complete',id,result} : result);
        return;
      }
      if(request.method==='POST'&&url.pathname==='/v1/desktop/reload'){
        const input=await body(request,256),id=request.headers['idempotency-key'];
        if(input.confirm!==true||Object.keys(input).length!==1||typeof id!=='string'||!/^[a-zA-Z0-9-]{16,80}$/.test(id))throw fail(400,'请确认刷新电脑页面');
        try{
          const result=await runIdempotent(`${sessionHash}:${id}`,hash('desktop-reload'),async()=>{
            if(!sessions.has(sessionHash))throw fail(401,'设备授权已撤销');
            if(reloadBusy||now()<nextReload)throw fail(429,'已请求重载，请稍后再试');
            if(!bridge.reloadDesktop)throw fail(409,'请升级电脑插件与 Codex++ 兼容桥');
            reloadBusy=true;
            nextReload=now()+15000;
            const action={at:new Date().toISOString(),deviceName:sessions.get(sessionHash).name,op:'desktop-reload'};
            try{
              const outcome=await bridge.reloadDesktop();
              server.emit('controlAction',{...action,ok:true});
              return outcome;
            }catch(error){server.emit('controlAction',{...action,ok:false});throw error;}
            finally{reloadBusy=false;}
          });
          reply(response,200,result);
        }catch(error){throw fail(error.status||409,error.message);}
        return;
      }
      if(request.method==='POST'&&url.pathname==='/v1/threads/new'){
        const input=await body(request),id=request.headers['idempotency-key'];
        const target = input.workspaceId ?? input.baseThreadId;
        if (('baseThreadId' in input) === ('workspaceId' in input) || typeof target !== 'string' || !target.trim()
          || Object.keys(input).some(key => !['baseThreadId','workspaceId','name'].includes(key))
          || input.name !== undefined && (typeof input.name !== 'string' || input.name.length > 80))
          throw fail(400,'请选择项目，会话名称最多 80 字符');
        if(typeof id!=='string'||!/^[a-zA-Z0-9-]{16,80}$/.test(id))throw fail(400,'缺少有效操作编号');
        if (!bridge.allowSelectedChats || !bridge.chatCreator) throw fail(403,'请先在电脑允许手机选择和新建会话');
        const key=`${sessionHash}:${id}`,payloadHash=hash(JSON.stringify({operation:'new-thread',...input}));
        try{
          const creationTarget=input.workspaceId!==undefined ? `workspaceId:${target}` : `baseThreadId:${target}`;
          const operation=runIdempotent(key,payloadHash,async()=>{
            if(!sessions.has(sessionHash))throw fail(401,'设备授权已撤销');
            const previous=selections.get(sessionHash);
            const created=await bridge.createThread(input, () => sessions.has(sessionHash));
            if (!sessions.has(sessionHash)) throw fail(401,'设备授权已撤销');
            if (selections.get(sessionHash)===previous) selectThread(sessionHash,created.id);
            return created;
          },{creationTarget});
          const canRead = result => bridge.allowSelectedChats && bridge.chatCreator && (!result || hasThread(result.id));
          await replyToWrite(response,sessionHash,id,operation,request.headers.prefer==='respond-async',canRead);
        }catch(error){throw operationFailure(error);}return;
      }
      if(request.method==='POST'&&['/v1/threads/rename','/v1/threads/pin','/v1/threads/archive','/v1/threads/delete'].includes(url.pathname)){
        const op=url.pathname.slice('/v1/threads/'.length);
        const input=await body(request),id=request.headers['idempotency-key'];
        if(typeof input.threadId!=='string'||!/^[a-zA-Z0-9_-]{1,128}$/.test(input.threadId))throw fail(400,'需要有效聊天 ID');
        if(op==='rename'&&(typeof input.name!=='string'||!input.name.trim()||input.name.trim().length>80))throw fail(400,'请输入 1 到 80 个字符的会话名称');
        if(op==='pin'&&typeof input.pinned!=='boolean')throw fail(400,'缺少置顶状态');
        if(typeof id!=='string'||!/^[a-zA-Z0-9-]{16,80}$/.test(id))throw fail(400,'缺少有效操作编号');
        const key=`${sessionHash}:${id}`,payloadHash=hash(JSON.stringify({operation:'thread-'+op,...input}));
        try{
          const result=await runIdempotent(key,payloadHash,()=>{
            const prior=locks.get(input.threadId)||Promise.resolve();
            const queued=prior.catch(()=>{}).then(async()=>{
              if(!sessions.has(sessionHash))throw fail(401,'设备授权已撤销');
              const action={at:new Date().toISOString(),deviceName:sessions.get(sessionHash)?.name,threadId:input.threadId,op:'thread-'+op};
              try{
                let outcome;
                if(op==='rename'){if(typeof bridge.renameThread!=='function')throw fail(501,'当前版本不支持重命名会话');outcome=await bridge.renameThread(input.threadId,input.name);}
                else if(op==='pin'){if(typeof bridge.pinThread!=='function')throw fail(501,'当前版本不支持置顶会话');outcome=await bridge.pinThread(input.threadId,input.pinned);}
                else if(op==='archive'){if(typeof bridge.archiveThread!=='function')throw fail(501,'当前版本不支持归档会话');outcome=await bridge.archiveThread(input.threadId);}
                else {if(typeof bridge.deleteThread!=='function')throw fail(501,'当前版本不支持删除会话');outcome=await bridge.deleteThread(input.threadId);}
                if (op==='archive' || op==='delete') {
                  for (const [session, selected] of selections) if (selected.id===input.threadId) selectThread(session, undefined);
                }
                server.emit('controlAction',{...action,ok:true});changed();return outcome;
              }catch(error){server.emit('controlAction',{...action,ok:false});throw error;}
            }).finally(()=>{if(locks.get(input.threadId)===queued)locks.delete(input.threadId);});
            locks.set(input.threadId,queued);
            return queued;
          });
          reply(response,200,result);
        }catch(error){throw fail(error.status||(error.code==='THREAD_NOT_FOUND'?404:409),error.message);}return;
      }
      if (request.method === 'GET' && url.pathname === '/v1/history') {
        const paged=url.searchParams.get('paged')==='1';
        const cursor=url.searchParams.get('cursor');
        if(cursor&&(!paged||cursor.length>2048))throw fail(400,'历史分页位置无效');
        if(historyReads>=(paged?3:2))throw fail(429,'历史正在同步，请稍后重试');historyReads++;
        try {
          const rawLimit=url.searchParams.get('limit');
          const limit=rawLimit?Math.max(1,Math.min(50,Number.parseInt(rawLimit,10)||10)):10;
          const threadId=url.searchParams.get('threadId');
          const options = {limit, paged, cursor};
          const thread=paged?await bridge.history(threadId,options):
            limit===10?await bridge.history(threadId):await bridge.history(threadId,{limit});
          if(!sessions.has(sessionHash))throw fail(401,'设备授权已撤销');
          if (paged && !response.destroyed) rememberHistoryPage(sessions.get(sessionHash), thread, options);
          reply(response,200,{thread});
        }
        catch(error){throw fail(error.status||403,error.message);}finally{historyReads--;}return;
      }
      if (request.method === 'GET' && url.pathname === '/v1/tool-detail') {
        const threadId = url.searchParams.get('threadId');
        const turnId = url.searchParams.get('turnId'), itemId = url.searchParams.get('itemId');
        const thread = currentThread(threadId);
        const turn = thread?.turns?.find(row => row.id === turnId);
        if (!threadId || !turnId || !itemId || !turn?.timeline?.some(row => row.id === itemId && row.type === 'tool')) {
          throw fail(403, '此工具记录不在当前聊天中');
        }
        const item = await bridge.toolDetail(threadId, turnId, itemId);
        if (!sessions.has(sessionHash)) throw fail(401, '设备授权已撤销');
        if (!item) throw fail(404, '工具记录暂不可用');
        reply(response, 200, item); return;
      }
      if (request.method === 'GET' && url.pathname === '/v1/usage') {
        const requestedThreadId = url.searchParams.get('threadId');
        if (requestedThreadId && !hasThread(requestedThreadId)) throw fail(403, '聊天不在授权范围内');
        const effectiveThreadId = requestedThreadId || selectedThread(sessionHash);
        reply(response, 200, await bridge.usage(url.searchParams.get('date') || undefined, effectiveThreadId)); return;
      }
      if (request.method === 'GET' && url.pathname === '/v1/prompts') {
        if (typeof bridge.listPrompts !== 'function') throw fail(501, '当前版本不支持提示词管理');
        reply(response, 200, await bridge.listPrompts()); return;
      }
      if (request.method === 'POST' && ['/v1/prompts/activate', '/v1/prompts/disable', '/v1/prompts/save', '/v1/prompts/delete', '/v1/prompts/builtin-override', '/v1/prompts/builtin-reset'].includes(url.pathname)) {
        const op = url.pathname.slice('/v1/prompts/'.length);
        const input = await body(request, (op === 'save' || op === 'builtin-override') ? 256 * 1024 : 65536);
        const id = request.headers['idempotency-key'];
        if (typeof id !== 'string' || !/^[a-zA-Z0-9-]{16,80}$/.test(id)) throw fail(400, '缺少有效操作编号');
        const handlers = {
          activate: () => typeof bridge.activatePrompt === 'function' ? bridge.activatePrompt(input) : null,
          disable: () => typeof bridge.disablePrompt === 'function' ? bridge.disablePrompt() : null,
          save: () => typeof bridge.savePrompt === 'function' ? bridge.savePrompt(input) : null,
          delete: () => typeof bridge.deletePrompt === 'function' ? bridge.deletePrompt(input) : null,
          'builtin-override': () => typeof bridge.saveBuiltinPromptOverride === 'function' ? bridge.saveBuiltinPromptOverride(input) : null,
          'builtin-reset': () => typeof bridge.resetBuiltinPromptOverride === 'function' ? bridge.resetBuiltinPromptOverride(input) : null,
        };
        const key = `${sessionHash}:${id}`;
        const payloadHash = hash(JSON.stringify({ operation: 'prompt-' + op, ...input }));
        try {
          const result = await runIdempotent(key, payloadHash, () => {
            const lockKey = '__codexx_prompts__';
            const prior = locks.get(lockKey) || Promise.resolve();
            const queued = prior.catch(() => {}).then(async () => {
              if (!sessions.has(sessionHash)) throw fail(401, '设备授权已撤销');
              const action = { at: new Date().toISOString(), deviceName: sessions.get(sessionHash)?.name, op: 'prompt-' + op };
              try {
                const outcome = await handlers[op]();
                if (!outcome) throw fail(501, '当前版本不支持提示词管理');
                server.emit('controlAction', { ...action, ok: true });
                return outcome;
              } catch (error) { server.emit('controlAction', { ...action, ok: false }); throw error; }
            }).finally(() => { if (locks.get(lockKey) === queued) locks.delete(lockKey); });
            locks.set(lockKey, queued);
            return queued;
          });
          reply(response, 200, result);
        } catch (error) { throw fail(error.status || 409, error.message); }
        return;
      }
      if (request.method === 'GET' && url.pathname === '/v1/models') {
        const threadId = url.searchParams.get('threadId');
        if (!hasThread(threadId)) throw fail(403, '聊天不在授权范围内');
        let options, failure;
        try { options = await bridge.modelOptions(threadId); }
        catch (error) { failure = fail(400, error.message); }
        if (!sessions.has(sessionHash)) throw fail(401, '设备授权已撤销');
        if (!hasThread(threadId)) throw fail(403, '聊天不在授权范围内');
        if (failure) throw failure;
        reply(response, 200, options);
        return;
      }
      if (request.method === 'POST' && url.pathname === '/v1/select') {
        const input = await body(request);
        if (typeof input.threadId !== 'string') throw fail(400, '需要聊天 ID');
        try { await bridge.openThread(input.threadId); } catch (error) { throw fail(error.code==='THREAD_NOT_FOUND'?404:403, error.message); }
        selectThread(sessionHash,input.threadId);
        changed(); reply(response, 200, { selected: input.threadId }); return;
      }
      if (request.method === 'GET' && url.pathname === '/v1/state') {
        const timelineReplies = url.searchParams.get('timelineReplies') === '1';
        if (url.searchParams.get('stream') === '1' && url.searchParams.get('delta') === '1') {
          const replyPrefixes = url.searchParams.get('replyPrefixes');
          const prefixMin = replyPrefixes === '2' ? 4096 : replyPrefixes === '1' ? 8192 : 0;
          const fastReplies = timelineReplies && replyPrefixes === '2' && url.searchParams.get('replyAppend') === '1';
          let appendBase, metadataRevision;
          streams.get(sessionHash)?.stop();
          const requestedAfter = url.searchParams.get('after') || '';
          const stream = streamState(response, previous => {
            const threads = prioritizeThreads(bridge.snapshot(), selectedThread(sessionHash));
            const threadId = threads[0]?.id;
            stream.threadId = threadId;
            stream.version = version;
            const cached = syncWindows.get(sessionHash);
            const sameWindow = cached && cached.threadId === threadId && cached.timelineReplies === timelineReplies
              && cached.prefixMin === prefixMin;
            // A write can be cut mid-frame. Keep just the preceding stream digest, never
            // a chain of snapshots. Only the phone knows which version it actually merged.
            const after = previous ? String(previous.version) : requestedAfter;
            const baseline = previous || (sameWindow && cached.prior && String(cached.prior.version) === after
              ? cached.prior : cached?.latest);
            const result = mobileStateWindow(threads, baseline, version, after, timelineReplies, prefixMin,
              { reuseMetadataRows: true });
            if (fastReplies) appendBase = compactLiveReply(threads[0], result.payload, appendBase);
            const prior = sameWindow && previous === cached.latest ? previous : undefined;
            syncWindows.set(sessionHash, {latest:result.baseline, prior, threadId, timelineReplies, prefixMin});
            const state = fastReplies
              ? getFastMetadata()
              : {value: {desktopVersion, deviceId, connectionAddresses, networkPath: networkPathProvider() || {}}, revision: undefined};
            const unchanged = fastReplies && result.payload.threads[0]?.replyAppend && metadataRevision === state.revision;
            metadataRevision = state.revision;
            const metadata = state.value;
            return { baseline: result.baseline, payload: { version, ...(!unchanged && metadata), ...result.payload } };
          }, () => {
            const device = sessions.get(sessionHash);
            if (!device) return false;
            device.lastSeen = now();
            return true;
          }, () => streams.delete(sessionHash));
          stream.listener = request.socket.server;
          stream.fastReplies = fastReplies;
          streams.set(sessionHash, stream);
          stream.send();
          return;
        }
        if (url.searchParams.get('after') === String(version) && (url.searchParams.get('delta') !== '1' || syncWindows.has(sessionHash))) {
          if (waiters.size >= 32) throw fail(429, '连接过多');
          await new Promise(resolve => {
            const done = () => { clearTimeout(timer); waiters.delete(done); response.off('close', done); resolve(); };
            const timer = setTimeout(done, 20000); waiters.add(done); response.once('close', done);
          });
        }
        if (!sessions.has(sessionHash)) throw fail(401, '设备授权已撤销');
        if (url.searchParams.get('delta') === '1') {
          const threads = prioritizeThreads(bridge.snapshot(), selectedThread(sessionHash));
          const result = mobileStateWindow(threads, syncWindows.get(sessionHash)?.latest, version,
            url.searchParams.get('after'), timelineReplies, 0, { reuseMetadataRows: true });
          syncWindows.set(sessionHash, {latest:result.baseline});
          reply(response, 200, { version, desktopVersion, deviceId, connectionAddresses, networkPath: networkPathProvider() || {}, ...result.payload });
        } else reply(response, 200, { version, desktopVersion, deviceId, connectionAddresses, networkPath: networkPathProvider() || {}, threads: prioritizeThreads(bridge.snapshot(),selectedThread(sessionHash)) });
        return;
      }
      // A lost response is not permission to run a command again, even after a restart or eviction.
      const creationReceipt = url.pathname === '/v1/threads/new/receipt';
      if (request.method === 'GET' && (creationReceipt || url.pathname === '/v1/command/receipt')) {
        const id = request.headers['idempotency-key'];
        const threadId = url.searchParams.get('threadId');
        if (!/^[a-zA-Z0-9-]{16,80}$/.test(id || '')) throw fail(400,'缺少有效操作编号');
        let creationTarget;
        if (creationReceipt) {
          const field=url.searchParams.has('workspaceId') ? 'workspaceId' : 'baseThreadId';
          const target=url.searchParams.get(field);
          if (!target?.trim() || url.searchParams.size!==1) throw fail(400,'缺少创建目标');
          if (!bridge.allowSelectedChats || !bridge.chatCreator) throw fail(403,'手机新建会话授权已撤销');
          creationTarget=`${field}:${target}`;
        } else {
          if (!threadId) throw fail(400, '缺少操作编号或聊天');
          if (!hasThread(threadId)) throw fail(403, '聊天不在授权范围内');
        }
        const entry = lookupOperation(`${sessionHash}:${id}`, now());
        if (creationReceipt ? entry?.creationTarget !== creationTarget : entry?.commandThread !== threadId) {
          reply(response, 200, { state: 'unknown' }); return;
        }
        if (!entry.settled && request.headers.prefer==='wait=3') {
          await waitForReceipt(entry);
          if (!sessions.has(sessionHash)) throw fail(401,'设备授权已撤销');
          if (creationReceipt ? !bridge.allowSelectedChats || !bridge.chatCreator : !hasThread(threadId))
            throw fail(403,'操作授权已变化');
        }
        if (!entry.settled) { reply(response, 200, { state: 'pending' }); return; }
        let result;
        try { result = await entry.promise; }
        catch (error) { throw operationFailure(error); }
        if (!sessions.has(sessionHash)) throw fail(401, '设备授权已撤销');
        if (creationReceipt && !hasThread(result.id)) throw fail(403,'新会话已不在授权范围内');
        reply(response, 200, { state: 'complete', id, result });
        return;
      }
      if (request.method === 'POST' && url.pathname === '/v1/command') {
        const input = await body(request, maxCommandBytes);
        if (typeof input.threadId !== 'string' || !['start', 'continue', 'steer', 'queue', 'queue-remove', 'queue-resume', 'queue-send-now', 'queue-edit', 'history-edit', 'interrupt', 'approve', 'model', 'answer','goal-set','goal-clear','fork','compact','agent-records','plan-apply','access'].includes(input.op)) throw fail(400, '不支持的操作');
        if(input.op==='continue' && (typeof input.turnId!=='string'||!input.turnId||input.turnId.length>256))throw fail(400,'缺少中断任务编号');
        if(input.mode!==undefined&&(input.op!=='start'||!['plan','default'].includes(input.mode)))throw fail(400,'协作模式无效');
        if(input.op==='plan-apply'&&(typeof input.text!=='string'||!input.text.trim()||input.text.length>96000))throw fail(400,'计划为空或过长');
        if (input.op === 'history-edit') {
          if (['turnId','messageId','latestTurnId'].some(field => typeof input[field] !== 'string' || !input[field].trim() || input[field].length > 256)) throw fail(400, '缺少历史消息位置，请刷新后重试');
          if (input.confirmReplace !== true) throw fail(400, '请确认从这一轮重新生成');
        }
        if(['queue-resume','queue-send-now','queue-edit'].includes(input.op)&&(typeof input.messageId!=='string'||!input.messageId||input.messageId.length>160))throw fail(400,'缺少队列消息编号');
        if (['start', 'steer', 'queue', 'queue-edit', 'history-edit'].includes(input.op)) {
          const editing = input.op === 'queue-edit' || input.op === 'history-edit';
          if (typeof input.text !== 'string' || (!input.text.trim() && (editing || !input.attachments?.length))) {
            throw fail(400, editing ? '请输入消息内容' : '请输入消息或选择附件');
          }
        }

        if(input.attachments!==undefined&&(!['start','steer','queue'].includes(input.op)||!Array.isArray(input.attachments)||input.attachments.some(id=>typeof id!=='string'||!/^[a-f0-9]{64}$/.test(id))))throw fail(400,'附件列表无效');
        if (!hasThread(input.threadId)) throw fail(403, '聊天不在授权范围内');
        const id = request.headers['idempotency-key'];
        if (typeof id !== 'string' || !/^[a-zA-Z0-9-]{16,80}$/.test(id)) throw fail(400, '缺少有效操作编号');
        const key = `${sessionHash}:${id}`;
        const payloadHash = hash(JSON.stringify(input));
        try {
          // Both success and failure stay cached until TTL or LRU eviction: an uncertain mutation is not replayed.
          const operation = runIdempotent(key, payloadHash, () => {
            const prior = locks.get(input.threadId) || Promise.resolve();
            const queued = prior.catch(() => {}).then(async () => {
              if (!sessions.has(sessionHash)) throw fail(401, '设备授权已撤销');
              const action = { at: new Date().toISOString(), deviceName: sessions.get(sessionHash)?.name,
                threadId: input.threadId, op: input.op, requestId: input.requestId, decision: input.decision };
              try {
                let command=input;
                if(input.attachments?.length){if(!uploadStore)throw fail(503,'电脑端尚未启用附件上传');const files=await uploadStore.resolve(input.attachments,sessionHash,input.threadId);await uploadStore.commit(files);command={...input,attachments:files};}
                const outcome = await bridge.command(input.threadId, command, {authorized:()=>sessions.has(sessionHash)});
                if(input.op==='fork'&&outcome?.id&&sessions.has(sessionHash)){
                  selectThread(sessionHash,outcome.id);
                  changed(true);
                }
                server.emit('controlAction', { ...action, ok: true }); return outcome;
              } catch (error) { server.emit('controlAction', { ...action, ok: false }); throw error; }
            }).finally(() => {
              if (locks.get(input.threadId) === queued) locks.delete(input.threadId);
            });
            locks.set(input.threadId, queued);
            return queued;
          }, {commandThread:input.threadId});
          const canRead = input.op === 'model' ? () => hasThread(input.threadId) : undefined;
          await replyToWrite(response,sessionHash,id,operation,input.op==='model' && request.headers.prefer==='respond-async',canRead);
        }
        catch (error) { throw operationFailure(error); }
        return;
      }
      throw fail(404, '接口不存在');
    } catch (error) {
      if(request.url.startsWith('/v1/upload')) server.emit('uploadFailure',{at:new Date().toISOString(),stage:request.method==='GET'?'resume':request.url.startsWith('/v1/upload/chunk')?'chunk':'upload',status:error.status||500});
      if(response.headersSent){response.destroy(error);return;}
      if (uploadScope && error.status === 429 && error.reason === 'UPLOAD_CAPACITY') {
        const {session, threadId} = uploadScope;
        if (!sessions.has(session)) return reply(response,401,{error:'设备授权已撤销'});
        const thread = currentThread(threadId);
        if (!thread || thread.writable === false) return reply(response,403,{error:'此聊天未授权上传附件'});
        return reply(response,429,{error:'电脑上传队列已满，请稍后重试',reason:'UPLOAD_CAPACITY',
          activeUploads:uploadStore.activeFor(session,threadId)});
      }
      reply(response, error.status || 500, { error: error.status ? error.message : '服务请求失败',
        ...(error.directoryCreated === true ? {directoryCreated:true,projectRegistered:null,sidebarVisible:null} : {}),
        ...(['UPLOAD_OFFSET_CHANGED','OUTCOME_UNCONFIRMED'].includes(error.reason) ? {reason:error.reason} : {}) });
    }
  }
  manageStreams(server);
  server.on('close', () => { clearTimeout(publishTimer); cancelReply(); bridge.off('changed', changed); for (const wake of [...waiters]) wake(); });
  return {
    createListener({ confirmDirect } = {}) {
      return manageStreams(https.createServer(listenerOptions, (req, res) => handleRequest(req, res, confirmDirect)));
    },
    server,
    publishNetworkPath() { changed(true); },
    get pairingCode() { return pairingCode; },
    get pairingUntil() { return pairingUntil; },
    rotatePairing() { pairingCode = randomBytes(16).toString('hex'); pairingUntil = now() + pairingTtlMs; attempts.clear(); return { code: pairingCode, expiresAt: pairingUntil }; },
    listDevices() { return [...sessions.values()].map(device => ({
      id: device.tokenHash.slice(0, 24), name: device.name, direct: device.direct === true,
      createdAt: device.createdAt, lastSeen: device.lastSeen, recentlyOnline: !!device.lastSeen && now() - device.lastSeen < 45000,
      ...(eligible(device) && {workspaceSession, workspaceRoot:workspaceGrants.get(device)?.creator.root}),
    })); },
    async grantWorkspace(id, target, session) {
      const device = deviceById(id);
      if (!eligible(device) || !server.listening) throw fail(403, '仅支持已扫码配对的手机及已配置的桌面程序');
      if (session !== workspaceSession) throw fail(409, '服务已变化，请刷新后确认');
      if (workspaceGrants.has(device)) throw fail(409, '请先撤销原工作区授权');
      const creator = new WorkspaceCreator(workspaceClient, await approveWorkspaceRoot(target));
      if (deviceById(id) !== device || workspaceGrants.has(device) || !server.listening)
        throw fail(409, '设备授权已变化，请刷新后确认');
      workspaceGrants.set(device, {creator,keys:new Set()});
      return creator.root;
    },
    revokeWorkspace(id, rootId) {
      const device = deviceById(id), grant = workspaceGrants.get(device);
      if (!grant || grant.creator.root.id !== rootId) throw fail(409, '工作区授权已变化，请刷新后确认');
      forgetWorkspace(device);
      return {revoked:true};
    },
    async revokeDevice(id) {
      const device = deviceById(id), key = device?.tokenHash;
      if (!key) throw fail(404, '设备不存在');
      forgetWorkspace(device);
      await mutateSessions(() => sessions.delete(key)); streams.get(key)?.stop(); syncWindows.delete(key);selections.delete(key); changed(); return { revoked: true };
    },
  };
}
