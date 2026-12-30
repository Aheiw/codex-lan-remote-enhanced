import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { randomBytes, timingSafeEqual } from 'node:crypto';

// This endpoint stays on loopback. Phone authentication remains in CodexLAN's
// existing HTTPS gateway; neither this token nor arbitrary RPC is sent to it.
export const allowedMethods = new Set([
  'thread/read', 'thread/archive', 'thread/resume', 'thread/turns/list', 'thread/settings/update',
  'turn/start', 'turn/steer', 'turn/interrupt', 'lan/history-edit',
  'thread/queue/start','thread/queue/list', 'thread/queue/add', 'thread/queue/delete',
  'thread/goal/get','thread/goal/set','thread/goal/clear','thread/fork','thread/compact/start',
  'lan/task-state','lan/answer',
]);

// The renderer may resend an exchange after losing its acknowledgement.
function readQueuePart(entry, {index,total,queuePart}) {
  const size = 128 * 1024;
  const invalid = () => Error('排队消息分段无效，请刷新后确认');
  if (entry.method !== 'thread/queue/list' || !entry.delivered ||
      !Number.isInteger(total) || total < 2 || total > 64 ||
      !Number.isInteger(index) || index < 0 || index >= total ||
      typeof queuePart !== 'string' || !queuePart.length || queuePart.length > size ||
      (index < total - 1 && queuePart.length !== size)) throw invalid();
  entry.parts ??= {total, data:[]};
  const parts = entry.parts.data;
  if (entry.parts.total !== total || index > parts.length) throw invalid();
  if (index < parts.length) {
    if (parts[index] !== queuePart) throw invalid();
    return;
  }
  parts.push(queuePart);
  if (parts.length !== total) return;
  const json = parts.join('');
  if (Buffer.byteLength(json) > 8 * 1024 * 1024) throw invalid();
  const result = JSON.parse(json);
  if (!Array.isArray(result?.data)) throw invalid();
  return result;
}

export default async function createBridge({root:overrideRoot}={}) {
  const root = overrideRoot || path.join(process.env.LOCALAPPDATA, 'CodexLAN');
  const descriptor = path.join(root, 'secrets', 'live-bridge.local.json');
  const token = randomBytes(32).toString('hex');
  const authorization = Buffer.from('Bearer ' + token);
  const watched = new Set(), watchers = new Map(), pending = new Map();
  const eventLimit = 2048;
  const acceptedBatches = new Set();
  let events = [], sequence = 0, heartbeat = 0, reason='等待桌面接口', requestLogs = [], historyEdit = false;
  let tasks = false;
  let reloadRequest, reloadReceipt, canReload = false;
  const config = () => JSON.parse(fs.readFileSync(path.join(root, 'config.local.json'), 'utf8').replace(/^\uFEFF/, ''));
  function authorizeThread(id) {
    if (typeof id !== 'string' || !/^[a-zA-Z0-9_-]{1,128}$/.test(id)) throw Error('聊天标识无效');
    const saved = config();
    if (!saved.allowSelectedChats && !saved.threads?.some(row => row.id === id)) throw Error('聊天未经手机访问授权');
  }
  const server = http.createServer(async (request, response) => {
    const reply = (status, value) => { response.writeHead(status, {'content-type':'application/json; charset=utf-8','cache-control':'no-store'}); response.end(JSON.stringify(value)); };
    try {
      const supplied = Buffer.from(request.headers.authorization || '');
      if (request.headers.origin || supplied.length !== authorization.length || !timingSafeEqual(supplied, authorization)) return reply(403, {error:'本机桥接未授权'});
      const url = new URL(request.url, 'http://127.0.0.1');
      if (url.pathname === '/reload' && request.method === 'POST') {
        if (!canReload || Date.now()-heartbeat>=5000) throw Error('请先在电脑端热重载新版兼容桥');
        if (reloadRequest?.expires>Date.now() || pending.size) throw Error('电脑正在处理操作，请稍后再试');
        reloadRequest={id:randomBytes(16).toString('hex'),expires:Date.now()+4000};
        return reply(200,{id:reloadRequest.id});
      }
      if (url.pathname === '/reload' && request.method === 'GET') {
        return reply(200,{ready:canReload&&Date.now()-heartbeat<5000,receipt:reloadReceipt});
      }
      if (request.method === 'GET' && url.pathname === '/health') return reply(200, {ready:Date.now()-heartbeat<5000,transport:'codexpp-native',statusOnly:true,tasks,reason,methods:[...allowedMethods].filter(name => historyEdit || name !== 'lan/history-edit')});
      if (request.method === 'GET' && url.pathname === '/events') {
        const after = Number(url.searchParams.get('after') || 0);
        return reply(200, {events:events.filter(event => event.sequence>after),cursor:sequence,gap:events.length>0 && after>0 && after<events[0].sequence-1});
      }
      if (request.method === 'GET' && url.pathname === '/usage-metrics') {
        return reply(200, { requestLogs });
      }
      let bytes = 0, chunks = [];
      for await (const chunk of request) { bytes += chunk.length; if (bytes>8*1024*1024) return reply(413,{error:'请求过大'}); chunks.push(chunk); }
      const body = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
      if (request.method === 'POST' && url.pathname === '/watch') {
        authorizeThread(body.threadId);
        const owner=String(body.clientId||'legacy').slice(0,128);
        const owners=watchers.get(body.threadId)||new Set();
        if (body.following === false) {owners.delete(owner);if(!owners.size){watched.delete(body.threadId);watchers.delete(body.threadId);}}
        else { if (!watched.has(body.threadId) && watched.size>=24) throw Error('跟随聊天过多');owners.add(owner);watchers.set(body.threadId,owners);watched.add(body.threadId); }
        return reply(200,{accepted:true});
      }
      if (request.method !== 'POST' || url.pathname !== '/rpc' || !allowedMethods.has(body.method)) return reply(400,{error:'不支持的桥接操作'});
      authorizeThread(body.params?.threadId);
      const statusOnly = body.statusOnly === true && body.method === 'thread/read';
      if (!statusOnly && !watched.has(body.params.threadId)) throw Error('请先跟随已授权聊天');
      if (statusOnly) body.params = {threadId:body.params.threadId,includeTurns:false};
      if (Date.now()-heartbeat>=5000) throw Error('Codex 实时接口尚未就绪');
      // A late reply from a restarted extension must never acknowledge a new command.
      const id = randomBytes(16).toString('hex');
      const result = await new Promise((resolve,reject) => {
        const timer = setTimeout(() => { pending.delete(id); reject(Error('桌面操作超时；请确认结果后再重试')); },30000);
        pending.set(id,{id,method:body.method,params:body.params,resolve,reject,timer,delivered:false});
      });
      if (statusOnly) {
        const {id,status} = result.thread;
        return reply(200,{result:{thread:{id,status:{type:status?.type}}}});
      }
      reply(200,{result});
    } catch (error) { if (!response.headersSent) reply(409,{error:error.message}); }
  });
  await new Promise((resolve,reject) => {server.once('error',reject);server.listen(0,'127.0.0.1',resolve);});
  fs.mkdirSync(path.dirname(descriptor),{recursive:true});
  fs.writeFileSync(descriptor,JSON.stringify({origin:`http://127.0.0.1:${server.address().port}`,token,pid:process.pid}),{mode:0o600});
  process.on('exit',() => {try{if(JSON.parse(fs.readFileSync(descriptor)).pid===process.pid)fs.unlinkSync(descriptor);}catch{}});
  return {
    // A wake-up alone proves neither renderer readiness nor command delivery.
    waitForRetry({delayMs}={}) {
      const delay = [150,300,600,1200].includes(delayMs) ? delayMs : 150;
      return new Promise(resolve => setTimeout(() => resolve({waited:true}), delay));
    },
    exchange(input={}) {
      if(input.ready) heartbeat=Date.now(); else heartbeat=0;
      historyEdit = input.historyEdit === true;
      tasks = input.tasks === true;
      canReload = input.canReload === true;
      if(input.ready && canReload && /^[a-f0-9]{32}$/.test(input.receipt))reloadReceipt=input.receipt;
      reason=input.ready?'':String(input.reason||'等待桌面接口').slice(0,300);
      if (Array.isArray(input.requestLogs)) requestLogs = input.requestLogs.slice(0, 100);
      for(const result of input.results||[]) {
        const entry=pending.get(result.id);if(!entry)continue;
        try {
          if(result.error)throw Error(String(result.error));
          if(entry.parts || result.queuePart !== undefined) {
            const queue = readQueuePart(entry,result);
            if (!queue) continue;
            if (!watched.has(entry.params.threadId)) throw Error('聊天已取消跟随');
            authorizeThread(entry.params.threadId);
            entry.resolve(queue);
          } else entry.resolve(result.result);
        } catch {
          entry.reject(Error(result.error ? String(result.error) : '排队消息分段未确认，请刷新后核对'));
        }
        pending.delete(result.id);clearTimeout(entry.timer);
      }
      // Only deduplicate the event list. Results and new commands in a retry
      // have their own receipts, and identical text can be a genuine next delta.
      const batchId = input.eventBatchId;
      if (input.events?.length && !acceptedBatches.has(batchId)) {
        for (const event of input.events) {
          const id = event.params?.threadId;
          if (watched.has(id)) events.push({sequence:++sequence,method:event.method,params:event.params});
        }
        if (typeof batchId === 'string' && batchId.length && batchId.length <= 64) {
          acceptedBatches.add(batchId);
          if (acceptedBatches.size > eventLimit) acceptedBatches.delete(acceptedBatches.values().next().value);
        }
        if (events.length > eventLimit) events = events.slice(-eventLimit);
      }
      const commands=[];
      for(const entry of pending.values())if(input.ready&&!entry.delivered){entry.delivered=true;commands.push({id:entry.id,method:entry.method,params:entry.params});}
      const reload=input.ready&&canReload&&reloadRequest?.expires>Date.now()&&!pending.size ? reloadRequest.id : undefined;
      if(reload)reloadRequest=undefined;
      const work = {commands,watched:[...watched],reload,queueParts:true};
      if (input.background !== true) return work;
      // Hidden pages may stop running their timers. Pace the next exchange here,
      // but only an actual renderer call above can renew the heartbeat.
      work.paced = true;
      if (commands.length || reload) return work;
      return new Promise(resolve => setTimeout(() => resolve(work), 150));
    },
    async dispose(){for(const entry of pending.values()){clearTimeout(entry.timer);entry.reject(Error('实时桥已停止'));}pending.clear();await new Promise(resolve=>server.close(resolve));try{if(JSON.parse(fs.readFileSync(descriptor)).pid===process.pid)fs.unlinkSync(descriptor);}catch{}},
  };
}
