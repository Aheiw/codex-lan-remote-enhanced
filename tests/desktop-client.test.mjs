import test from 'node:test';
import assert from 'node:assert/strict';
import { access, mkdtemp, mkdir, rm, unlink, utimes, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import http from 'node:http';
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { once } from 'node:events';
import { adminCall, ensureManager, restoreAutoStart } from '../desktop/client.mjs';
import { createManager } from '../desktop/manager.mjs';
import { atomicJson } from '../desktop/config.mjs';
import { managerLockBusy, waitForFreshEndpoint } from '../desktop/autostart.mjs';
import { desktopVersion } from '../desktop/version.mjs';

test('Windows background entry does not launch a daemon when auto-start is disabled', async () => {
  const root=await mkdtemp(join(tmpdir(),'codex-lan-disabled-task-'));
  await writeFile(join(root,'config.local.json'),'{"autoStart":false}');
  const child=spawn(process.execPath,[fileURLToPath(new URL('../desktop/background.mjs',import.meta.url)),'--data',root],{windowsHide:true,stdio:['ignore','ignore','ignore']});
  const [code]=await once(child,'exit');assert.equal(code,0);
  const {readFile}=await import('node:fs/promises');
  const status=JSON.parse(await readFile(join(root,'background-status.local.json'),'utf8'));
  assert.equal(status.enabled,false);
  await assert.rejects(readFile(join(root,'manager.local.json')),{code:'ENOENT'});
});

test('a starting or live owner blocks fallback while an abandoned lock permits recovery', async t => {
  const root=await mkdtemp(join(tmpdir(),'codex-lan-lock-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const lock=join(root,'manager.lock');
  assert.equal(await managerLockBusy(lock),false);
  await mkdir(lock);
  assert.equal(await managerLockBusy(lock),true);
  await utimes(lock,new Date(0),new Date(0));
  assert.equal(await managerLockBusy(lock),false);
  await writeFile(join(lock,'pid'),String(process.pid));
  assert.equal(await managerLockBusy(lock),true);
  const child=spawn(process.execPath,['-e',''],{windowsHide:true});
  await once(child,'exit');
  await writeFile(join(lock,'pid'),String(child.pid));
  assert.equal(await managerLockBusy(lock),false);
});

test('a recycled Windows PID cannot block recovery or displace a replacement manager', async t => {
  const lock = await mkdtemp(join(tmpdir(), 'codex-lan-recycled-'));
  t.after(() => rm(lock, {recursive:true, force:true}));
  const pid = join(lock, 'pid');
  await writeFile(pid, String(process.pid));
  await utimes(pid, new Date(0), new Date(0));
  assert.equal(await managerLockBusy(lock, async () => 2000), true);
  assert.equal(await managerLockBusy(lock, async () => { throw Error('access denied'); }), true);
  assert.equal(await managerLockBusy(lock, async () => Date.now()), false);
  if (process.platform === 'win32') assert.equal(await managerLockBusy(lock), false);
  assert.equal(await managerLockBusy(lock, async () => {
    await unlink(pid);
    return Date.now();
  }), true);
  await writeFile(pid, String(process.pid));
  await utimes(pid, new Date(0), new Date(0));
  assert.equal(await managerLockBusy(lock, async () => {
    await writeFile(pid, String(process.pid + 1));
    await utimes(pid, new Date(0), new Date(0));
    return Date.now();
  }), true);
  await writeFile(pid, String(process.pid));
  assert.equal(await managerLockBusy(lock), true);
});

test('background task handover requires a fresh manager endpoint', async t => {
  const root=await mkdtemp(join(tmpdir(),'codex-lan-autostart-fresh-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  await writeFile(join(root,'manager.local.json'),JSON.stringify({origin:'http://127.0.0.1:1',token:'old'}));
  assert.equal(await waitForFreshEndpoint(root,'old',1),false);
  const pending=waitForFreshEndpoint(root,'old');
  await atomicJson(join(root,'manager.local.json'),{origin:'http://127.0.0.1:1',token:'new'});
  assert.equal(await pending,true);
});

test('an immediate reconnect skips the retiring manager even at the same version', async t => {
  const root=await mkdtemp(join(tmpdir(),'codex-lan-retiring-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const path=join(root,'manager.local.json');
  const service={status:()=>({}),stop:async()=>{}};
  const options={root,port:0,runtime:service,easytier:service};
  const next=await createManager(options);
  let shutdownCalls=0;
  const old=await createManager({...options,onShutdown:()=>{shutdownCalls++;}});
  t.after(()=>Promise.all([old.close(),next.close()]));
  const endpoint=manager=>({origin:new URL(manager.url).origin,token:manager.token});
  await atomicJson(path,endpoint(old));
  await adminCall(endpoint(old),'/api/shutdown',{});
  assert.equal((await adminCall(endpoint(old),'/api/status')).stopping,true);
  await assert.rejects(adminCall(endpoint(old),'/api/start',{}),/正在退出/);
  const connecting=ensureManager(root);
  await new Promise(resolve=>setTimeout(resolve,175));
  await atomicJson(path,endpoint(next));
  assert.equal((await connecting).origin,endpoint(next).origin);
  assert.equal(shutdownCalls,1);
});

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'codex-lan-bootstrap-'));
  let requests = 0;
  const server = http.createServer((request, response) => {
    requests++;
    assert.equal(request.headers.authorization, 'Bearer fixture-only');
    setTimeout(() => { response.writeHead(200, {'content-type':'application/json'}); response.end(JSON.stringify({kind:'codex-lan-manager',version:desktopVersion})); }, 150);
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => { server.closeAllConnections(); server.close(resolve); }));
  const endpoint = {origin:`http://127.0.0.1:${server.address().port}`,token:'fixture-only'};
  await writeFile(join(root,'manager.local.json'),JSON.stringify(endpoint));
  return {root,endpoint,requests:()=>requests};
}

test('a mismatched manager is shut down before the upgraded service is reused', async t => {
  const root = await mkdtemp(join(tmpdir(), 'codex-lan-upgrade-'));
  const endpointPath = join(root, 'manager.local.json');
  const lockPath = join(root, 'manager.lock');
  await mkdir(lockPath);
  await writeFile(join(lockPath, 'pid'), '12345');
  let shutdownRequests = 0;
  let newEndpoint;
  const oldServer = http.createServer((request, response) => {
    assert.equal(request.headers.authorization, 'Bearer old-fixture');
    response.writeHead(200, {'content-type':'application/json'});
    if (request.url === '/api/shutdown') {
      shutdownRequests++;
      response.end('{"stopping":true}');
      setTimeout(async () => {
        await rm(lockPath, {recursive:true, force:true});
        await unlink(endpointPath).catch(() => {});
        oldServer.closeAllConnections();
        await new Promise(resolve => oldServer.close(resolve));
        await new Promise(resolve => newServer.listen(oldEndpointPort, '127.0.0.1', resolve));
        await mkdir(lockPath);
        await writeFile(join(lockPath, 'pid'), '67890');
        await writeFile(endpointPath, JSON.stringify(newEndpoint));
      }, 100);
      return;
    }
    response.end('{"kind":"codex-lan-manager","version":"0.0.1"}');
  });
  const newServer = http.createServer((request, response) => {
    assert.equal(request.headers.authorization, 'Bearer new-fixture');
    response.writeHead(200, {'content-type':'application/json'});
    response.end(JSON.stringify({kind:'codex-lan-manager',version:desktopVersion}));
  });
  await new Promise(resolve => oldServer.listen(0, '127.0.0.1', resolve));
  const oldEndpointPort = oldServer.address().port;
  t.after(async () => {
    oldServer.closeAllConnections();
    newServer.closeAllConnections();
    if (oldServer.listening) await new Promise(resolve => oldServer.close(resolve));
    if (newServer.listening) await new Promise(resolve => newServer.close(resolve));
    await rm(lockPath, {recursive:true, force:true});
  });
  const oldEndpoint = {origin:`http://127.0.0.1:${oldServer.address().port}`,token:'old-fixture'};
  newEndpoint = {origin:oldEndpoint.origin,token:'new-fixture'};
  await writeFile(endpointPath, JSON.stringify(oldEndpoint));
  const endpoint = await ensureManager(root);
  assert.equal(endpoint.origin, newEndpoint.origin);
  assert.equal(endpoint.token, newEndpoint.token);
  assert.equal(shutdownRequests, 1);
  assert.equal(await access(lockPath).then(() => true, () => false), true);
});

test('automatic restore honors the saved opt-in and shares concurrent startup checks', async t => {
  const f=await fixture(t);
  assert.equal(await restoreAutoStart(f.root),null); assert.equal(f.requests(),0);
  for(const autoStart of [false,'true',1]) {
    await writeFile(join(f.root,'config.local.json'),JSON.stringify({autoStart}));
    assert.equal(await restoreAutoStart(f.root),null);
  }
  assert.equal(f.requests(),0);
  await writeFile(join(f.root,'config.local.json'),'{"autoStart":true}');
  const values=await Promise.all([restoreAutoStart(f.root),ensureManager(f.root),ensureManager(f.root)]);
  assert.ok(values.every(value=>value.origin===f.endpoint.origin)); assert.equal(f.requests(),1);
});

test('MCP initialize restores an opted-in manager without requiring a tool call', async t => {
  const f=await fixture(t);
  await writeFile(join(f.root,'config.local.json'),'{"autoStart":true}');
  const child=spawn(process.execPath,[fileURLToPath(new URL('../desktop/mcp.mjs',import.meta.url))],{windowsHide:true,env:{...process.env,CODEX_LAN_DATA_DIR:f.root},stdio:['pipe','pipe','pipe']});
  t.after(()=>child.kill()); child.stderr.resume();
  const lines=createInterface({input:child.stdout}); t.after(()=>lines.close());
  const replies=[];lines.on('line',line=>replies.push(JSON.parse(line)));
  child.stdin.write(JSON.stringify({jsonrpc:'2.0',id:1,method:'initialize',params:{protocolVersion:'2024-11-05'}})+'\n');
  const deadline=Date.now()+5000;
  while((!replies.length||!f.requests())&&Date.now()<deadline)await new Promise(resolve=>setTimeout(resolve,10));
  assert.equal(replies[0]?.result.serverInfo.name,'codex-lan-desktop'); assert.equal(f.requests(),1);
  assert.equal(replies[0].result.serverInfo.version,desktopVersion);
  child.stdin.write('{"jsonrpc":"2.0","id":2,"method":"initialize"}\n');
  while(replies.length<2&&Date.now()<deadline)await new Promise(resolve=>setTimeout(resolve,10));
  assert.equal(replies.length,2);assert.equal(f.requests(),1);
  // Allow bootstrap to finish before closing its parent. No extra protocol frames.
  await new Promise(resolve=>setTimeout(resolve,200));assert.equal(replies.length,2);
  child.stdin.end();await once(child,'exit');
});
