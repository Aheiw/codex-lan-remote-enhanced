import { spawn } from 'node:child_process';
import { join } from 'node:path';
import { access, mkdir, writeFile } from 'node:fs/promises';
import net from 'node:net';
import { assertNoSubnetConflict, dpapi, run } from './config.mjs';
import { release } from 'node:os';

export async function probePeer(peer, timeout=2500) {
  const {hostname,port,protocol}=new URL(peer);
  if(protocol!=='tcp:')return {peer,reachable:null};
  const samples=[];
  for(let i=0;i<3;i++){
    const start=Date.now();
    samples.push(await new Promise(resolve=>{
      const socket=net.createConnection({host:hostname,port:Number(port)});
      const finish=value=>{socket.destroy();resolve(value);};
      socket.setTimeout(timeout,()=>finish(null));
      socket.once('connect',()=>finish(Date.now()-start));
      socket.once('error',()=>finish(null));
    }));
  }
  const ok=samples.filter(ms=>ms!==null);
  return {peer,reachable:!!ok.length,latencyMs:ok.length?Math.round(ok.reduce((a,b)=>a+b)/ok.length):null,
    tcpFailurePercent:Math.round((3-ok.length)*100/3)};
}

// Native errors may contain complete configuration dumps. Only retain known error lines.
function cleanLine(line,secret){
  const text=line.replace(/\x1b\[[0-9;]*m/g,'').trim();
  if(!text||/secret|token|password|authorization|private.key|bearer|pairing|-----|cipher|[A-Za-z0-9+/=_-]{40,}/i.test(text))return '';
  if(!/error|fail|denied|privilege|wintun|packet\.dll|bind|timeout|unreachable|conflict|panic|os error/i.test(text))return '';
  return (secret?text.replaceAll(secret,'[已隐藏]'):text).slice(0,512);
}
export async function availablePort(port, host = '127.0.0.1') {
  const server = net.createServer();
  await new Promise((resolve, reject) => {
    server.once('error', ({code}) => {
      let message = `端口 ${port} 暂时无法监听`;
      if (code === 'EADDRINUSE') message = `端口 ${port} 已被占用，请等待释放或修改端口`;
      if (code === 'EACCES' || code === 'EPERM') message = `端口 ${port} 监听权限不足，请检查系统保留端口或更换端口`;
      reject(Object.assign(Error(message), {code}));
    });
    server.listen(port, host, resolve);
  });
  await new Promise(resolve => server.close(resolve));
}
function publicPathRow(row, previous) {
  const route = row?.route || '未知';
  const transport = row?.transport || '';
  const latencyMs = Number.isFinite(row?.latencyMs) ? row.latencyMs : null;
  const lossRate = Number.isFinite(row?.lossRate) ? row.lossRate : null;
  if (previous && previous.route === route && previous.transport === transport
      && previous.latencyMs === latencyMs && previous.lossRate === lossRate) return previous;
  return { route, transport, latencyMs, lossRate };
}
export class EasyTierManager {
  #paths = Object.freeze([]);
  #pathSummary = Object.freeze({ route: 'unknown', paths: Object.freeze([]) });
  #pathRevision = 0;
  constructor(binDir, { dataDir = binDir, spawnChild = spawn, runCommand = run, checkSubnet = assertNoSubnetConflict, decrypt = value => dpapi(value, true), checkPort = availablePort } = {}) {
    Object.assign(this, { binDir, dataDir, spawnChild, runCommand, checkSubnet, decrypt, checkPort });
    this.child = null; this.state = '未启动'; this.lastExit = null; this.lastError = ''; this.stderr = '';
  }
  get paths() { return this.#paths; }
  get pathSummary() { return this.#pathSummary; }
  get pathRevision() { return this.#pathRevision; }
  #replacePaths(paths = []) {
    // status() shares these rows; changes must always advance the revision.
    let direct = false, relay = false;
    for (const row of paths) {
      Object.freeze(row);
      if (row?.route === '直连') direct = true;
      else if (row?.route === '中继') relay = true;
    }
    this.#paths = Object.freeze(paths);
    const route = direct && relay ? 'mixed' : direct ? 'direct' : relay ? 'relay' : 'unknown';
    const count = Math.min(paths.length, 8);
    const prior = this.#pathSummary.paths;
    let visible = prior.length === count ? prior : new Array(count);
    for (let i = 0; i < count; i++) {
      const next = i in paths ? publicPathRow(paths[i], prior[i]) : undefined;
      if (next === visible[i]) continue;
      if (visible === prior) visible = prior.slice();
      if (next) visible[i] = next;
      else delete visible[i];
    }
    if (visible !== prior || route !== this.#pathSummary.route) {
      for (const row of visible) Object.freeze(row);
      this.#pathSummary = Object.freeze({ route, paths: Object.freeze(visible) });
    }
    this.#pathRevision++;
  }
  status() {
    return {
      owned: !!this.child, pid: this.child?.pid, state: this.state, version: '2.6.4',
      rpcLoopbackOnly: true, lastExit: this.lastExit || null, lastError: this.lastError || '', admin:this.admin,
      paths:this.paths, probes:this.probes||[],connectedPeers:this.connectedPeers??null,
    };
  }
  diagnostics() {
    return { ...this.status(), stderr: this.stderr.slice(-8192),environment:`${process.platform} ${release()} ${process.arch} ${process.version}` };
  }
  async start(config,options) {
    try{return await this.launch(config,options);}
    catch(error){
      if(!this.child){this.state='启动失败';this.lastError=error.message;}
      throw error;
    }
  }
  async launch(config,{gatewayAlreadyListening=false}={}) {
    const signature = JSON.stringify({ easytier: config.easytier, secretCipher: config.secretCipher });
    if (this.child) {
      if (signature !== this.signature) throw Error('内置组网参数已变更，请先停止连接，再应用并启动');
      return this.status();
    }
    const core = join(this.binDir, 'easytier-core.exe');
    for(const file of ['easytier-core.exe','Packet.dll','wintun.dll']){
      await access(join(this.binDir,file)).catch(()=>{throw Error(`缺少 ${file}，请运行完整插件安装器`);});
    }
    await mkdir(this.dataDir, { recursive: true, mode: 0o700 });
    this.checkSubnet(config.easytier.cidr);
    await this.checkPort(config.easytier.rpcPort);
    await this.checkPort(config.easytier.listenPort, '0.0.0.0');
    if(config.port&&!gatewayAlreadyListening)await this.checkPort(config.port,'0.0.0.0');
    if(process.platform==='win32'){
      this.admin=await this.runCommand('powershell.exe',['-NoProfile','-NonInteractive','-Command',
        '[Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)'],
        {windowsHide:true,timeout:5000}).then(({stdout})=>stdout.trim()==='True',()=>null);
    }
    const secret = config.secretCipher ? await this.decrypt(config.secretCipher) : '';
    const et = config.easytier;
    const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith('ET_')));
    // Pass all peers to the native failover engine, keeping the secret off argv.
    const child = this.spawnChild(core, ['--instance-name', 'codex-lan-desktop', '--hostname', 'codex-lan-desktop', '--network-name', et.name,
      '--ipv4', et.cidr, '--dev-name', et.devName, '--listeners', `tcp://0.0.0.0:${et.listenPort}`,
      '--rpc-portal', `127.0.0.1:${et.rpcPort}`, '--peers', ...et.peers, '--console-log-level', 'error', '--file-log-level', 'off'],
      { windowsHide: true, cwd: this.dataDir, env: { ...env, ET_NETWORK_SECRET: secret }, stdio: ['ignore', 'ignore', 'pipe'] });
    this.child = child; this.signature = signature; this.state = '启动中'; this.rpcPort = et.rpcPort; this.lastExit = null;
    this.lastError = '';
    this.stderr = '';this.#replacePaths();this.probes=[];this.connectedPeers=null;
    this.peers=et.peers;
    this.probeNodes();
    let pending='',overflow=false;
    const capture=value=>{
      for(const part of String(value).split(/(?<=\n)/)){
        if(!overflow)pending+=part;
        if(pending.length>4096)overflow=true;
        if(!part.endsWith('\n'))continue;
        const line=overflow?'':cleanLine(pending,secret);
        if(line)this.stderr=(this.stderr+line+'\n').slice(-8192);
        pending='';overflow=false;
      }
    };
    const persist=()=>writeFile(join(this.dataDir,'easytier-last-error.log'),JSON.stringify({
      at:new Date().toISOString(),lastExit:this.lastExit,lastError:this.lastError,stderr:this.stderr
    }),{mode:0o600}).catch(()=>{});
    child.stderr?.setEncoding?.('utf8');
    child.stderr?.on?.('data', value => {
      if(this.child===child)capture(value);
    });
    child.on('error', error => {
      if (this.child === child) {
        this.child = null;
        this.#replacePaths();
        this.lastError = normalizeEasyTierError(cleanLine(error?.message||'',secret) || '无法启动 EasyTier 进程');
        this.state = '启动失败';
        void persist();
      }
    });
    child.on('close', (code, signal) => {
      if (this.child !== child) return;
      capture('\n');
      this.child = null;
      this.#replacePaths();
      this.lastExit = { code: Number.isInteger(code) ? code : null, signal: typeof signal === 'string' ? signal : null };
      this.lastError = normalizeEasyTierError(this.stderr || (code === 0 ? '' : `EasyTier 进程退出，代码 ${code ?? signal ?? '未知'}`));
      this.state = code === 0 ? '已退出' : '启动失败';
      void persist();
    });
    return this.status();
  }
  probeNodes(){
    const owner=this.child;
    this.lastProbe=Date.now();
    void Promise.all(this.peers.map(peer=>probePeer(peer))).then(results=>{
      if(this.child===owner)this.probes=results;
    }).catch(()=>{});
  }
  async refreshPaths(){
    const owner=this.child;
    if(!owner)return;
    if(this.peers&&Date.now()-this.lastProbe>=120000)this.probeNodes();
    const query=async (...command)=>{
      const {stdout}=await this.runCommand(join(this.binDir,'easytier-cli.exe'),['-p',`127.0.0.1:${this.rpcPort}`,'--output','json',...command],{windowsHide:true,timeout:5000,maxBuffer:1048576});
      return JSON.parse(stdout);
    };
    const [peers,connectors]=await Promise.all([
      query('peer').catch(()=>null),query('connector','list').catch(()=>null)
    ]);
    if(owner!==this.child)return;
    // The core keeps all configured connectors alive in parallel. Never expose unconfigured RPC URLs.
    this.connectedPeers=Array.isArray(connectors)?(this.peers||[]).filter(peer=>
      connectors.some(row=>row?.status===0&&(row.url?.url===peer||row.url===peer))
    ):null;
    try{
      if(!Array.isArray(peers)){this.#replacePaths();return;}
      this.#replacePaths(peers.filter(row=>row.cost!=='Local').slice(0,32).map(row=>({
        ipv4:String(row.ipv4||'').replace(/[^0-9./]/g,'').slice(0,20),
        route:/relay/i.test(row.cost)?'中继':/p2p/i.test(row.cost)?'直连':'未知',
        transport:String(row.tunnel_proto||'').match(/^(?:tcp|udp|quic|wg|ws|wss|icmp)$/i)?.[0]||'',
        latencyMs:parseFloat(row.lat_ms)||null,lossRate:Number.isFinite(parseFloat(row.loss_rate))?parseFloat(row.loss_rate):null
      })));
    }catch{if(this.child===owner)this.#replacePaths();}
  }
  async node() {
    if (!this.child) return null;
    try {
      const { stdout } = await this.runCommand(join(this.binDir, 'easytier-cli.exe'), ['-p', `127.0.0.1:${this.rpcPort}`, '--output', 'json', 'node'], { windowsHide: true, timeout: 5000, maxBuffer: 1024 * 1024 });
      const value = JSON.parse(stdout);
      // Explicit whitelist only; never forward network identity or complete RPC.
      return { virtualIpv4: value.virtual_ipv4??value.ipv4, peerId: value.peer_id };
    } catch { return null; }
  }
  async stop() {
    const child = this.child; if (!child) return;
    this.child = null; this.state = '已暂停';this.#replacePaths();this.connectedPeers=null;this.probes=[];
    // Only the exact ChildProcess created above is eligible for termination.
    await new Promise(resolve => { const timer = setTimeout(resolve, 5000); child.once('exit', () => { clearTimeout(timer); resolve(); }); child.kill(); });
  }
}
function normalizeEasyTierError(value) {
  const text = String(value || '').replace(/\x1b\[[0-9;]*m/g, '').replace(/\s+/g, ' ').trim();
  if (!text) return '';
  if (/access is denied|permission denied|administrator|privilege/i.test(text)) return 'EasyTier 无法创建虚拟网卡，请点击“请求管理员启动”并确认 UAC 权限';
  if (/address already in use|bind|10048/i.test(text)) return 'EasyTier 端口已被占用，请修改组网监听端口或管理端口';
  if (/wintun|packet\.dll|dll|module/i.test(text)) return 'EasyTier 原生网卡组件加载失败，请重新安装完整插件包';
  if (/cidr|subnet|network.*conflict|route/i.test(text)) return 'EasyTier 虚拟子网或路由参数冲突，请更换虚拟 IPv4 网段';
  if (/peer|connect|timeout|unreachable|dns/i.test(text)) return 'EasyTier 节点暂时不可达，请检查节点地址或网络连接';
  return text.slice(0, 480);
}
