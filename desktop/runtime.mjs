import { randomBytes, randomUUID, X509Certificate } from 'node:crypto';
import { spawn } from 'node:child_process';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { mkdir, readFile, appendFile } from 'node:fs/promises';
import { DesktopBridge } from '../server/desktop-bridge.mjs';
import { HistoryReader } from '../server/history-reader.mjs';
import { ChatCreator } from '../server/chat-creator.mjs';
import { createGateway } from '../server/gateway.mjs';
import { atomicJson, readJson, addresses } from './config.mjs';
import { desktopVersion } from './version.mjs';
import { startLanDiscovery } from '../server/lan-access.mjs';
import { UploadStore } from '../server/upload-store.mjs';
import { startLiveSync } from './live-sync.mjs';
const here = dirname(fileURLToPath(import.meta.url));
async function createCertificate(input) {
  return new Promise((resolve, reject) => {
    const windowsPowerShell = join(process.env.SystemRoot || 'C:/Windows', 'System32/WindowsPowerShell/v1.0');
    const child = spawn(join(windowsPowerShell, 'powershell.exe'), ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', join(here, 'create-certificate.ps1')],
      { windowsHide: true, env: { ...process.env, PSModulePath: join(windowsPowerShell, 'Modules') }, stdio: ['pipe', 'ignore', 'pipe'] });
    let stage = ''; child.stderr.on('data', bytes => { const match = /CERTIFICATE_ERROR:([a-z-]+):([a-zA-Z0-9_.,:-]+)/.exec(bytes.toString()); if (match) stage = match[1] + ':' + match[2]; });
    child.stdin.on('error', () => {});
    const timer = setTimeout(() => { child.kill(); reject(Error('证书生成超时')); }, 30000);
    child.on('error', () => { clearTimeout(timer); reject(Error('无法启动 Windows 证书工具')); });
    child.on('exit', code => { clearTimeout(timer); code === 0 ? resolve() : reject(Error('Windows 证书生成失败' + (stage ? '（' + stage + '）' : ''))); });
    child.stdin.end(JSON.stringify(input));
  });
}
export class GatewayRuntime {
  constructor(root) { this.root = root; this.active = null; this.connectionPathProvider = () => ({}); }
  async prepareIdentity() {
    const secrets = join(this.root, 'secrets'); await mkdir(secrets, { recursive: true, mode: 0o700 });
    const identityPath = join(secrets, 'gateway-identity.local.json');
    let identity = await readJson(identityPath, null);
    const pfx = join(secrets, 'gateway.p12'), certificate = join(secrets, 'gateway.crt');
    if (!identity) {
      // Do not silently replace a partial pre-existing identity.
      if (await readFile(pfx).then(() => true, () => false)) throw Error('证书存在但身份配置缺失，请先修复数据目录');
      identity = { deviceId: randomUUID(), password: randomBytes(32).toString('hex') };
      await createCertificate({ pfx, certificate, password: identity.password }); await atomicJson(identityPath, identity);
    }
    const cert = new X509Certificate(await readFile(certificate));
    this.identity = { ...identity, fingerprint: cert.fingerprint256.replaceAll(':', '').toLowerCase() };
    this.tls = { pfx: await readFile(pfx), passphrase: identity.password };
  }
  async candidate(config) {
    if (!addresses().some(row => row.address === config.host)) throw Error('远控 IP 尚未出现在本机网卡；请先连接组网或调整地址');
    const devicesPath = join(this.root, 'secrets', 'devices.local.json');
    const devices = await readJson(devicesPath, []);
    const historyReader = config.codexBinary ? new HistoryReader(config.codexBinary) : undefined;
    const bridge = new DesktopBridge(config.threads, { historyReader,backgroundHistoryReader:config.codexBinary?new HistoryReader(config.codexBinary):undefined, allowSelectedChats: config.allowSelectedChats,chatCreator:config.codexBinary?new ChatCreator(config.codexBinary):undefined, providerCachePath: join(this.root, 'token-providers.local.json') });
    const connectionAddresses={ primary:`https://${config.host}:${config.port}`, ...(config.lanHost ? {lan:`https://${config.lanHost}:${config.port}`} : {}) };
    const lanHost = config.lanHost || (config.mode === 'existing' ? config.host : '');
    const directHosts=[lanHost,...(config.overlayNoPair?[config.host,config.natHost]:[])].filter(Boolean);
    const uploadStore=new UploadStore(join(this.root,'uploads'));await uploadStore.ready;
    const gateway = createGateway({ tls: this.tls, bridge, uploadStore, desktopVersion, deviceId: this.identity.deviceId, deviceName: config.name, connectionAddresses,
      networkPathProvider: () => this.connectionPathProvider?.() || {},
      lanNoPair: config.lanNoPair, lanHost, directHosts, devices, saveDevices: value => atomicJson(devicesPath, value) });
    const servers=[gateway.server];
    this.uploadFailures ??= [];
    gateway.server.on('uploadFailure', event => {
      this.uploadFailures.push(event);
      if(this.uploadFailures.length>30)this.uploadFailures.shift();
    });
    gateway.server.on('controlAction', event => { void appendFile(join(this.root, 'actions.local.jsonl'), JSON.stringify(event) + '\n', { mode: 0o600 }).catch(() => {}); });
    try {
      await new Promise((resolve, reject) => { gateway.server.once('error', reject); gateway.server.listen(config.port, config.host, resolve); });
      if(config.mode !== 'bundled' && config.lanHost && config.lanHost!==config.host){const lan=gateway.createListener();servers.push(lan);await new Promise((resolve,reject)=>{lan.once('error',reject);lan.listen(config.port,config.lanHost,resolve);});}
    } catch { bridge.close(); for(const server of servers){server.closeAllConnections();server.close();} throw Error('无法监听远控地址，请检查端口占用和网卡状态'); }
    let discovery = null, discoveryError = '';
    if (config.lanNoPair && lanHost) {
      try { discovery = await startLanDiscovery({ host:lanHost, hosts:directHosts, port:config.port, fingerprint:this.identity.fingerprint, deviceId:this.identity.deviceId, deviceName:config.name }); }
      catch { discoveryError = '局域网发现端口不可用，可手动输入电脑地址直连'; }
    }
    const active = { config, gateway, bridge, servers, discovery, discoveryError };
    const optionalHosts = [];
    if (config.mode === 'bundled' && config.lanHost && config.lanHost !== config.host) optionalHosts.push('lanHost');
    if (config.natHost && ![config.host,config.lanHost].includes(config.natHost)) optionalHosts.push('natHost');
    if (optionalHosts.length) {
      const syncListener = key => {
        const available = addresses().some(row => row.address === config[key] &&
          (key !== 'natHost' || /natpierce|皎月/i.test(row.name)));
        if (!available && active[key]) {
          active[key].closeAllConnections();
          active[key].close();
          active[key] = null;
        }
        if (!available || active[key]) return;
        const listener = gateway.createListener();
        active[key] = listener;
        listener.on('error', () => {
          if (active[key] === listener) active[key] = null;
          listener.close();
        });
        listener.listen(config.port, config[key]);
      };
      const syncListeners = () => optionalHosts.forEach(syncListener);
      syncListeners();
      active.timer = setInterval(syncListeners, 5000);
      active.timer.unref();
    }
    const sync = await readJson(join(this.root, 'live-sync.local.json'), null);
    if (sync?.enabled === true) active.sync = startLiveSync(active, this.tls);
    void bridge.connect();
    return active;
  }
  async start(config) {
    if (!this.identity) await this.prepareIdentity();
    const prior = this.active;
    if (prior && JSON.stringify(prior.config) === JSON.stringify(config)) return this.status();
    if (prior && prior.config.port === config.port) {
      await this.stop();
      try { this.active = await this.candidate(config); }
      catch (error) { this.active = await this.candidate(prior.config).catch(() => null); throw error; }
    } else {
      const next = await this.candidate(config); await this.stop(); this.active = next;
    }
    return this.status();
  }
  status() {
    const active = this.active;
    return { running: !!active, mode: active?.config.mode || null, address: active ? `https://${active.config.host}:${active.config.port}` : null,
      lanAddress: active?.config.lanHost ? `https://${active.config.lanHost}:${active.config.port}` : null,
      listeners: active ? [...active.servers, active.natHost, active.lanHost].filter(server => server?.listening).map(server => server.address().address) : [],
      maxConnections: active?.gateway?.server?.maxConnections,
      obsidian:active?.sync?.status?.(),
      fingerprint: this.identity?.fingerprint, deviceId: this.identity?.deviceId,
      lanNoPair: active?.config.lanNoPair === true, overlayNoPair: active?.config.overlayNoPair === true, discovery: !!active?.discovery, discoveryError: active?.discoveryError || '',
      chats: active?.bridge.snapshot().map(row => ({
        id: row.id, name: row.name, ready: row.ready, writable: row.writable,
        liveSyncStatus: row.liveSyncStatus, liveSyncStage: row.liveSyncStage,
        liveSyncAttempts: row.liveSyncAttempts,
        ...(row.liveSyncWaitMs !== undefined ? { liveSyncWaitMs: row.liveSyncWaitMs } : {}),
      })) || [],
      devices: active?.gateway.listDevices() || [] };
  }
  pairing(rotate = false) {
    if (!this.active) throw Error('请先启动手机连接服务');
    const gateway = this.active.gateway; if (rotate) gateway.rotatePairing();
    return { address: this.status().address, fingerprint: this.identity.fingerprint, code: gateway.pairingCode, expiresAt: new Date(gateway.pairingUntil).toISOString() };
  }
  async stop() {
    const active = this.active; if (!active) return;
    this.active = null; active.bridge.close(); if(active.discovery) active.discovery.close();
    clearInterval(active.timer);
    active.sync?.close();
    if (active.natHost) active.servers.push(active.natHost);
    if (active.lanHost) active.servers.push(active.lanHost);
    await Promise.all(active.servers.map(server=>{server.closeAllConnections();return new Promise(resolve=>server.close(resolve));}));
  }
}
