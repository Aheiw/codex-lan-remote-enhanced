import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { mkdtemp, writeFile, readFile, rm, utimes } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import http from 'node:http';
import { buildNetworkPathSnapshot, createManager, createNetworkPathProvider, networkPathSnapshot } from '../desktop/manager.mjs';
import { ConfigStore, validateConfig, assertNoSubnetConflict, dpapi, addresses, run } from '../desktop/config.mjs';
import { EasyTierManager, availablePort } from '../desktop/easytier.mjs';
const assets = new URL('../desktop/web/', import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1');

test('login reuses a private folder even without PowerShell module discovery', {skip:process.platform !== 'win32'}, async t => {
  const dir = await mkdtemp(join(tmpdir(), 'lan [private] '));
  t.after(() => rm(dir, {recursive:true, force:true}));
  const env = {...process.env, PSModulePath:dir, TEST_FOLDER:dir};
  const prepare = `
    $ErrorActionPreference = 'Stop'
    $acl = [IO.Directory]::GetAccessControl($env:TEST_FOLDER)
    $acl.SetAccessRuleProtection($true, $false)
    $user = [Security.Principal.WindowsIdentity]::GetCurrent().User
    foreach ($sid in @($user, [Security.Principal.SecurityIdentifier]::new('S-1-5-18'))) {
      $acl.SetAccessRule([Security.AccessControl.FileSystemAccessRule]::new(
        $sid, 'FullControl', 'ContainerInherit, ObjectInherit', 'None', 'Allow'))
    }
    [IO.Directory]::SetAccessControl($env:TEST_FOLDER, $acl)
  `;
  await run('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', prepare], {env, windowsHide:true});
  const config = new URL('../desktop/config.mjs', import.meta.url);
  const verify = `import {protectDirectory} from '${config.href}'; await protectDirectory(process.env.TEST_FOLDER);`;
  await run(process.execPath, ['--input-type=module', '-e', verify], {env, windowsHide:true});
});

test('network path snapshot reads EasyTier status once and preserves direct path fields', () => {
  const runtime = { active: { config: { mode: 'bundled' } } };
  const status = { paths: [
    { route: '直连', transport: 'tcp', latencyMs: 4, lossRate: 0 },
    { route: '中继', transport: 'udp', latencyMs: 9, lossRate: 1.5 },
  ] };
  let calls = 0;
  const easytier = { status: () => { calls++; return status; } };
  const value = networkPathSnapshot(runtime, easytier);
  assert.equal(calls, 1);
  assert.equal(value.mode, 'easytier');
  assert.equal(value.route, 'mixed');
  assert.equal(value.label, '直连/中转候选');
  assert.deepEqual(value.paths, status.paths);
  const empty = buildNetworkPathSnapshot('lan', { paths: [] });
  assert.equal(empty.mode, 'lan');
  assert.equal(empty.route, 'unknown');
  assert.equal(empty.label, '路径确认中');
  assert.deepEqual(empty.paths, []);
  assert.equal(buildNetworkPathSnapshot('bundled', { paths: [{ route: '直连' }] }).route, 'direct');
  assert.equal(buildNetworkPathSnapshot('bundled', { paths: [{ route: '中继' }] }).route, 'relay');
});

test('network path provider reuses only the current revision and mode, with a fresh timestamp', t => {
  t.mock.timers.enable({ apis: ['Date'], now: 1000 });
  const runtime = { active: { config: { mode: 'bundled' } } };
  let calls = 0;
  const paths = Array.from({ length: 9 }, (_, i) => ({
    route: i === 8 ? '中继' : '直连', transport: 'tcp', latencyMs: 4, lossRate: 0, ipv4: '192.0.2.1',
  }));
  const easytier = { pathRevision: 0, status: () => { calls++; return { paths }; } };
  const read = createNetworkPathProvider(runtime, easytier);
  const first = read();
  assert.equal(first.paths.length, 8);
  assert.deepEqual(first.paths[0], { route: '直连', transport: 'tcp', latencyMs: 4, lossRate: 0 });
  assert.throws(() => { first.paths[0].latencyMs = 99; }, TypeError);
  assert.throws(() => first.paths.pop(), TypeError);
  first.route = 'changed by caller';
  t.mock.timers.tick(1000);
  const next = read();
  assert.equal(calls, 1);
  assert.equal(next.route, 'mixed');
  assert.equal(next.paths, first.paths);
  assert.equal(Date.parse(first.updatedAt), 1000);
  assert.equal(Date.parse(next.updatedAt), 2000);
  easytier.pathRevision++;
  assert.equal(read().paths, next.paths);
  assert.equal(calls, 2);

  for (const change of [{ latencyMs: 7 }, { lossRate: 1.5 }, { transport: 'udp' }, { route: '中继' }]) {
    Object.assign(paths[0], change);
    easytier.pathRevision++;
    const current = read();
    assert.deepEqual(current, buildNetworkPathSnapshot('bundled', { paths }));
    assert.equal(read().paths, current.paths);
  }
  assert.equal(calls, 6);
  assert.equal(first.paths[0].latencyMs, 4);
  runtime.active.config.mode = 'existing';
  assert.equal(read().mode, 'lan');
  runtime.active.config.mode = 'bundled';
  assert.equal(read().mode, 'easytier');
  assert.equal(calls, 8);
  paths.length = 0;
  easytier.pathRevision++;
  assert.equal(read().route, 'unknown');
  assert.deepEqual(read().paths, []);
  assert.equal(calls, 9);
});

test('only the current fast path can retain its timestamp across unchanged reads', t => {
  t.mock.timers.enable({ apis: ['Date'], now: 1000 });
  const runtime = { active: { config: { mode: 'bundled' } } };
  const paths = [{ route: '直连', latencyMs: 4, lossRate: 0 }];
  const easytier = { pathRevision: 1, status: () => ({ paths }) };
  const read = createNetworkPathProvider(runtime, easytier);
  const initial = read(null);
  assert.ok(Object.isFrozen(initial));
  t.mock.timers.tick(1000);
  assert.equal(Date.parse(read().updatedAt), 2000);
  assert.equal(read(initial), initial);
  easytier.pathRevision++;
  assert.equal(read(initial), initial);
  assert.equal(Date.parse(initial.updatedAt), 1000);

  const newAddress = read(null);
  assert.equal(Date.parse(newAddress.updatedAt), 2000);
  assert.equal(read(newAddress), newAddress);
  assert.notEqual(read(initial), initial);
  const current = read(null);
  paths[0].lossRate = 1;
  easytier.pathRevision++;
  t.mock.timers.tick(1000);
  const changed = read(current);
  assert.equal(changed.paths[0].lossRate, 1);
  assert.equal(Date.parse(changed.updatedAt), 3000);
  assert.equal(current.paths[0].lossRate, 0);
  runtime.active.config.mode = 'existing';
  assert.equal(read(changed).mode, 'lan');
});

test('path refresh compares public values, preserves unchanged rows and still checks hidden routes', () => {
  const paths = Array.from({ length: 9 }, () => ({ route: '直连', transport: 'tcp', latencyMs: NaN }));
  const easytier = { pathRevision: 0, status: () => ({ paths }) };
  const read = createNetworkPathProvider({}, easytier);
  const first = read(null);
  paths[0].latencyMs = Infinity;
  paths[1].ipv4 = '192.0.2.1';
  paths[8].transport = 'udp';
  easytier.pathRevision++;
  assert.equal(read(first), first);
  paths[8].route = '中继';
  easytier.pathRevision++;
  const mixed = read(first);
  assert.equal(mixed.route, 'mixed');
  assert.equal(mixed.paths, first.paths);
  paths[3].latencyMs = 10;
  easytier.pathRevision++;
  const changed = read(mixed);
  assert.notEqual(changed.paths, mixed.paths);
  assert.equal(changed.paths[3].latencyMs, 10);
  assert.equal(mixed.paths[3].latencyMs, null);
  assert.equal(changed.paths[2], mixed.paths[2]);
  assert.equal(changed.paths[4], mixed.paths[4]);
  paths.length = 4;
  easytier.pathRevision++;
  const shorter = read(changed);
  assert.equal(shorter.route, 'direct');
  assert.deepEqual(shorter.paths, changed.paths.slice(0, 4));
  delete paths[2];
  easytier.pathRevision++;
  const sparse = read(shorter);
  assert.equal(2 in sparse.paths, false);
  assert.equal(2 in shorter.paths, true);
  paths[2] = null;
  easytier.pathRevision++;
  assert.deepEqual(read(sparse).paths[2], { route: '未知', transport: '', latencyMs: null, lossRate: null });
});

test('network path provider reads unversioned sources directly on every call', () => {
  const paths = [{ route: '直连', latencyMs: 4 }];
  const read = createNetworkPathProvider({}, { status: () => ({ paths }) });
  const first = read(null);
  assert.equal(first.paths[0].latencyMs, 4);
  paths[0].latencyMs = 9;
  assert.equal(read(first).paths[0].latencyMs, 9);
  assert.equal(read().paths[0].latencyMs, 9);
});

test('managed path revisions follow refresh, failed queries, stop and child exits', async () => {
  const root = await mkdtemp(join(tmpdir(), 'codex-lan-paths-'));
  for (const file of ['Packet.dll', 'easytier-core.exe', 'wintun.dll']) await writeFile(join(root, file), 'test');
  let peers = [{ cost: 'p2p', tunnel_proto: 'tcp', lat_ms: 4, loss_rate: 0 }];
  const easytier = new EasyTierManager(root, {
    checkSubnet: () => {}, checkPort: async () => {},
    spawnChild: () => {
      const child = new EventEmitter();
      child.kill = () => child.emit('exit', 0);
      return child;
    },
    runCommand: async (_, args) => ({ stdout: args.includes('peer') ? JSON.stringify(peers) : '[]' }),
  });
  const config = { easytier: { peers: [], listenPort: 11011, rpcPort: 15899 } };
  const read = createNetworkPathProvider({ active: { config: { mode: 'bundled' } } }, easytier);
  const initialRevision = easytier.pathRevision;
  await easytier.start(config);
  assert.notEqual(easytier.pathRevision, initialRevision);
  assert.deepEqual(read().paths, []);
  await easytier.refreshPaths();
  assert.equal(read().paths[0].latencyMs, 4);
  assert.equal(easytier.pathSummary.route, 'direct');
  assert.equal(easytier.pathSummary.paths.length, 1);
  assert.throws(() => { easytier.status().paths[0].latencyMs = 99; }, TypeError);
  peers[0].lat_ms = 8;
  await easytier.refreshPaths();
  assert.equal(read().paths[0].latencyMs, 8);
  peers = null;
  await easytier.refreshPaths();
  assert.deepEqual(read().paths, []);
  peers = [{ cost: 'relay', loss_rate: 2 }];
  await easytier.refreshPaths();
  assert.equal(read().route, 'relay');
  const pending = easytier.refreshPaths();
  await easytier.stop();
  await pending;
  assert.deepEqual(read().paths, []);
  for (const event of ['close', 'error']) {
    await easytier.start(config);
    await easytier.refreshPaths();
    assert.equal(read().paths[0].lossRate, 2);
    easytier.child.emit(event, event === 'close' ? 1 : Error('fixture failure'));
    assert.deepEqual(read().paths, []);
  }
});

test('native connector fallback keeps the surviving node, hides foreign URLs and distinguishes relay paths',async()=>{
  const peers=['tcp://one.invalid:11010','tcp://two.invalid:11010'];
  let failed=false;
  const manager=new EasyTierManager('.',{
    runCommand:async(_,args)=>({stdout:JSON.stringify(args.includes('connector')?
      [...peers,'tcp://unexpected.invalid'].map((url,i)=>({url:{url},status:failed&&i===0?1:0})):
      [{cost:'Local'},{cost:'p2p',tunnel_proto:'tcp'},{cost:'Relay(2)',ipv4:'192.168.101.2',loss_rate:'1.5%'}])})
  });
  Object.assign(manager,{child:{},peers,lastProbe:Date.now()});
  await manager.refreshPaths();
  assert.deepEqual(manager.status().connectedPeers,peers);
  failed=true;
  await manager.refreshPaths();
  assert.deepEqual(manager.status().connectedPeers,[peers[1]]);
  assert.deepEqual(manager.paths.map(p=>p.route),['直连','中继']);
  assert.equal(manager.paths[1].lossRate,1.5);
  assert.doesNotMatch(JSON.stringify(manager.diagnostics()),/unexpected/);
});

test('adapter recovery tolerates brief loss, then restarts only the managed connection',async t=>{
  const host=addresses().find(r=>!/\.(0|255)$/.test(r.address))?.address;
  if(!host)return t.skip('No IPv4 interface');
  const root=await mkdtemp(join(tmpdir(),'adapter-'));
  const config={mode:'bundled',host,port:9443,allowSelectedChats:true,autoStart:true,
    easytier:{name:'fixture',cidr:host+'/24',peers:['tcp://example.invalid:11010'],listenPort:11011,rpcPort:15899}};
  const calls=[];
  const easytier={child:{},status:()=>({}),stop:async()=>{calls.push('stop');easytier.child=null;},
    start:async()=>{calls.push('start');easytier.child={};}};
  const runtime={active:{config},status:()=>({running:!!runtime.active}),stop:async()=>{runtime.active=null;},
    start:async config=>{runtime.active={config};}};
  const store={load:async()=>config,public:async()=>config};
  const manager=await createManager({root,port:0,assets,runtime,easytier,store});
  t.after(()=>manager.close());
  await manager.checkAdapter(()=>[],100);
  await manager.checkAdapter(()=>[{address:host}],9000);
  await manager.checkAdapter(()=>[],11000);
  assert.deepEqual(calls,[]);
  await manager.checkAdapter(()=>[],21100);
  await new Promise(resolve=>setImmediate(resolve));
  assert.deepEqual(calls,['stop','start']);
  assert.equal((await manager.status()).recovery.state,'ready');
  easytier.child=null;
  await manager.checkAdapter(()=>[{address:host}],22000);
  await new Promise(resolve=>setImmediate(resolve));
  assert.deepEqual(calls,['stop','start','stop','start']);
});

async function recoveryFixture(t, { failCount = 2, autoStart = true, preflight } = {}) {
  const host = addresses()[0]?.address;
  if (!host) { t.skip('No IPv4 interface'); return; }
  const root = await mkdtemp(join(tmpdir(), 'codex-lan-recovery-'));
  let calls = 0, running = false;
  const saved = { mode: 'existing', host, port: 9443, allowSelectedChats: true, autoStart };
  const runtime = { status: () => ({ running }), stop: async () => { running = false; }, start: async () => {
    calls++;
    if (preflight) await preflight();
    else if (calls <= failCount) throw Error('network not ready');
    running = true;
  } };
  const easytier = { status: () => ({ owned: false }), stop: async () => {} };
  const store = { load: async () => saved, public: async () => saved, save: async input => Object.assign(saved, input) };
  const manager = await createManager({ root, assets: decodeURIComponent(assets), port: 0, runtime, easytier, store, restoreDelays: [20] });
  t.after(() => manager.close());
  const post = (path, body = {}) => fetch(new URL(path, manager.url), { method: 'POST', headers: { authorization: 'Bearer ' + manager.token, 'content-type': 'application/json' }, body: JSON.stringify(body) });
  return { manager, calls: () => calls, post };
}

test('login restore retries a late network until the gateway is listening', async t => {
  const f = await recoveryFixture(t); if (!f) return;
  await f.manager.restore();
  assert.equal((await f.manager.status()).recovery.state, 'waiting');
  const deadline = Date.now() + 2000;
  while (!(await f.manager.status()).gateway.running && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 10));
  const state = await f.manager.status();
  assert.equal(state.gateway.running, true); assert.equal(state.recovery.state, 'ready'); assert.equal(f.calls(), 3);
  await new Promise(resolve => setTimeout(resolve, 60)); assert.equal(f.calls(), 3);
});

test('login restore rechecks a busy port after its previous owner releases it', async t => {
  const owner = http.createServer();
  await new Promise(resolve => owner.listen(0, '127.0.0.1', resolve));
  t.after(() => owner.close());
  const port = owner.address().port;
  const f = await recoveryFixture(t, { preflight: () => availablePort(port) });
  if (!f) return;
  await f.manager.restore();
  const first = await f.manager.status();
  assert.equal(first.recovery.state, 'waiting');
  assert.match(first.events.at(-1).message, new RegExp(`端口 ${port} 已被占用`));
  assert.equal(owner.listening, true);
  await new Promise(resolve => owner.close(resolve));
  for (let i=0; i<100 && !(await f.manager.status()).gateway.running; i++)
    await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal((await f.manager.status()).recovery.state, 'ready');
  assert.ok(f.calls() >= 2);
});

test('login restore stops on permission errors that require user intervention', async t => {
  const f = await recoveryFixture(t, { preflight: () => { throw Error('端口监听权限不足'); } });
  if (!f) return;
  await f.manager.restore();
  const state = await f.manager.status();
  assert.equal(state.recovery.state, 'failed');
  assert.equal(state.recovery.nextRetryAt, null);
});

test('manual stop cancels a pending login retry instead of restarting the connection', async t => {
  const f = await recoveryFixture(t, { failCount: 1000 }); if (!f) return;
  await f.manager.restore(); assert.equal((await f.post('/api/stop')).status, 200);
  const calls = f.calls(); await new Promise(resolve => setTimeout(resolve, 80));
  assert.equal(f.calls(), calls); assert.equal((await f.manager.status()).gateway.running, false);
  assert.equal((await f.manager.status()).recovery.nextRetryAt, null);
});

test('saving disabled auto-start cancels pending recovery and does not start a gateway', async t => {
  const f = await recoveryFixture(t, { failCount: 1000 }); if (!f) return;
  await f.manager.restore(); assert.equal((await f.post('/api/config', { autoStart: false })).status, 200);
  const calls = f.calls(); await new Promise(resolve => setTimeout(resolve, 80)); await f.manager.restore();
  assert.equal(f.calls(), calls); assert.equal((await f.manager.status()).recovery.state, 'idle');
});

test('an opted-out login never starts the saved connection', async t => {
  const f = await recoveryFixture(t, { autoStart: false }); if (!f) return;
  await f.manager.restore(); await new Promise(resolve => setTimeout(resolve, 50)); assert.equal(f.calls(), 0);
});

test('saving auto-start synchronizes only the explicitly configured manager integration', async t => {
  const root=await mkdtemp(join(tmpdir(),'codex-lan-auto-save-'));let saved=null;const calls=[];
  const runtime={status:()=>({running:false}),stop:async()=>{}};
  const easytier={status:()=>({owned:false}),stop:async()=>{}};
  const store={load:async()=>saved,public:async()=>saved,save:async value=>{saved=value;return value;}};
  const manager=await createManager({root,assets:decodeURIComponent(assets),port:0,runtime,easytier,store,syncAutoStart:async path=>{assert.equal(path,root);calls.push(saved.autoStart);}});t.after(()=>manager.close());
  for(const autoStart of [true,false]) {
    const response=await fetch(new URL('/api/config',manager.url),{method:'POST',headers:{authorization:'Bearer '+manager.token,'content-type':'application/json'},body:JSON.stringify({autoStart})});
    assert.equal(response.status,200);
  }
  assert.deepEqual(calls,[true,false]);
});

test('automatic start failures remain visible in bounded manager events', async t => {
  const host=addresses()[0]?.address;if(!host)return;
  const root=await mkdtemp(join(tmpdir(),'codex-lan-start-error-')),saved={mode:'existing',host,port:9443,allowSelectedChats:true};
  const runtime={status:()=>({running:false}),stop:async()=>{},start:async()=>{throw Error('fixture startup failure');}};
  const easytier={status:()=>({owned:false}),stop:async()=>{}};
  const manager=await createManager({root,assets:decodeURIComponent(assets),port:0,runtime,easytier,store:{load:async()=>saved,public:async()=>saved}});t.after(()=>manager.close());
  await assert.rejects(manager.start(),/fixture startup failure/);assert.equal((await manager.status()).events.at(-1).message,'连接启动失败：fixture startup failure');
});

test('generate-and-apply validates mobile CIDR before changing LAN, then starts bundled ET and returns its QR', async t => {
  const host=addresses().find(row=>!row.address.endsWith('.0')&&!row.address.endsWith('.255'))?.address;if(!host)return;
  const root=await mkdtemp(join(tmpdir(),'codex-lan-pair-apply-')),store=new ConfigStore(root);
  await store.save({mode:'existing',host,port:9443,allowSelectedChats:true});let starts=0,rotations=0;
  const runtime={active:{config:{...validateConfig(await store.load()),secretCipher:undefined}},status:()=>({running:true}),stop:async()=>{},start:async config=>{starts++;runtime.active={config};},pairing:rotate=>{if(rotate)rotations++;return{address:`https://${runtime.active.config.host}:9443`,fingerprint:'a'.repeat(64),code:`test_${rotations}`,expiresAt:'2100-01-01T00:00:00Z'};}};
  const easytier={child:null,status:()=>({owned:false}),start:async()=>{easytier.child={};},stop:async()=>{easytier.child=null;}};
  const manager=await createManager({root,assets:decodeURIComponent(assets),port:0,runtime,easytier,store});t.after(()=>manager.close());
  const input={mode:'bundled',apply:true,rotate:true,phoneCidr:'invalid',config:{mode:'bundled',host,port:9443,allowSelectedChats:true,easytier:{name:'fixture',cidr:host+'/24',peers:['tcp://example.invalid:11010'],listenPort:11011,rpcPort:15899}}};
  const request=()=>fetch(new URL('/api/pairing',manager.url),{method:'POST',headers:{authorization:'Bearer '+manager.token,'content-type':'application/json'},body:JSON.stringify(input)});
  assert.equal((await request()).status,400);assert.equal(starts,0);assert.equal((await store.load()).mode,'existing');assert.equal(rotations,0);
  input.phoneCidr=host.split('.').slice(0,3).join('.')+(host.endsWith('.2')?'.3/24':'.2/24');
  const response=await request();assert.equal(response.status,200);const info=await response.json();assert.equal(info.networkMode,'easytier');assert.equal(info.easytier.cidr,input.phoneCidr);assert.equal(starts,1);assert.equal(rotations,1);
  delete input.phoneCidr;input.apply=false;delete input.config;
  const dhcp=await request();assert.equal(dhcp.status,200);assert.equal((await dhcp.json()).easytier.dhcp,true);assert.equal(starts,1);
});

test('pairing API follows the applied mode and rejects stale settings before rotating', async t => {
  const host=addresses().find(row=>!/easytier|^et_|tun|tap|vpn|wireguard|vmnet/i.test(row.name))?.address;if(!host)return;
  let saved={mode:'existing',host,port:9443,allowSelectedChats:true},rotations=0;
  const runtime={active:{config:{...validateConfig(saved),secretCipher:undefined}},status:()=>({running:true}),stop:async()=>{},pairing:rotate=>{
    if(rotate)rotations++;return{address:`https://${host}:9443`,fingerprint:'a'.repeat(64),code:`test_${rotations}`,expiresAt:'2100-01-01T00:00:00Z'};
  }};
  const store={load:async()=>saved,public:async()=>saved};
  const easytier={status:()=>({owned:false}),stop:async()=>{}};
  const root=await mkdtemp(join(tmpdir(),'codex-lan-pair-'));
  const manager=await createManager({root,assets:decodeURIComponent(assets),port:0,runtime,easytier,store});t.after(()=>manager.close());
  const request=body=>fetch(new URL('/api/pairing',manager.url),{method:'POST',headers:{authorization:'Bearer '+manager.token,'content-type':'application/json'},body:JSON.stringify(body)});
  assert.equal((await request({mode:'bundled',rotate:true})).status,400);assert.equal(rotations,0);
  const response=await request({mode:'existing',rotate:true});assert.equal(response.status,200);
  const info=await response.json();assert.equal(info.networkMode,'lan');assert.equal(info.code,'test_1');assert.equal(info.easytier,undefined);
  saved={...saved,port:9444};assert.equal((await request({mode:'existing',rotate:true})).status,400);assert.equal(rotations,1);
});

test('bundled pairing remains available while its optional LAN adapter is offline', async t => {
  const host = addresses().find(row => {
    const last = Number(row.address.split('.').at(-1));
    return last > 1 && last < 255;
  })?.address;
  if (!host) { t.skip('No usable local IPv4 address'); return; }
  const offlineLanHost = ['192.168.254.253', '172.31.254.253', '10.254.254.253']
    .find(address => !addresses().some(row => row.address === address));
  if (!offlineLanHost) { t.skip('No offline private IPv4 address available'); return; }

  const root = await mkdtemp(join(tmpdir(), 'codex-lan-offline-lan-'));
  const store = new ConfigStore(root);
  const config = {
    mode: 'bundled',
    host,
    port: 9443,
    lanHost: offlineLanHost,
    allowSelectedChats: true,
    easytier: {
      name: 'fixture-network',
      cidr: `${host}/24`,
      peers: ['tcp://example.invalid:11010'],
      listenPort: 11011,
      rpcPort: 15899,
    },
  };
  let runtimeStarts = 0;
  let easytierStarts = 0;
  const runtime = {
    active: null,
    status: () => ({ running: !!runtime.active }),
    stop: async () => { runtime.active = null; },
    start: async next => { runtimeStarts++; runtime.active = { config: next }; },
    pairing: () => ({
      address: `https://${host}:9443`,
      fingerprint: 'a'.repeat(64),
      code: 'fixture-pairing',
      expiresAt: '2100-01-01T00:00:00.000Z',
    }),
  };
  const easytier = {
    child: null,
    status: () => ({ owned: !!easytier.child }),
    start: async () => { easytierStarts++; easytier.child = {}; },
    stop: async () => { easytier.child = null; },
  };
  const manager = await createManager({ root, assets: decodeURIComponent(assets), port: 0, runtime, easytier, store });
  t.after(() => manager.close());

  const response = await fetch(new URL('/api/pairing', manager.url), {
    method: 'POST',
    headers: { authorization: 'Bearer ' + manager.token, 'content-type': 'application/json' },
    body: JSON.stringify({ mode: 'bundled', apply: true, config }),
  });
  assert.equal(response.status, 200);
  const pairing = await response.json();
  assert.equal(pairing.networkMode, 'easytier');
  assert.equal(pairing.easytier.dhcp, true);
  assert.equal(runtimeStarts, 1);
  assert.equal(easytierStarts, 1);
  assert.equal((await store.load()).lanHost, offlineLanHost);
});

test('manager reports fresh Note Guard activity separately from mobile checkpoints and drops unknown fields',async t=>{
  const root=await mkdtemp(join(tmpdir(),'lan-guard-report-'));
  const path=join(root,'obsidian-'+'a'.repeat(64)+'.local.json.status');
  const lastTransfer=new Date().toISOString();
  await writeFile(path,JSON.stringify({version:'0.2.0',processId:process.pid,watching:true,localRoute:true,
    writeError:false,lastTransfer,unknown:'private-data'}));
  const runtime={status:()=>({running:true,obsidian:{lastCheckpoint:null}}),stop:async()=>{}};
  const easytier={status:()=>({}),stop:async()=>{}};
  const manager=await createManager({root,port:0,runtime,easytier});
  t.after(async()=>{await manager.close();await rm(root,{recursive:true,force:true});});
  const report=await fetch(new URL('/api/diagnostics',manager.url),{headers:{authorization:'Bearer '+manager.token}});
  const data=await report.json();
  assert.deepEqual(data.noteGuards,[{version:'0.2.0',active:true,watching:true,localRoute:true,writeError:false,lastTransfer}]);
  assert.equal(data.gateway.obsidian.lastCheckpoint,null);
  assert.ok(data.startup.systemUptimeSeconds>=0);
  assert.ok(Date.parse(data.startup.startedAt)<=Date.now());
  assert.doesNotMatch(JSON.stringify(data),/private-data|a{64}/);
  await utimes(path,new Date(0),new Date(0));
  assert.equal((await manager.status()).noteGuards[0].active,false);
  await writeFile(path,'{');
  assert.deepEqual((await manager.status()).noteGuards,[]);
});

test('only the local manager can confirm a service-scoped workspace grant or revoke its exact root', async t => {
  const root = await mkdtemp(join(tmpdir(),'lan-workspace-manager-'));
  t.after(() => rm(root,{recursive:true,force:true}));
  const calls = [];
  const gateway = {
    grantWorkspace(...args) { calls.push(['grant',...args]); return {id:'opaque',name:'Projects'}; },
    revokeWorkspace(...args) { calls.push(['revoke',...args]); return {revoked:true}; },
  };
  const runtime = {active:{gateway},status:()=>({running:!!runtime.active}),stop:async()=>{}};
  const easytier = {status:()=>({state:'stopped'}),stop:async()=>{}};
  const manager = await createManager({root,assets,port:0,runtime,easytier});
  t.after(()=>manager.close());
  const origin = new URL(manager.url).origin;
  const auth = {authorization:'Bearer '+manager.token};
  const post = (route,input,headers=auth) => fetch(`${origin}/api/workspace-${route}`,{
    method:'POST', headers:{...headers,'content-type':'application/json'},body:JSON.stringify(input),
  });
  const grant = {id:'phone',path:'D:\\isolated-parent\\Projects',session:'current',confirm:true};
  assert.equal((await post('grant',grant,{})).status,401);
  assert.equal((await post('grant',grant,{...auth,origin:'https://example.org'})).status,403);
  for (const invalid of [{...grant,confirm:false},{...grant,confirm:'true'},{...grant,session:undefined},{...grant,extra:1}])
    assert.equal((await post('grant',invalid)).status,400);
  assert.equal((await post('revoke',grant)).status,400);
  assert.deepEqual(calls,[]);
  assert.deepEqual(await (await post('grant',grant)).json(),{id:'opaque',name:'Projects'});
  assert.deepEqual(await (await post('revoke',{id:'phone',rootId:'opaque'})).json(),{revoked:true});
  assert.deepEqual(calls,[['grant','phone',grant.path,'current'],['revoke','phone','opaque']]);
  for (const route of ['status','diagnostics']) {
    const report = await (await fetch(`${origin}/api/${route}`,{headers:auth})).json();
    assert.equal(JSON.stringify(report).includes('isolated-parent'),false);
    assert.equal(report.events.length,2);
  }
  runtime.active = null;
  assert.equal((await post('grant',grant)).status,409);
  assert.equal(calls.length,2);
});

test('local admin rejects missing token, hostile origin, rebinding and oversized mutation', async t => {
  const root = await mkdtemp(join(tmpdir(), 'codex-lan-manager-'));
  const runtime = { status: () => ({ running: false }), stop: async () => {} };
  const easytier = { status: () => ({ state: 'stopped' }), stop: async () => {} };
  const manager = await createManager({ root, assets: decodeURIComponent(assets), port: 0, runtime, easytier }); t.after(() => manager.close());
  const origin = new URL(manager.url).origin;
  const auth = { authorization: 'Bearer ' + manager.token };
  assert.equal((await fetch(origin + '/api/status')).status, 401);
  assert.equal((await fetch(origin + '/api/diagnostics')).status,401);
  const report=await fetch(origin+'/api/diagnostics',{headers:auth});
  assert.match(report.headers.get('content-disposition'),/attachment/);
  const details=await report.json();
  assert.equal(details.gateway.running,false);
  assert.ok(!JSON.stringify(details).includes(manager.token));
  assert.equal((await fetch(origin + '/api/status', { headers: { ...auth, origin: 'https://evil.example' } })).status, 403);
  const rebinding = await new Promise((resolve, reject) => {
    const request = http.get(origin + '/api/status', { headers: { ...auth, host: 'evil.example' } }, response => { response.resume(); resolve(response.statusCode); }); request.on('error', reject);
  });
  assert.equal(rebinding, 403);
  const status = await (await fetch(origin + '/api/status', { headers: auth })).json();
  assert.equal(status.kind, 'codex-lan-manager'); assert.equal(status.config, null);
  const chatStatus = await fetch(origin + '/chat-status.js');
  assert.equal(chatStatus.status, 200); assert.match(chatStatus.headers.get('content-type'), /^text\/javascript/);
  assert.match(await chatStatus.text(), /等待桌面状态快照/);
  assert.equal((await fetch(origin + '/api/config', { method: 'POST', headers: { ...auth, 'content-type': 'application/json' }, body: JSON.stringify({ data: 'x'.repeat(66000) }) })).status, 413);
  assert.equal((await fetch(origin + '/api/anything', { method: 'POST', headers: { ...auth, 'content-type': 'application/json' }, body: '{}' })).status, 404);
  const html = await fetch(origin + '/'); assert.equal(html.status, 200); assert.ok(html.headers.get('content-security-policy').includes("script-src 'self'"));
  assert.ok(!(await html.text()).includes(manager.token));
});
test('existing network config never needs EasyTier binaries or credentials and does not persist unknown fields', async () => {
  const host = addresses()[0]?.address; if (!host) return;
  const root = await mkdtemp(join(tmpdir(), 'codex-lan-config-')); const store = new ConfigStore(root);
  await store.save({ mode: 'existing', host, port: 9443, allowSelectedChats: true, arbitrary: 'not-saved', networkSecret: '' });
  const value = await store.load(); assert.equal(value.host, host); assert.equal(value.arbitrary, undefined); assert.equal(value.networkSecret, undefined);
  assert.throws(() => validateConfig({ mode: 'existing', host: '0.0.0.0', port: 9443, allowSelectedChats: true }));
  assert.throws(() => validateConfig({ mode: 'existing', host, port: 9443, allowSelectedChats: false, threads: [] }), /聊天/);
});
test('subnet overlap and bundled port collisions fail before launching an instance', () => {
  assert.throws(() => assertNoSubnetConflict('192.168.250.2/24', [{ name: 'existing-et', cidr: '192.168.250.1/24' }]), /冲突/);
  assert.throws(() => assertNoSubnetConflict('10.2.0.2/16', [{ name: 'existing-et', cidr: '10.2.3.4/24' }]), /冲突/);
  assert.doesNotThrow(() => assertNoSubnetConflict('192.168.101.2/24', [{ name: 'existing-et', cidr: '192.168.250.1/24' }]));
  assert.throws(() => validateConfig({ mode: 'bundled', host: '192.168.101.2', port: 9443, allowSelectedChats: true, easytier: { name: 'test', cidr: '192.168.101.2/24', peers: ['tcp://example.com:11010'], listenPort: 9443, rpcPort: 15899 } }), /重复/);
});
test('owned EasyTier hides secret arguments, discards raw logs, whitelists RPC and only kills its child', async () => {
  const root = await mkdtemp(join(tmpdir(), 'codex-lan-et-')); await writeFile(join(root, 'easytier-core.exe'), 'test'); await writeFile(join(root, 'Packet.dll'), 'test');
  await writeFile(join(root,'wintun.dll'),'test');
  let captured, killed = 0; const child = new EventEmitter(); child.pid = 42; child.kill = () => { killed++; child.emit('exit', 0); };
  const manager = new EasyTierManager(root, { spawnChild: (...args) => { captured = args; return child; }, checkSubnet: () => {}, checkPort: async () => {}, decrypt: async () => 'private-test-secret',
    runCommand: async () => ({ stdout: JSON.stringify({ virtual_ipv4: '192.168.101.2', peer_id: 1, network_secret: 'never-return' }) }) });
  const config = { secretCipher: 'cipher', easytier: { name: 'test', cidr: '192.168.101.2/24', peers: ['udp://example.invalid:11010'], listenPort: 11011, rpcPort: 15899, devName: 'codex-lan-et' } };
  await manager.start(config);
  assert.ok(!JSON.stringify(captured[1]).includes('private-test-secret'));
  assert.equal(captured[2].env.ET_NETWORK_SECRET, 'private-test-secret'); assert.deepEqual(captured[2].stdio, ['ignore', 'ignore', 'pipe']);
  assert.ok(captured[1].includes('127.0.0.1:15899'));
  assert.deepEqual(await manager.node(), { virtualIpv4: '192.168.101.2', peerId: 1 });
  await assert.rejects(manager.start({ ...config, secretCipher: 'changed' }), /先停止/);
  await manager.stop(); await manager.stop(); assert.equal(killed, 1); assert.equal(manager.status().owned, false);
});
test('native stderr is bounded and redacted before export and disk logging',async t=>{
  const root=await mkdtemp(join(tmpdir(),'codex-lan-error-'));
  const child=new EventEmitter();child.stderr=new EventEmitter();
  const manager=new EasyTierManager(root,{spawnChild:()=>child,checkSubnet:()=>{},checkPort:async()=>{},
    decrypt:async()=>'example-hidden-value',runCommand:async()=>({stdout:'False'})});
  const config={secretCipher:'cipher',easytier:{peers:[],listenPort:11011,rpcPort:15899}};
  for(const file of ['Packet.dll','easytier-core.exe'])await writeFile(join(root,file),'test');
  await assert.rejects(manager.start(config),/wintun/);
  await writeFile(join(root,'wintun.dll'),'test');
  await manager.start(config);
  child.stderr.emit('data','error network_secret=never-export\nerror example-hid');
  child.stderr.emit('data','den-value permission denied');
  child.emit('close',5,null);
  const report=manager.diagnostics();
  assert.equal(report.lastExit.code,5);
  assert.match(report.lastError,/管理员/);
  assert.doesNotMatch(JSON.stringify(report),/example-hidden|never-export/);
  for(let i=0;i<100;i++){
    const text=await readFile(join(root,'easytier-last-error.log'),'utf8').catch(()=>'');
    if(text){assert.doesNotMatch(text,/example-hidden|never-export/);return;}
    await new Promise(resolve=>setTimeout(resolve,10));
  }
  assert.fail('missing diagnostic log');
});
test('Windows DPAPI keeps Unicode secret out of config and public state', { skip: process.platform !== 'win32' }, async () => {
  const secret = '测试密钥-DPAPI-🦊'; const cipher = await dpapi(secret);
  assert.ok(!cipher.includes(secret)); assert.equal(await dpapi(cipher, true), secret);
  const host = addresses()[0].address, root = await mkdtemp(join(tmpdir(), 'codex-lan-secret-')), store = new ConfigStore(root);
  await store.save({ mode: 'bundled', host:'10.90.0.1', port: 9443, allowSelectedChats: true, networkSecret: secret, easytier:{name:'test',cidr:'10.90.0.1/24',peers:['tcp://example.invalid:11010'],listenPort:11011,rpcPort:15899} });
  assert.ok(!(await readFile(store.path, 'utf8')).includes(secret)); assert.equal((await store.public()).secretCipher, undefined); assert.equal((await store.public()).hasSecret, true);
});

test('LAN and external profiles preserve bundled parameters and encrypted secret across saves', async () => {
  const host=addresses()[0]?.address;if(!host)return;
  const root=await mkdtemp(join(tmpdir(),'codex-lan-separated-')),store=new ConfigStore(root);
  const et={name:'saved-network',cidr:'10.90.0.1/24',peers:['tcp://example.invalid:11010'],listenPort:11011,rpcPort:15899,devName:'codex-lan-et'};
  const legacy={mode:'bundled',host:'10.90.0.1',port:9443,allowSelectedChats:true,easytier:et,secretCipher:'opaque-test-cipher',profiles:{existing:{host,port:9445,secretCipher:'must-be-dropped'}}};
  await writeFile(store.path,JSON.stringify(legacy));const before=await readFile(store.path,'utf8');
  const migrated=await store.public();assert.equal(migrated.profiles.bundled.host,'10.90.0.1');assert.equal(migrated.profiles.existing.secretCipher,undefined);assert.equal(await readFile(store.path,'utf8'),before);
  await store.save({mode:'existing',host,port:9446,allowSelectedChats:true,networkSecret:'ignored',clearSecret:true,easytier:{name:'must-not-overwrite'}});
  let value=await store.load();assert.deepEqual(value.easytier,et);assert.equal(value.secretCipher,'opaque-test-cipher');assert.equal(value.profiles.bundled.port,9443);assert.equal(value.profiles.existing.port,9446);
  await store.save({mode:'external',host,port:9447,allowSelectedChats:true});value=await store.load();
  assert.equal(value.profiles.existing.port,9446);assert.equal(value.profiles.external.port,9447);assert.deepEqual(value.easytier,et);assert.equal(value.secretCipher,'opaque-test-cipher');
  await store.save({mode:'bundled',host:'10.90.0.1',port:9448,allowSelectedChats:true,easytier:et,networkSecret:''});value=await store.load();
  assert.equal(value.profiles.existing.port,9446);assert.equal(value.profiles.external.port,9447);assert.equal(value.profiles.bundled.port,9448);assert.equal(value.secretCipher,'opaque-test-cipher');assert.equal((await store.public()).secretCipher,undefined);
});
