import http from 'node:http';
import { randomBytes, timingSafeEqual } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawn } from 'node:child_process';
import { ConfigStore, addresses, validateConfig } from './config.mjs';
import { GatewayRuntime } from './runtime.mjs';
import { EasyTierManager } from './easytier.mjs';
import { pairingInfo } from './pairing.mjs';
import { desktopVersion } from './version.mjs';
import { readNoteGuardStatus } from './live-sync.mjs';
import { uptime } from 'node:os';
const fail = (status, message) => Object.assign(Error(message), { status });
const safeEqual = (a, b) => typeof a === 'string' && a.length === b.length && timingSafeEqual(Buffer.from(a), Buffer.from(b));
function publicPathRow(row, previous) {
  const route = row?.route || '未知';
  const transport = row?.transport || '';
  const latencyMs = Number.isFinite(row?.latencyMs) ? row.latencyMs : null;
  const lossRate = Number.isFinite(row?.lossRate) ? row.lossRate : null;
  if (previous && previous.route === route && previous.transport === transport
      && previous.latencyMs === latencyMs && previous.lossRate === lossRate) return previous;
  return { route, transport, latencyMs, lossRate };
}
function networkPathFields(mode, status, previous, summary) {
  if (summary && Array.isArray(summary.paths) && typeof summary.route === 'string') {
    if (previous && previous.route === summary.route && previous.paths === summary.paths) return previous;
    return {
      mode: mode === 'bundled' ? 'easytier' : 'lan',
      route: summary.route,
      label: summary.route === 'direct' ? '直连'
        : summary.route === 'relay' ? '中转'
          : summary.route === 'mixed' ? '直连/中转候选' : '路径确认中',
      paths: summary.paths,
    };
  }
  const paths = Array.isArray(status?.paths) ? status.paths : [];
  // All peers affect the route. Copy the visible rows only on the first public change.
  const count = Math.min(paths.length, 8);
  const prior = previous?.paths;
  let visible = prior?.length === count ? prior : new Array(count);
  let direct = false, relay = false;
  for (let i = 0; i < paths.length; i++) {
    const row = paths[i];
    if (row?.route === '直连') direct = true;
    else if (row?.route === '中继') relay = true;
    if (i >= count) continue;
    const next = i in paths ? publicPathRow(row, prior?.[i]) : undefined;
    if (next === visible[i]) continue;
    if (visible === prior) visible = prior.slice();
    if (next) visible[i] = next;
    else delete visible[i];
  }
  const route = direct && relay ? 'mixed' : direct ? 'direct' : relay ? 'relay' : 'unknown';
  if (previous && visible === prior && route === previous.route) return previous;
  return {
    mode: mode === 'bundled' ? 'easytier' : 'lan',
    route,
    label: route === 'direct' ? '直连' : route === 'relay' ? '中转' : route === 'mixed' ? '直连/中转候选' : '路径确认中',
    paths: visible,
  };
}
function timestampedPath({ mode, route, label, paths }) {
  return { mode, route, label, paths, updatedAt: new Date().toISOString() };
}
export function buildNetworkPathSnapshot(mode, status) {
  return timestampedPath(networkPathFields(mode, status));
}
export function networkPathSnapshot(runtime, easytier) {
  const summary = easytier.pathSummary;
  return timestampedPath(networkPathFields(runtime.active?.config?.mode, summary ? undefined : easytier.status(), undefined, summary));
}
export function createNetworkPathProvider(runtime, easytier) {
  let cache;
  return previousFastPath => {
    const revision = easytier.pathRevision;
    if (!Number.isSafeInteger(revision)) {
      cache = undefined;
      return networkPathSnapshot(runtime, easytier);
    }
    const mode = runtime.active?.config?.mode;
    if (!cache || cache.mode !== mode || cache.revision !== revision) {
      const previous = cache && cache.mode === mode ? cache.fields : undefined;
      const summary = easytier.pathSummary;
      const fields = networkPathFields(mode, summary ? undefined : easytier.status(), previous, summary);
      if (fields === previous) {
        cache.revision = revision;
      } else {
        if (fields.paths !== previous?.paths) {
          for (const row of fields.paths) Object.freeze(row);
          Object.freeze(fields.paths);
        }
        cache = { mode, revision, fields };
      }
    }
    // Normal reads need a fresh timestamp. Only reuse the exact snapshot held by this gateway.
    if (previousFastPath === undefined) return timestampedPath(cache.fields);
    if (previousFastPath && previousFastPath === cache.fastPath) return previousFastPath;
    cache.fastPath = Object.freeze(timestampedPath(cache.fields));
    return cache.fastPath;
  };
}
export async function createManager({ root, assets, binDir, port = 19547, runtime = new GatewayRuntime(root), easytier = new EasyTierManager(binDir, { dataDir: join(root, 'easytier') }), store = new ConfigStore(root), token = randomBytes(32).toString('hex'), onShutdown = () => {}, syncAutoStart = async () => {}, restoreDelays = [1000, 3000, 10000, 30000] }) {
  let mutation = Promise.resolve(); const events = [];
  const startedAt=new Date().toISOString();
  let restoreTimer, restoreGeneration = 0, closed = false;
  let recovery = { state: 'idle', attempts: 0, nextRetryAt: null };
  runtime.connectionPathProvider = createNetworkPathProvider(runtime, easytier);
  const cancelRestore = () => { ++restoreGeneration; clearTimeout(restoreTimer); restoreTimer = null; recovery = { state: 'idle', attempts: 0, nextRetryAt: null }; };
  const enqueue = operation => { const pending = mutation.catch(() => {}).then(operation); mutation = pending; return pending; };
  const record = message => { events.push({ at: new Date().toISOString(), message:message.slice(0,512) }); if (events.length > 50) events.shift(); };
  const diagnostics = async () => {
    const config=await store.public();
    const {running,mode,address,lanAddress,listeners,maxConnections,obsidian}=runtime.status();
    const {cidr,listenPort,rpcPort,devName,peers}=config?.easytier||{};
    return {
    generatedAt: new Date().toISOString(),
    startup:{startedAt,systemUptimeSeconds:Math.floor(uptime()),source:process.argv[1]?.endsWith('background.mjs')?'background':'direct'},
    noteGuards:await readNoteGuardStatus(root),
    version: desktopVersion,
    config:{mode:config?.mode,port:config?.port,autoStart:config?.autoStart,easytier:{cidr,listenPort,rpcPort,devName,peers}},
    addresses: addresses(),
    gateway: {running,mode,address,lanAddress,listeners,maxConnections,obsidian},
    uploadFailures:runtime.uploadFailures||[],
    easytier: easytier.diagnostics ? easytier.diagnostics() : easytier.status(),
    easytierNode: easytier.node ? await easytier.node() : null,
    recovery: { ...recovery },
    events,
    };
  };
  const status = async () => ({ kind: 'codex-lan-manager', version: desktopVersion, config: await store.public(), stopping: closed, addresses: addresses(), gateway: runtime.status(), noteGuards:await readNoteGuardStatus(root), easytier: easytier.status(), recovery: { ...recovery }, diagnosticsAvailable: true, events });
  const startConfigured = async () => {
    const saved = await store.load(); if (!saved) throw Error('请先保存连接配置');
    const config = { ...validateConfig(saved, { allowOfflineLan: saved.mode === 'bundled' }), secretCipher: saved.secretCipher };
    if (config.mode === 'bundled') {
      const wasRunning = !!easytier.child;
      await easytier.start(config,{gatewayAlreadyListening:runtime.active?.config?.port===config.port});
      try {
        const deadline = Date.now() + 60000;
        while (!addresses().some(row => row.address === config.host)) {
          if (!easytier.child) {
            const detail = easytier.status().lastError;
            throw Error(detail ? `EasyTier 启动失败：${detail}` : '内置 EasyTier 进程已退出；请导出诊断日志查看原因');
          }
          if (Date.now() > deadline) throw Error('内置 EasyTier 未创建虚拟网卡；请导出诊断日志检查权限、网卡和节点状态');
          await new Promise(resolve => setTimeout(resolve, 500));
        }
        await runtime.start(config); easytier.state = '已连接';
        void easytier.refreshPaths?.();
      } catch (error) {
        if(!wasRunning)await easytier.stop();
        throw error;
      }
    } else {
      if (easytier.child && runtime.active?.config.mode === 'bundled' && runtime.active.config.host === config.host) throw Error('已有网络不能使用即将停止的内置虚拟地址，请选择其他本机网卡');
      await runtime.start(config); await easytier.stop();
    }
    record('手机连接服务已启动'); return status();
  };
  const start = async () => {
    try { return await startConfigured(); }
    catch (error) {
      if(!easytier.child){easytier.lastError=error.message;easytier.state='启动失败';}
      record('连接启动失败：' + error.message); throw error;
    }
  };
  const restoreAttempt = generation => enqueue(async () => {
    if (closed || generation !== restoreGeneration) return;
    recovery = { state: 'starting', attempts: recovery.attempts + 1, nextRetryAt: null };
    try {
      const saved = await store.load();
      if (saved?.autoStart !== true) { cancelRestore(); return; }
      if (runtime.status().running) { recovery = { ...recovery, state: 'ready', nextRetryAt: null }; return; }
      await start();
      if (closed || generation !== restoreGeneration) return;
      recovery = { ...recovery, state: 'ready', nextRetryAt: null };
    } catch (error) {
      if (closed || generation !== restoreGeneration) return;
      // A prior listener can still be closing when Windows starts the login task.
      if(error.code !== 'EADDRINUSE' && /缺少 |子网与已有|请修改端口|权限不足|确认 UAC/.test(error.message)){
        recovery={...recovery,state:'failed',nextRetryAt:null};return;
      }
      const delay = restoreDelays[Math.min(recovery.attempts - 1, restoreDelays.length - 1)] ?? 30000;
      recovery = { ...recovery, state: 'waiting', nextRetryAt: new Date(Date.now() + delay).toISOString() };
      restoreTimer = setTimeout(() => { restoreTimer = null; void restoreAttempt(generation).catch(() => {}); }, delay);
      restoreTimer.unref();
    }
  });
  const restore = () => { cancelRestore(); return restoreAttempt(restoreGeneration); };
  // A VPN can remove the virtual address while EasyTier's process remains alive.
  // Treat that as a failed adapter and rebuild the managed connection.
  let missingAdapterSince = 0;
  let lastRoutes='';
  const needsAdapter = (rows,now) => {
    if (closed || runtime.active?.config?.mode !== 'bundled' || runtime.active.config.autoStart !== true) {
      missingAdapterSince = 0;
      return false;
    }
    const present = rows.some(row => row.address === runtime.active.config.host);
    if (present) { missingAdapterSince = 0; return !easytier.child; }
    if (!missingAdapterSince) missingAdapterSince = now;
    return now - missingAdapterSince >= 10000;
  };
  let lastConnected=null;
  const checkAdapter = async (list=addresses,now=Date.now()) => {
    if(easytier.child&&easytier.refreshPaths)void easytier.refreshPaths().then(()=>{
      const connected=easytier.connectedPeers;
      if(connected&&lastConnected?.some(peer=>!connected.includes(peer))){
        record(connected.length?`节点中断，其他 ${connected.length} 个节点仍已连接`:'节点均已断开，等待内核重连');
      }
      lastConnected=connected;
      const routes=(easytier.paths||[]).map(row=>`${row.ipv4||'公共节点'} ${row.route} ${row.transport}`).sort().join('、');
      if(routes!==lastRoutes){
        record('组网路径：'+(routes||'等待节点'));
        lastRoutes=routes;
        runtime.active?.gateway?.publishNetworkPath?.();
      }
    });
    if (!needsAdapter(list(),now)) return;
    await enqueue(async () => {
      if (!needsAdapter(list(),now)) return;
      const saved = await store.load();
      if (!saved?.autoStart || saved.mode !== 'bundled') return;
      await runtime.stop();
      await easytier.stop();
      record('检测到虚拟网卡中断，正在重建手机连接');
      void restore();
    }).catch(() => record('内置 EasyTier 恢复失败，稍后重试'));
  };
  const adapterTimer = setInterval(checkAdapter,15000);
  adapterTimer.unref();
  const server = http.createServer(async (request, response) => {
    const reply = (code, body, type = 'application/json; charset=utf-8') => {
      response.writeHead(code, { 'content-type': type, 'cache-control': 'no-store', 'x-content-type-options': 'nosniff', 'referrer-policy': 'no-referrer',
        'content-security-policy': "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' data:; frame-ancestors 'self'; base-uri 'none'" });
      response.end(typeof body === 'string' ? body : JSON.stringify(body));
    };
    try {
      const origin = `http://127.0.0.1:${server.address().port}`;
      if (request.headers.host !== new URL(origin).host || (request.headers.origin && request.headers.origin !== origin)) throw fail(403, '仅允许本机设置页面');
      const url = new URL(request.url, origin);
      if (request.method === 'GET' && ['/', '/app.js', '/chat-status.js', '/style.css', '/qrcode.js'].includes(url.pathname)) {
        const name = url.pathname === '/' ? 'index.html' : url.pathname.slice(1);
        reply(200, await readFile(join(assets, name), 'utf8'), name.endsWith('.html') ? 'text/html; charset=utf-8' : name.endsWith('.js') ? 'text/javascript; charset=utf-8' : 'text/css; charset=utf-8'); return;
      }
      if (!safeEqual(request.headers.authorization || '', 'Bearer ' + token)) throw fail(401, '请通过插件入口重新打开设置页面');
      if (request.method === 'GET' && url.pathname === '/api/status') { reply(200, await status()); return; }
      if (request.method === 'GET' && url.pathname === '/api/diagnostics') {
        const value = JSON.stringify(await diagnostics(), null, 2);
        response.writeHead(200, {
          'content-type': 'application/json; charset=utf-8',
          'cache-control': 'no-store',
          'content-disposition': `attachment; filename="codex-lan-diagnostics-${new Date().toISOString().replace(/[:.]/g, '-')}.json"`,
          'x-content-type-options': 'nosniff',
        });
        response.end(value);
        return;
      }
      if (request.method !== 'POST') throw fail(404, '接口不存在');
      if (!request.headers['content-type']?.startsWith('application/json')) throw fail(415, '需要 JSON 请求');
      let size = 0; const chunks = [];
      for await (const chunk of request) { size += chunk.length; if (size > 65536) throw fail(413, '配置过大'); chunks.push(chunk); }
      let input; try { input = JSON.parse(Buffer.concat(chunks)); } catch { throw fail(400, '配置格式无效'); }
      if (!input || typeof input !== 'object' || Array.isArray(input)) throw fail(400, '配置格式无效');
      const operation = mutation.catch(() => {}).then(async () => {
        if (url.pathname === '/api/shutdown') {
          // Publish the handover before acknowledging shutdown, while the HTTP server can still reply.
          if (!closed) {
            closed = true;
            clearInterval(adapterTimer);
            cancelRestore();
            setTimeout(onShutdown, 100);
          }
          return { stopping: true };
        }
        if (closed) throw fail(503, '手机连接后台正在退出');
        if (url.pathname === '/api/config') { const value = await store.save(input); cancelRestore(); await syncAutoStart(root); record('连接配置已保存，点击应用并启动后生效'); return value; }
        if (url.pathname === '/api/start') {
          cancelRestore();
          try{return await start();}
          catch(error){
            if((await store.load())?.autoStart&&!runtime.status().running)void restore();
            throw error;
          }
        }
        if (url.pathname === '/api/stop') { cancelRestore(); await runtime.stop(); await easytier.stop(); record('手机连接服务已停止'); return status(); }
        if (url.pathname === '/api/pairing') {
          if (input.apply === true) {
            const draft = validateConfig(input.config, { allowOfflineLan: input.config?.mode === 'bundled' });
            if (draft.mode !== input.mode) throw Error('配对方式与准备启用的连接方式不一致');
            // Reject invalid mobile network settings before writing config or changing a live connection.
            await pairingInfo({ address:`https://${draft.host}:${draft.port}`, fingerprint:'0'.repeat(64), code:'preflight', expiresAt:new Date(Date.now()+600000).toISOString() }, draft, input);
            await store.save(input.config);
            cancelRestore();
            await syncAutoStart(root);
            await start();
          }
          if (!runtime.active) throw Error('请先启动手机连接服务');
          const active = runtime.active.config;
          const saved = await store.load();
          if (!saved) throw Error('请先保存连接配置');
          if (JSON.stringify(active) !== JSON.stringify({
            ...validateConfig(saved, { allowOfflineLan: saved.mode === 'bundled' }),
            secretCipher: saved.secretCipher,
          })) throw Error('已保存配置尚未应用，请先应用并启动');
          // Validate credentials and mobile address before rotating a working pairing code.
          const info = await pairingInfo(runtime.pairing(false), active, input);
          return { ...info, ...runtime.pairing(input.rotate === true) };
        }
        if (url.pathname === '/api/workspace-grant' || url.pathname === '/api/workspace-revoke') {
          if (!runtime.active) throw fail(409, '服务尚未运行');
          const grant = url.pathname === '/api/workspace-grant';
          const fields = grant ? ['id','path','session','confirm'] : ['id','rootId'];
          if (Object.keys(input).length !== fields.length || fields.some(key =>
            key === 'confirm' ? input.confirm !== true : typeof input[key] !== 'string' || !input[key]))
            throw fail(400, '请确认设备和工作区父目录');
          const gateway = runtime.active.gateway;
          const value = grant ? await gateway.grantWorkspace(input.id,input.path,input.session)
            : gateway.revokeWorkspace(input.id,input.rootId);
          record(grant ? '已允许一台扫码手机在本次服务中新建工作区' : '已撤销一台手机的新建工作区权限');
          return value;
        }
        if (url.pathname === '/api/revoke') { if (!runtime.active) throw Error('服务尚未运行'); const value = await runtime.active.gateway.revokeDevice(input.id); record('已撤销一台手机的授权'); return value; }
        if (url.pathname === '/api/easytier-stop') { cancelRestore(); if (runtime.active?.config.mode === 'bundled') await runtime.stop(); await easytier.stop(); record('受管 EasyTier 已停止'); return status(); }
        if (url.pathname === '/api/elevate') {
          const script = fileURLToPath(new URL('../scripts/start-desktop-plugin.ps1', import.meta.url));
          const child = spawn('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', script, '-Administrator', '-DataDirectory', root], { windowsHide: true, stdio: 'ignore' });
          child.on('error', () => {}); child.unref(); return { requested: true };
        }
        throw fail(404, '接口不存在');
      });
      mutation = operation; reply(200, await operation);
    } catch (error) { reply(error.status || 400, { error: error.message }); }
  });
  server.maxConnections = 20; server.requestTimeout = 30000; server.headersTimeout = 10000;
  await new Promise((resolve, reject) => { server.once('error', reject); server.listen(port, '127.0.0.1', resolve); });
  const url = `http://127.0.0.1:${server.address().port}/#${token}`;
  return { server, token, url, status, start, restore, checkAdapter, async close() { closed = true; clearInterval(adapterTimer); cancelRestore(); await mutation.catch(() => {}); await runtime.stop(); await easytier.stop(); server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); } };
}
