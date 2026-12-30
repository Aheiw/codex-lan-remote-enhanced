import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter, once } from 'node:events';
import https from 'node:https';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { mkdir, mkdtemp, readdir, readFile, rename, writeFile, rm, stat, symlink } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { X509Certificate,createHash } from 'node:crypto';
import { createGateway, sameNetworkPath } from '../server/gateway.mjs';
import { createNetworkPathProvider } from '../desktop/manager.mjs';
import { streamState } from '../server/state-stream.mjs';
import { DesktopBridge } from '../server/desktop-bridge.mjs';
import { HistoryReader } from '../server/history-reader.mjs';
import { gzipSync, gunzipSync } from 'node:zlib';
import { fileReference } from '../server/chat-files.mjs';
import { networkInterfaces } from 'node:os';
import { privateV4 } from '../server/lan-access.mjs';
import { UploadStore } from '../server/upload-store.mjs';
import { ComputerFiles } from '../server/computer-files.mjs';
import { computerFixture } from './computer-fixture.mjs';
import { runInNewContext } from 'node:vm';
import { setImmediate as nextTurn, setTimeout as delay } from 'node:timers/promises';
import { ModernDesktopClient } from '../server/modern-desktop.mjs';
import createBridge from '../integrations/codexpp-live-bridge/backend.mjs';



const directory = await mkdtemp(join(tmpdir(), 'codex-lan-tls-'));
const keytool = process.env.CODEX_LAN_TEST_KEYTOOL || (process.platform === 'win32'
  ? join(process.env.JAVA_HOME || 'C:\\Program Files\\Android\\Android Studio\\jbr', 'bin', 'keytool.exe') : 'keytool');
const run = promisify(execFile);
const pfxPath = join(directory, 'test.p12'), certPath = join(directory, 'test.crt');
await run(keytool, ['-genkeypair', '-alias', 'test', '-keyalg', 'RSA', '-validity', '2', '-dname', 'CN=localhost', '-ext', 'SAN=ip:127.0.0.1', '-storetype', 'PKCS12', '-keystore', pfxPath, '-storepass', 'test-password'], { windowsHide: true });
await run(keytool, ['-exportcert', '-alias', 'test', '-keystore', pfxPath, '-storepass', 'test-password', '-file', certPath], { windowsHide: true });
const tls = { pfx: await readFile(pfxPath), passphrase: 'test-password' };
const certificate = new X509Certificate(await readFile(certPath));
await rm(directory, { recursive: true });

class FakeBridge extends EventEmitter {
  count = 0;
  snapshot() { return [{ id: 'allowed-chat', ready: true, turns: [] }]; }
  async catalog() { return [{ id: 'allowed-chat', name: 'Test chat' }]; }
  async openThread(id) { if (id !== 'allowed-chat') throw Error('Unknown chat'); }
  async modelOptions(){return {models:[{model:'available',efforts:['high']}],current:{model:'available',effort:'high'}};}
  async command(id, command) { this.count++; await new Promise(resolve => setTimeout(resolve, 20)); return { accepted: true, text: command.text }; }
}

const rendererScript = await readFile(new URL('../integrations/codexpp-live-bridge/renderer.js',import.meta.url),'utf8');
function startRenderer(owner, exchange, environment = {}, waitForRetry) {
  let dispose;
  const ctx = {
    effect(fn) { dispose = fn(); },
    backend:{call:(method,args)=>({exchange,waitForRetry})[method](args)},
    call:async()=>({}),
  };
  runInNewContext(rendererScript.replace('const found=await findClient();','const found=owner;'),
    {owner,codexPlus:{extension:fn=>fn(ctx)},setTimeout,clearTimeout,TextEncoder,crypto,...environment});
  return dispose;
}

async function nativeFixture(t, handleRequest, exchange = (backend, args) => backend.exchange(args), readTurns) {
  const root=await mkdtemp(join(tmpdir(),'lan-plan-'));
  const id='allowed-chat';
  await writeFile(join(root,'config.local.json'),JSON.stringify({threads:[{id}]}));
  const backend=await createBridge({root});
  let subscription;
  const owner={
    subscribe(options){subscription=options;return {onRpcBroken(){}};},
    getConversationHistoryMetadata:()=>({requests:[]}),
    getLoadedConversationHistory:()=>({turns:[]}),
    async sendRequest(method, params){
      if (handleRequest && (method.startsWith('thread/queue/') || method.startsWith('turn/'))) return handleRequest(method, params);
      if(method==='thread/read')return {thread:{id,status:{type:'active'}}};
      if(method==='thread/turns/list')return readTurns ? readTurns(params) : {data:[{id:'t',status:'inProgress',items:[]}]};
      if(method==='thread/goal/get')return {goal:null};
      if(method==='thread/queue/list')return {data:[]};
      throw Error('unexpected request');
    }
  };
  const dispose = startRenderer(owner,args=>exchange(backend,args));
  const bridge=new DesktopBridge([{id}],{
    clientFactory:options=>{
      const client = new ModernDesktopClient({...options,descriptorPath:join(root,'secrets','live-bridge.local.json')});
      client.refreshProxyStatus = async () => {};
      return client;
    },
    tokenStats:{read:async()=>[]}
  });
  t.after(async()=>{
    bridge.close();
    dispose();
    await backend.dispose();
    await rm(root,{recursive:true,force:true});
  });
  const waitUntil=async check=>{
    for(let i=0;i<120;i++){if(check())return;await delay(25);}
    assert.fail('desktop transition did not reach the gateway');
  };
  await waitUntil(()=>subscription);
  await bridge.connect();
  await waitUntil(()=>bridge.snapshot()[0].historyReady);
  const f=await fixture(t,{bridge});
  const auth={authorization:'Bearer '+await f.pair()};
  const read=async after=>(await f.request('GET','/v1/state?delta=1'+(after===undefined?'':`&after=${after}`),undefined,auth)).data;
  return {id, subscription, bridge, waitUntil, read, f, auth};
}

test('a hidden desktop keeps exchanging with the bridge while page timers are suspended', {timeout:8000}, async t => {
  const root = await mkdtemp(join(tmpdir(),'lan-background-'));
  await writeFile(join(root,'config.local.json'),JSON.stringify({threads:[{id:'chat'}]}));
  const backend = await createBridge({root});
  const client = new ModernDesktopClient({descriptorPath:join(root,'secrets','live-bridge.local.json')});
  let dispose, visibility, subscription, exchanges = 0, requests = 0;
  t.after(async () => {
    dispose?.();
    client.close();
    await backend.dispose();
    await rm(root,{recursive:true,force:true});
  });
  await client.readEndpoint();
  await client.http('/watch',{threadId:'chat'});
  t.mock.timers.enable({apis:['Date','setTimeout'],now:Date.now()});
  const document = {
    hidden:false,
    addEventListener(name,fn) { if (name === 'visibilitychange') visibility = fn; },
    removeEventListener(name,fn) { if (name === 'visibilitychange' && visibility === fn) visibility = undefined; },
  };
  const owner = {
    subscribe(options) { subscription = options; return {onRpcBroken(){}}; },
    async sendRequest(method,{threadId}) {
      requests++;
      return {thread:{id:threadId,status:{type:'active'}}};
    },
  };
  // The page timer never fires. Only the extension backend's clock advances.
  dispose = startRenderer(owner,args => {
    if (++exchanges === 200) throw Error('missed background exchange');
    return backend.exchange(args);
  }, {document,setTimeout:()=>1,clearTimeout(){}});
  await nextTurn();
  assert.equal(exchanges,1);
  document.hidden = true;
  visibility?.();
  await nextTurn();
  for (let i=0; i<400; i++) {
    t.mock.timers.tick(150);
    await nextTurn();
  }
  assert.equal((await client.http('/health')).ready,true);
  assert.equal(exchanges,403);
  subscription.listener({method:'item/agentMessage/delta',params:{threadId:'chat',turnId:'t',itemId:'m',delta:'continued'}});
  t.mock.timers.tick(150);
  await nextTurn();
  const page = await client.http('/events?after=0');
  assert.deepEqual(page.events.map(event=>event.params.delta),['continued']);
  const result = client.http('/rpc',{method:'thread/read',params:{threadId:'chat'},statusOnly:true});
  for (let i=0; i<100 && !requests; i++) {
    t.mock.timers.tick(150);
    await nextTurn();
  }
  assert.equal(requests,1);
  t.mock.timers.tick(150);
  assert.equal((await result).result.thread.id,'chat');
  document.hidden = false;
  visibility();
  t.mock.timers.tick(150);
  await nextTurn();
  const foreground = exchanges;
  t.mock.timers.tick(450);
  await nextTurn();
  assert.equal(exchanges,foreground);
  document.hidden = true;
  visibility();
  await nextTurn();
  assert.equal(exchanges,foreground+1);
  dispose();
  dispose = undefined;
  assert.equal(visibility,undefined);
  const stopped = exchanges;
  t.mock.timers.tick(6000);
  await nextTurn();
  assert.equal(exchanges,stopped);
  assert.equal((await client.http('/health')).ready,false);
});

test('an older backend keeps the page timer and a visibility change never overlaps an exchange', async t => {
  const first = Promise.withResolvers();
  let visibility, calls = 0;
  const timers = new Set();
  const document = {
    hidden:false,
    addEventListener(name,fn) { visibility = fn; },
    removeEventListener() {},
  };
  const owner = {subscribe:()=>({onRpcBroken(){}})};
  const dispose = startRenderer(owner, () => ++calls === 1 ? first.promise : {}, {
    document,
    setTimeout(fn) { timers.add(fn); return fn; }, clearTimeout(fn) { timers.delete(fn); },
  });
  t.after(() => dispose());
  await nextTurn();
  document.hidden = true;
  visibility();
  await nextTurn();
  assert.equal(calls,1);
  first.resolve({});
  await nextTurn();
  assert.equal(calls,2);
  assert.equal(timers.size,1);
});

test('a failed background exchange gets only one immediate retry before yielding', async t => {
  let calls = 0;
  const timers = [];
  const owner = {subscribe:()=>({onRpcBroken(){}})};
  const dispose = startRenderer(owner, () => { calls++; throw Error('unavailable'); }, {
    document:{hidden:true,addEventListener(){},removeEventListener(){}},
    setTimeout(fn,ms) { timers.push(ms); }, clearTimeout(){},
  });
  t.after(() => dispose());
  await nextTurn();
  assert.equal(calls,2);
  assert.deepEqual(timers,[150]);
});

test('a hidden renderer recovers after consecutive lost replies without duplicating text or commands', {timeout:8000}, async t => {
  const root = await mkdtemp(join(tmpdir(),'lan-background-retry-'));
  await writeFile(join(root,'config.local.json'),JSON.stringify({threads:[{id:'chat'},{id:'other'}]}));
  const backend = await createBridge({root});
  const client = new ModernDesktopClient({descriptorPath:join(root,'secrets','live-bridge.local.json')});
  let dispose, subscription, eventReplies = 0, resultReplies = 0, writes = 0;
  t.after(async () => {
    dispose?.();
    client.close();
    await backend.dispose();
    await rm(root,{recursive:true,force:true});
  });
  await client.readEndpoint();
  await client.http('/watch',{threadId:'chat'});
  await client.http('/watch',{threadId:'other'});
  t.mock.timers.enable({apis:['Date','setTimeout'],now:Date.now()});
  const tick = async ms => { t.mock.timers.tick(ms); await nextTurn(); };
  const owner = {
    subscribe(options) { subscription = options; return {onRpcBroken(){}}; },
    async sendRequest(method) {
      assert.equal(method,'turn/start');
      writes++;
      return {};
    },
  };
  const document = {hidden:true,addEventListener(){},removeEventListener(){}};
  const send = threadId => subscription.listener({method:'item/agentMessage/delta',
    params:{threadId,turnId:'t',itemId:'m',delta:'same'}});
  const delays = [];
  dispose = startRenderer(owner,async args => {
    const work = await backend.exchange(args);
    if (args.events?.length && ++eventReplies <= 2) throw Error('reply lost after accepting events');
    if (args.results?.length && ++resultReplies <= 2) throw Error('reply lost after accepting results');
    return work;
  }, {document,setTimeout:()=>1,clearTimeout(){}}, args => {
    delays.push(args.delayMs);
    return backend.waitForRetry(args);
  });
  await nextTurn();
  await tick(150);
  send('chat');
  await tick(150);
  await tick(150);
  send('other');
  send('chat');
  await tick(150);
  assert.deepEqual(delays,[150]);
  // A command queued during the wait must still be delivered by exchange.
  const result = client.http('/rpc',{method:'turn/start',params:{threadId:'chat'}});
  for (let i=0; i<100 && !writes; i++) await tick(150);
  assert.equal(writes,1);
  for (let i=0; i<40; i++) await tick(150);
  assert.deepEqual((await result).result,{});
  assert.deepEqual(delays,[150,150]);
  assert.equal(writes,1);
  assert.equal((await client.http('/health')).ready,true);
  const page = await client.http('/events?after=0');
  assert.deepEqual(page.events.map(event=>event.params.threadId),['chat','other','chat']);
  assert.deepEqual(page.events.map(event=>event.params.delta),['same','same','same']);
  assert.equal(page.cursor,3);
});

test('backend retry waits preserve the five-second offline deadline and discard late wake-ups', {timeout:8000}, async t => {
  const root = await mkdtemp(join(tmpdir(),'lan-retry-clock-'));
  const backend = await createBridge({root});
  const client = new ModernDesktopClient({descriptorPath:join(root,'secrets','live-bridge.local.json')});
  let dispose, visibility, calls = 0, unavailable = true;
  t.after(async () => {
    dispose?.();
    client.close();
    await backend.dispose();
    await rm(root,{recursive:true,force:true});
  });
  await client.readEndpoint();
  t.mock.timers.enable({apis:['Date','setTimeout'],now:Date.now()});
  const tick = async ms => { t.mock.timers.tick(ms); await nextTurn(); };
  const document = {
    hidden:true, addEventListener(name,fn) { visibility = fn; }, removeEventListener(){},
  };
  const delays = [];
  dispose = startRenderer({subscribe:()=>({onRpcBroken(){}})}, args => {
    if (++calls > 1 && unavailable) throw Error('exchange failed before delivery');
    return backend.exchange(args);
  }, {document,setTimeout:()=>1,clearTimeout(){}}, args => {
    delays.push(args.delayMs);
    return backend.waitForRetry(args);
  });
  await nextTurn();
  await tick(150); // The first and only successful exchange until recovery.
  for (const ms of [150,300,600,1200,1200,1200]) await tick(ms);
  assert.deepEqual(delays,[150,300,600,1200,1200,1200,1200]);
  await tick(199); // 4,999 ms since the last real heartbeat.
  assert.equal((await client.http('/health')).ready,true);
  await tick(1);
  assert.equal((await client.http('/health')).ready,false);
  unavailable = false;
  await tick(1000);
  assert.equal((await client.http('/health')).ready,true);
  unavailable = true;
  await tick(150);
  assert.equal(delays.at(-1),150);
  document.hidden = false;
  unavailable = false;
  visibility();
  await nextTurn();
  const foreground = calls;
  await tick(150);
  assert.equal(calls,foreground);
  document.hidden = true;
  unavailable = true;
  visibility();
  await nextTurn();
  dispose();
  dispose = undefined;
  const stopped = calls;
  await tick(150);
  assert.equal(calls,stopped);
});

test('background recovery backs off across a transport outage and cancels stale wake-ups', async t => {
  let calls = 0, visibility;
  const waits = [];
  const owner = {subscribe:()=>({onRpcBroken(){}})};
  const document = {
    hidden:true, addEventListener(name,fn) { visibility = fn; }, removeEventListener(){},
  };
  const abortClock = {timeout(ms) {
    const controller = new AbortController();
    waits.push({ms,fire:()=>controller.abort()});
    return controller.signal;
  }};
  const dispose = startRenderer(owner,() => {
    calls++;
    throw Error('bridge unavailable');
  }, {document,AbortSignal:abortClock,setTimeout:()=>1,clearTimeout(){}}, () => { throw Error('unavailable'); });
  t.after(() => dispose());
  await nextTurn();
  assert.equal(calls,2);
  for (const ms of [150,300,600,1200,1200]) {
    assert.equal(waits.length,1);
    const wake = waits.shift();
    assert.equal(wake.ms,ms);
    wake.fire();
    await nextTurn();
  }
  assert.equal(calls,7);
  document.hidden = false;
  visibility();
  await nextTurn();
  assert.equal(calls,8);
  waits.shift().fire();
  await nextTurn();
  assert.equal(calls,8);
  document.hidden = true;
  visibility();
  await nextTurn();
  assert.equal(calls,10);
  assert.equal(waits[0].ms,150);
  dispose();
  waits.shift().fire();
  await nextTurn();
  assert.equal(calls,10);
});

test('a damaged turn notification recovers from the owner without reconnecting the desktop', {timeout:12000}, async t => {
  let reads = 0;
  const {id,subscription,bridge,waitUntil,read} = await nativeFixture(t,undefined,undefined,() => {
    const text = ++reads === 1 ? 'initial' : 'initial and recovered';
    return {data:[{id:'t',status:'inProgress',items:[{id:'one',type:'agentMessage',text}]}]};
  });
  const original = bridge.client;
  let disconnects = 0;
  original.on('disconnected',() => disconnects++);
  subscription.listener({method:'turn/completed',params:{threadId:id,turnId:'t'}});
  await waitUntil(() => bridge.thread(id).ready && bridge.thread(id).turns.at(-1)?.agentMessages[0] === 'initial and recovered');
  assert.equal(disconnects,0);
  assert.equal(bridge.client,original);
  assert.equal(reads,2);
  assert.deepEqual((await read()).threads[0].turns.at(-1).agentMessages,['initial and recovered']);
});

test('native plan notifications pass through the renderer, loopback bridge and paired HTTPS delta', {timeout:12000}, async t=>{
  const {id,subscription,bridge,waitUntil,read}=await nativeFixture(t);
  assert.ok(subscription.methods.includes('turn/plan/updated'));
  let snapshot=await read();
  for(const status of ['pending','inProgress','completed']){
    const plan=[{step:'检查',status}];
    subscription.listener({method:'turn/plan/updated',params:{threadId:id,turnId:'t',plan}});
    await waitUntil(()=>bridge.snapshot()[0].tasks?.plan.steps?.[0]?.status===status);
    const next=await read(snapshot.version);
    assert.equal(next.sync,'delta');
    assert.deepEqual(next.threads[0].tasks.plan.steps,plan);
    snapshot=next;
  }
});

test('paired reload reads the native owner again without dropping a streaming reply', {timeout:15000}, async t => {
  let reads = 0;
  const {id,subscription,bridge,waitUntil,read,f,auth} = await nativeFixture(t, undefined, undefined, () => {
    reads++;
    return {data:[{id:'t',status:'inProgress',items:[]}]};
  });
  subscription.listener({method:'item/agentMessage/delta',params:{threadId:id,turnId:'t',itemId:'answer',delta:'still writing'}});
  await waitUntil(() => bridge.thread(id).turns.at(-1).agentMessages[0] === 'still writing');
  const path = '/v1/threads?reload=one&threadId=' + id;
  assert.equal((await f.request('GET',path)).status, 401);
  for (const query of ['one','all&threadId='+id,'invalid']) {
    assert.equal((await f.request('GET','/v1/threads?reload='+query,undefined,auth)).status, 400);
  }
  assert.equal((await f.request('GET',path+'-unknown',undefined,auth)).status, 403);
  const before = reads;
  for (const route of [path, '/v1/threads?reload=all']) {
    const result = await f.request('GET',route,undefined,auth);
    assert.equal(result.status, 200);
    assert.deepEqual(result.data.reload, {failed:[]});
    const current = (await read()).threads[0];
    assert.equal(current.activeTurnId,'t');
    assert.deepEqual(current.turns[0].agentMessages,['still writing']);
  }
  assert.equal(reads, before + 2);
});

test('paired HTTPS keeps the final reply after a stale native completion read', {timeout:15000}, async t=>{
  const first={id:'one',type:'agentMessage',text:'earlier'};
  const last={id:'two',type:'agentMessage',text:'visible answer'};
  let readBack;
  const stale=new Promise(resolve=>{readBack=resolve;});
  const {id,subscription,bridge,waitUntil,read}=await nativeFixture(t,undefined,undefined,params=>{
    if(params.limit===1){
      readBack();
      return {data:[{id:'t',status:'completed',items:[first]}]};
    }
    return {data:[{id:'t',status:'inProgress',items:[first]}]};
  });
  const send=(method,params)=>subscription.listener({method,params:{threadId:id,...params}});
  send('item/agentMessage/delta',{turnId:'t',itemId:'two',delta:last.text});
  await waitUntil(()=>bridge.snapshot()[0].turns.at(-1).agentMessages.at(-1)===last.text);
  const before=await read();
  assert.deepEqual(before.threads[0].turns.at(-1).agentMessages,[first.text,last.text]);
  send('turn/completed',{turn:{id:'t',status:'completed',items:[last]}});
  await stale;
  await waitUntil(()=>bridge.snapshot()[0].turns.at(-1).status==='completed');
  // A second RPC through the same bridge fences the stale response.
  await bridge.client.rpc('thread/read',{threadId:id,includeTurns:false});
  const next=await read(before.version);
  assert.equal(next.sync,'delta');
  assert.deepEqual(next.threads[0].turns.at(-1).agentMessages,[first.text,last.text]);
  assert.deepEqual((await read()).threads[0].turns.at(-1).timeline.map(row=>row.id),['one','two']);
});

test('queue writes and edits exceeding one extension batch round-trip through paired HTTPS', {timeout:20000}, async t => {
  const queue = [], writes = [];
  let parts = 0;
  const {id, read, f, auth} = await nativeFixture(t, (method, params) => {
    if (method === 'thread/queue/list') return {data:queue};
    if (method === 'thread/queue/add') queue.push({id:'q',input:params.input});
    else if (method === 'thread/queue/delete') queue.pop();
    else throw Error('unexpected method');
    writes.push(method);
    return {};
  }, (backend, args) => {
    const batch = args.results?.filter(row => row.queuePart !== undefined) || [];
    if (batch.length) {
      parts += batch.length;
      assert.ok(JSON.stringify(batch).length < 384 * 1024);
      // Simulate a lost result acknowledgement without repeating a command.
      return backend.exchange({...args, results:[...args.results,...batch]});
    }
    return backend.exchange(args);
  });
  const post = (op, text) => f.request('POST', '/v1/command',
    {threadId:id, op, text, ...(op === 'queue-edit' ? {messageId:'q'} : {})},
    {...auth,'idempotency-key':`large-bridge-command-${op}`});
  const original = '  ' + '段\u{20000}\\\r\n'.repeat(70000) + '尾部\n';
  for (const [op, text] of [['queue', original], ['queue-edit',original + '修改  ']]) {
    const response = await post(op,text);
    assert.equal(response.status,200,JSON.stringify({result:response.data,writes}));
    assert.equal((await post(op,text)).status,200);
    assert.equal(queue.length,1);
    const snapshot = await read();
    assert.equal(snapshot.threads[0].queuedMessages[0].text === text,true);
  }
  assert.ok(parts > 2);
  assert.deepEqual(writes,['thread/queue/add','thread/queue/delete','thread/queue/add']);
});

test('an old bridge keeps the write receipt if the next queue read exceeds one batch', {timeout:12000}, async t => {
  const queue = [];
  const {bridge, id, f, auth} = await nativeFixture(t, (method,params) => {
    if (method === 'thread/queue/add') queue.push({id:'new',input:params.input});
    return {data:queue};
  }, (backend, args) => {
    const work = backend.exchange(args);
    delete work.queueParts;
    return work;
  });
  queue.push({id:'q',input:[{type:'text',text:'a'.repeat(16001)}]});
  assert.equal((await bridge.client.refreshQueue('allowed-chat'))[0].prompt.length,16001);
  const post = () => f.request('POST','/v1/command',{threadId:id,op:'queue',text:'b'.repeat(400000)},
    {...auth,'idempotency-key':'old-bridge-long-queue'});
  for (let i=0;i<2;i++) {
    const response=await post();
    assert.equal(response.status,200);
    assert.equal(response.data.accepted,true);
    assert.equal(response.data.queueRefreshPending,true);
  }
  assert.equal(queue.length,2);
  await assert.rejects(bridge.client.refreshQueue('allowed-chat'),{status:409});
  assert.equal(bridge.snapshot()[0].queuedMessages[0].text.length,16001);
});

test('queue parts reject gaps, conflicting repeats, invalid sizes and revoked access', async t => {
  const root = await mkdtemp(join(tmpdir(),'lan-queue-'));
  const config = join(root,'config.local.json');
  const threadId = 'allowed-chat';
  await writeFile(config, JSON.stringify({threads:[{id:threadId}]}));
  const backend = await createBridge({root});
  const client = new ModernDesktopClient({descriptorPath:join(root,'secrets','live-bridge.local.json')});
  t.after(async () => {
    client.close();
    await backend.dispose();
    await rm(root,{recursive:true,force:true});
  });
  backend.exchange({ready:true});
  await client.connect();
  await client.http('/watch',{threadId});
  const first = {total:2,index:0,queuePart:' '.repeat(128*1024)};
  const last = {total:2,index:1,queuePart:'{"data":[]}'};
  for (const scenario of ['gap','repeat','size','truncated','revoked']) {
    const failed = assert.rejects(client.rpc('thread/queue/list',{threadId}),{status:409});
    let command;
    for (let i=0; i<100 && !command; i++) {
      await delay(5);
      [command] = backend.exchange({ready:true}).commands;
    }
    assert.equal(command.method, 'thread/queue/list');
    const send = part => backend.exchange({ready:true,results:[{id:command.id,...part}]});
    if (scenario !== 'gap') send(first);
    if (scenario === 'revoked') await writeFile(config,JSON.stringify({threads:[]}));
    if (scenario === 'repeat') send({...first,queuePart:'a'.repeat(128*1024)});
    else if (scenario === 'size') send({...last,total:65});
    else if (scenario === 'truncated') send({result:{data:[]}});
    else send(last);
    await failed;
  }
});

test('desktop reload requires confirmation and a session, deduplicates and rate limits',async t=>{
  const f=await fixture(t);
  let count=0;
  f.bridge.reloadDesktop=async()=>{count++;return {reloaded:true};};
  const post=(headers,input={confirm:true})=>f.request('POST','/v1/desktop/reload',input,headers);
  assert.equal((await post()).status,401);
  const headers={authorization:'Bearer '+await f.pair(),'idempotency-key':'mobile-test-0000001'};
  assert.equal((await post(headers,{confirm:true,method:'other'})).status,400);
  assert.equal((await post(headers)).data.reloaded,true);
  assert.equal((await post(headers)).data.reloaded,true);
  const limited = await post({...headers,'idempotency-key':'mobile-test-0000002'});
  assert.equal(limited.status,429);
  assert.deepEqual(Object.keys(limited.data),['error']);
  assert.equal(count,1);
});

test('fork switches only the requesting phone and duplicate delivery creates one branch',async t=>{
  const f=await fixture(t);
  f.bridge.snapshot=()=>[{id:'allowed-chat',turns:[]},{id:'branch',turns:[]}];
  let count=0;
  f.bridge.command=async()=>{count++;return {accepted:true,id:'branch'};};
  const auth={authorization:'Bearer '+await f.pair()};
  const fork=()=>f.request('POST','/v1/command',{threadId:'allowed-chat',op:'fork'},{...auth,'idempotency-key':'branch-test-0000001'});
  await Promise.all([fork(),fork()]);
  assert.equal(count,1);
  assert.equal((await f.request('GET','/v1/state',undefined,auth)).data.threads[0].id,'branch');
  assert.equal((await f.request('GET','/v1/state',undefined,{authorization:'Bearer '+await f.pair()})).data.threads[0].id,'allowed-chat');
});

test('only negotiated snapshots omit exactly duplicated timeline replies', async t => {
  const f = await fixture(t);
  const headers = { authorization: 'Bearer ' + await f.pair() };
  const timeline = [{type:'message',text:'first'}, {type:'tool'}, {type:'message',text:'last'}];
  const turns = [['first','last'], ['first'], ['last','first'], ['first','last','extra']].map((agentMessages, id) =>
    Object.freeze({id: String(id), agentMessages, timeline}));
  f.bridge.snapshot = () => [{id:'allowed-chat', turns}];
  const read = async query => (await f.request('GET', '/v1/state?delta=1' + query, undefined, headers)).data.threads[0].turns;
  const compact = await read('&timelineReplies=1');
  assert.deepEqual(compact[0], {id:'0', timeline, repliesFromTimeline:2});
  assert.deepEqual(compact.slice(1), turns.slice(1));
  assert.deepEqual(await read(''), turns);
});

async function openStateStream(listener, path, headers) {
  const req = https.get({hostname:'127.0.0.1',port:listener.address().port,path,ca:certificate.toString(),headers});
  const [res] = await once(req,'response');
  assert.equal(res.headers['content-type'],'application/x-codex-state-v1');
  const input = res[Symbol.asyncIterator]();
  let buffer = Buffer.alloc(0);
  async function read() {
    for (;;) {
      while (buffer.length < 4 || buffer.length < buffer.readUInt32BE()+4) {
        const next = await input.next();
        assert.ok(!next.done, 'incomplete state frame');
        buffer = Buffer.concat([buffer,next.value]);
      }
      const end = 4 + buffer.readUInt32BE();
      const data = buffer.subarray(4,end);
      buffer = buffer.subarray(end);
      if (data.length) return JSON.parse(gunzipSync(data));
    }
  }
  return {read, res};
}

test('paired stream on secondary listener sends ordered updates and closes on revocation', {timeout:5000}, async t => {
  const f = await fixture(t);
  const path = '/v1/state?delta=1&timelineReplies=1&stream=1&replyPrefixes=1';
  assert.equal((await f.request('GET',path)).status,401);
  const listener = f.gateway.createListener();
  listener.listen(0,'127.0.0.1');
  await once(listener,'listening');
  t.after(() => { listener.closeAllConnections(); listener.close(); });
  const {read,res} = await openStateStream(listener,path,{authorization:'Bearer '+await f.pair()});
  const first = await read();
  assert.equal(first.sync,'full');
  let text = 'a'.repeat(8192) + 'reply';
  f.bridge.snapshot = () => [{id:'allowed-chat',turns:[{id:'new',status:'inProgress',agentMessages:[text],timeline:[{id:'a',type:'message',text}]}]}];
  f.bridge.emit('changed',true);
  const next = await read();
  assert.equal(next.baseVersion,first.version);
  assert.equal(next.threads[0].turns[0].id,'new');
  assert.equal(next.threads[0].turns[0].repliesFromTimeline,1);
  assert.equal(next.threads[0].turns[0].agentMessages,undefined);
  assert.equal(next.threads[0].turns[0].timeline[0].text,text);
  text += '!';
  f.bridge.emit('changed',true);
  const appended = await read();
  assert.equal(appended.baseVersion,next.version);
  assert.equal(appended.threads[0].turns[0].timeline[0].text,'reply!');
  assert.equal(appended.threads[0].turns[0].replyPrefix.length,8192);
  const closed = new Promise(resolve => res.once('close',resolve));
  await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);
  await closed;
});

test('live appends require opt-in, stable metadata and a verified prefix on the same connection', {timeout:10000}, async t => {
  const f = await fixture(t);
  const headers = {authorization:'Bearer '+await f.pair()};
  const path = '/v1/state?delta=1&stream=1&timelineReplies=1&replyPrefixes=2';
  let revision = 0, text = '甲'.repeat(4095), file = [], writable = true;
  f.bridge.snapshot = () => [{id:'allowed-chat',ready:true,historyReady:true,revision,writable,activeTurnId:'t',turns:[
    {id:'t',status:'inProgress',agentMessages:[text],timeline:[{type:'message',id:'m',text,files:file}]},
  ]}];
  for (const fast of [false,true]) {
    const url = path + (fast ? '&replyAppend=1' : '');
    const {read,res} = await openStateStream(f.gateway.server,url,headers);
    let base = await read();
    assert.ok(base.threads[0].turns);
    async function update(next) {
      text = next;
      revision++;
      f.bridge.emit('changed',true,'allowed-chat');
      const frame = await read();
      assert.equal(frame.baseVersion,base.version);
      base = frame;
      return frame.threads[0];
    }
    const prefix = text;
    const first = await update(text+'\u{20000}');
    if (fast) {
      assert.deepEqual(first.replyAppend,{turn:'t',id:'m',base:revision-1,length:prefix.length,
        sha256:createHash('sha256').update(prefix).digest('hex'),text:'\u{20000}'});
      assert.equal(first.turns,undefined);
      assert.equal(base.connectionAddresses,undefined);
    } else assert.ok(first.turns);
    writable = !writable;
    assert.equal((await update(text+'w')).writable,writable);
    file = [{id:String(revision)}];
    assert.deepEqual((await update(text+'f')).turns[0].timeline[0].files,file);
    assert.ok((await update('changed'+text)).turns);
    assert.ok((await update(text+'z'.repeat(4097))).turns);
    const last = await update(text+'end');
    assert.equal(!!last.replyAppend,fast);
    res.destroy();
    text += 'missed';
    revision++;
    const retry = await openStateStream(f.gateway.server,url+'&after='+base.version,headers);
    const resumed = await retry.read();
    assert.ok(resumed.threads[0].turns);
    retry.res.destroy();
    text = '乙'.repeat(4095);
  }
});

test('shared frozen paths never bypass other metadata fields or changes in new rows', () => {
  const row = Object.freeze({ route: '直连', latencyMs: 4, lossRate: 0 });
  const base = { paths: Object.freeze([row]), mode: 'lan', route: 'direct', updatedAt: 'before' };
  assert.equal(sameNetworkPath(base, { ...base, updatedAt: 'after' }), true);
  assert.equal(sameNetworkPath(base, { ...base, paths: Object.freeze([row]), updatedAt: 'different-array' }), true);
  assert.equal(sameNetworkPath(base, { ...base, mode: 'easytier' }), false);
  assert.equal(sameNetworkPath(base, { ...base, route: 'mixed' }), false);
  assert.equal(sameNetworkPath(base, { ...base, label: '直连' }), false);
  for (const next of [{ ...row, lossRate: 1 }, { ...row, latencyMs: 5 }, { ...row, transport: 'udp' }]) {
    assert.equal(sameNetworkPath(base, { ...base, paths: Object.freeze([Object.freeze(next)]) }), false);
  }
});

test('fast metadata comparison ignores key order and volatile timestamps', {timeout:10000}, async t => {
  let revision = 0, text = '甲'.repeat(4095), flip = false;
  const f = await fixture(t, {
    networkPathProvider: () => {
      flip = !flip;
      const path = flip
        ? {lossRate:0, transport:'tcp', route:'直连', latencyMs:4, updatedAt:`probe-${flip}`}
        : {route:'直连', latencyMs:4, transport:'tcp', lossRate:0, updatedAt:`probe-${flip}`};
      return flip
        ? {paths:[path], label:'直连', updatedAt:`probe-${flip}`, route:'direct', mode:'lan'}
        : {mode:'lan', route:'direct', updatedAt:`probe-${flip}`, label:'直连', paths:[path]};
    },
  });
  f.bridge.snapshot = () => [{id:'allowed-chat',ready:true,historyReady:true,revision,writable:true,activeTurnId:'t',turns:[
    {id:'t',status:'inProgress',agentMessages:[text],timeline:[{type:'message',id:'m',text}]},
  ]}];
  const headers = {authorization:'Bearer '+await f.pair()};
  const stream = await openStateStream(f.gateway.server,
    '/v1/state?delta=1&stream=1&timelineReplies=1&replyPrefixes=2&replyAppend=1', headers);
  let base = await stream.read();
  assert.ok(base.connectionAddresses);
  for (const suffix of ['a','b']) {
    text += suffix;
    revision++;
    f.bridge.emit('changed', false, 'allowed-chat');
    const next = await stream.read();
    assert.equal(next.baseVersion, base.version);
    assert.equal(next.connectionAddresses, undefined);
    assert.equal(next.networkPath, undefined);
    assert.ok(next.threads[0].replyAppend);
    base = next;
  }
  stream.res.destroy();
});

test('fast metadata reuses managed snapshots until a path or address changes', {timeout:10000}, async t => {
  let revision = 0, text = '甲'.repeat(4095);
  const addresses = { primary: 'https://192.0.2.1:9443' };
  const paths = [{ route: '直连', transport: 'tcp', latencyMs: 4, lossRate: 0 }];
  const easytier = { pathRevision: 0, status: () => ({ paths }) };
  const read = createNetworkPathProvider({ active: { config: { mode: 'bundled' } } }, easytier);
  const reads = [];
  const f = await fixture(t, {
    connectionAddresses: addresses,
    networkPathProvider: read,
    fastNetworkPathProvider: previous => {
      const value = read(previous);
      reads.push(value);
      return value;
    },
  });
  f.bridge.snapshot = () => [{id:'allowed-chat',ready:true,historyReady:true,revision,writable:true,activeTurnId:'t',turns:[
    {id:'t',status:'inProgress',agentMessages:[text],timeline:[{type:'message',id:'m',text}]},
  ]}];
  const headers = {authorization:'Bearer '+await f.pair()};
  const stream = await openStateStream(f.gateway.server,
    '/v1/state?delta=1&stream=1&timelineReplies=1&replyPrefixes=2&replyAppend=1', headers);
  t.after(() => stream.res.destroy());
  const append = async () => {
    revision++;
    text += 'a';
    f.bridge.emit('changed', false, 'allowed-chat');
    const frame = await stream.read();
    assert.ok(frame.threads[0].replyAppend);
    return frame;
  };
  const base = await stream.read();
  assert.deepEqual(base.networkPath, reads[0]);
  assert.equal((await f.request('GET', '/v1/state', undefined, headers)).data.networkPath.route, 'direct');
  easytier.pathRevision++;
  assert.equal((await append()).networkPath, undefined);
  assert.equal(reads[1], reads[0]);
  addresses.lan = 'https://192.0.2.2:9443';
  assert.deepEqual((await append()).connectionAddresses, addresses);
  assert.notEqual(reads[2], reads[1]);
  delete addresses.lan;
  assert.deepEqual((await append()).connectionAddresses, addresses);
  assert.notEqual(reads[3], reads[2]);
  paths[0].latencyMs = 9;
  easytier.pathRevision++;
  assert.equal((await append()).networkPath.paths[0].latencyMs, 9);
  assert.equal((await append()).networkPath, undefined);
  assert.equal(reads[5], reads[4]);
});

test('fast metadata comparison republishes direct provider path changes', {timeout:10000}, async t => {
  let revision = 0, text = '甲'.repeat(4095), latencyMs = 4;
  const f = await fixture(t, {
    networkPathProvider: () => ({
      mode: 'lan',
      route: 'direct',
      label: '直连',
      paths: [{route:'直连', transport:'tcp', latencyMs, lossRate:0, updatedAt:String(revision)}],
      updatedAt: String(revision),
    }),
  });
  f.bridge.snapshot = () => [{id:'allowed-chat',ready:true,historyReady:true,revision,writable:true,activeTurnId:'t',turns:[
    {id:'t',status:'inProgress',agentMessages:[text],timeline:[{type:'message',id:'m',text}]},
  ]}];
  const headers = {authorization:'Bearer '+await f.pair()};
  const stream = await openStateStream(f.gateway.server,
    '/v1/state?delta=1&stream=1&timelineReplies=1&replyPrefixes=2&replyAppend=1', headers);
  let base = await stream.read();
  assert.equal(base.networkPath.paths[0].latencyMs, 4);
  latencyMs = 9;
  revision++;
  text += 'a';
  f.bridge.emit('changed', false, 'allowed-chat');
  const next = await stream.read();
  assert.equal(next.networkPath.paths[0].latencyMs, 9);
  assert.equal(next.networkPath.paths[0].lossRate, 0);
  assert.ok(next.threads[0].replyAppend);
  stream.res.destroy();
});

test('only the same stream format, device and chat can repair one lost update', {timeout:10000}, async t => {
  const f = await fixture(t);
  const headers = {authorization:'Bearer '+await f.pair()};
  const other = {authorization:'Bearer '+await f.pair()};
  const path = '/v1/state?delta=1&stream=1&timelineReplies=1&replyPrefixes=2';
  let chat = 'allowed-chat', text = 'initial';
  f.bridge.snapshot = () => [{id:chat, tasks:{version:'plan'}, turns:[{id:'history',input:'stable'},{id:'latest',input:text}]}];
  for (const scenario of ['missed','older','format','chat']) {
    const stream = await openStateStream(f.gateway.server,path,headers);
    const base = await stream.read();
    assert.equal(base.sync,'full');
    // The phone has applied only `base`, even though the gateway has already sent more.
    for (let i=0;i<(scenario==='older'?2:1);i++) {
      text = `${scenario}-${i}`;
      f.bridge.emit('changed',true);
      assert.equal((await stream.read()).threads[0].turns[0].input,text);
    }
    stream.res.destroy();
    const resumed = path + `&after=${base.version}`;
    if (scenario==='missed') {
      const separate = await openStateStream(f.gateway.server,resumed,other);
      assert.equal((await separate.read()).sync,'full');
      separate.res.destroy();
    }
    if (scenario==='chat') chat='replacement';
    const retry = await openStateStream(f.gateway.server,scenario==='format' ? resumed.replace('replyPrefixes=2','replyPrefixes=1') : resumed,headers);
    const result = await retry.read();
    retry.res.destroy();
    const row = result.threads[0];
    assert.equal(row.id,chat);
    assert.equal(row.turns.at(-1).input,text);
    if (scenario==='missed') {
      assert.equal(result.sync,'delta');
      assert.equal(result.baseVersion,base.version);
      assert.deepEqual(row.turns,[{id:'latest',input:text}]);
      assert.equal(row.tasksUnchanged,true);
    } else {
      assert.equal(result.sync,'full');
      assert.equal(row.turns.length,2);
      assert.equal(row.tasks.version,'plan');
    }
  }
});

test('reconnecting at version zero resumes tasks and a stale version gets a full repair',async t=>{
  const f=await fixture(t);
  let text;
  f.bridge.snapshot=()=>[{id:'allowed-chat',turns:[text ? {id:'t',status:'inProgress',agentMessages:[text],
    timeline:[{type:'message',id:'m',text}]} : {id:'t'}],tasks:{version:'same'}}];
  const headers={authorization:'Bearer '+await f.pair()};
  const first=await f.request('GET','/v1/state?delta=1',undefined,headers);
  assert.equal(first.data.version,0);
  async function resume(after,option=''){
    const closed = new Promise(resolve => f.gateway.server.once('request', (_,response) => response.once('close',resolve)));
    const {read,res}=await openStateStream(f.gateway.server,`/v1/state?delta=1&stream=1&after=${after}${option}`,headers);
    try { return await read(); } finally { res.destroy(); await closed; }
  }
  const resumed=await resume(first.data.version);
  assert.equal(resumed.sync,'delta');
  assert.equal(resumed.threads[0].tasksUnchanged,true);
  assert.deepEqual(resumed.threads[0].turns,[]);
  const repaired=await resume(-1);
  assert.equal(repaired.sync,'full');
  assert.equal(repaired.threads[0].tasks.version,'same');
  const prefix='x'.repeat(4096);
  for (const mode of ['1','2','unknown']) {
    const option='&timelineReplies=1&replyPrefixes='+mode;
    text=prefix+'first';
    f.bridge.emit('changed',true);
    const base=await resume(-1,option);
    assert.equal(base.threads[0].turns[0].timeline[0].text,text);
    text=prefix+'next';
    f.bridge.emit('changed',true);
    const turn=(await resume(base.version,option)).threads[0].turns[0];
    assert.equal(turn.timeline[0].text,mode==='2'?'next':text);
    assert.equal(turn.replyPrefix?.length,mode==='2'?4096:undefined);
  }
});

test('fast replies only advance the watching phone; other readers catch up once', t => {
  const bridge = new FakeBridge();
  const tokens = ['a','b','c'].map(c => c.repeat(64));
  const devices = tokens.map(token => ({tokenHash:createHash('sha256').update(token).digest('hex')}));
  const {server} = createGateway({bridge,devices});
  t.after(() => server.close());
  t.mock.timers.enable({apis:['setTimeout','setImmediate']});
  const [fast,legacy,slow] = tokens.map((token,index) => {
    const response = new EventEmitter(), frames = [];
    response.writeHead = status => assert.equal(status,200);
    response.destroy = () => {};
    response.write = frame => { frames.push(JSON.parse(gunzipSync(frame.subarray(4)))); return index!==2 || frames.length>1; };
    t.after(() => response.emit('close'));
    server.emit('request',{method:'GET',socket:{server,setTimeout(){}},headers:{authorization:'Bearer '+token},
      url:'/v1/state?delta=1&stream=1&timelineReplies=1&replyPrefixes=2'+(index===1?'':'&replyAppend=1')},response);
    return {frames,response};
  });
  const counts = () => [fast,legacy,slow].map(x => x.frames.length);
  assert.deepEqual(counts(),[1,1,1]);
  bridge.emit('changed',false,'allowed-chat');
  bridge.emit('changed',false,'allowed-chat');
  assert.deepEqual(counts(),[1,1,1]);
  t.mock.timers.tick(0);
  assert.deepEqual(counts(),[2,1,1]);
  slow.response.emit('drain');
  assert.deepEqual(counts(),[2,1,1]);
  t.mock.timers.tick(250);
  assert.deepEqual(counts(),[2,2,2]);
  assert.equal(legacy.frames[1].version,fast.frames[1].version);
  bridge.emit('changed',false,'other-chat');
  t.mock.timers.tick(100);
  assert.deepEqual(counts(),[2,2,2]);
  bridge.emit('changed',true);
  t.mock.timers.tick(1);
  assert.deepEqual(counts(),[3,3,3]);
  t.mock.timers.tick(250);
  assert.deepEqual(counts(),[3,3,3]);
});

function fastReader(t) {
  const bridge = new FakeBridge(), token = 'a'.repeat(64);
  const {server} = createGateway({bridge, devices:[{tokenHash:createHash('sha256').update(token).digest('hex')}]});
  const response = new EventEmitter(), versions = [];
  t.after(() => { response.emit('close'); server.close(); });
  response.writeHead = response.destroy = () => {};
  response.write = frame => { versions.push(JSON.parse(gunzipSync(frame.subarray(4))).version); return true; };
  t.mock.timers.enable({apis:['setTimeout']});
  const scheduled = t.mock.method(globalThis, 'setImmediate');
  const cancelled = t.mock.method(globalThis, 'clearImmediate');
  server.emit('request',{method:'GET',socket:{server,setTimeout(){}},headers:{authorization:'Bearer '+token},
    url:'/v1/state?delta=1&stream=1&timelineReplies=1&replyPrefixes=2&replyAppend=1'},response);
  return { bridge, server, versions, scheduled, cancelled };
}

test('a due reply keeps one immediate referenced until urgent state cancels it', t => {
  const { bridge, versions, scheduled, cancelled } = fastReader(t);
  bridge.emit('changed', false, 'allowed-chat');
  bridge.emit('changed', false, 'allowed-chat');
  assert.equal(scheduled.mock.callCount(),1);
  const pending = scheduled.mock.calls[0].result;
  assert.ok(pending.hasRef());
  bridge.emit('changed', true);
  assert.equal(cancelled.mock.callCount(),1);
  assert.equal(cancelled.mock.calls[0].arguments[0],pending);
  assert.deepEqual(versions,[0]);
  t.mock.timers.tick(1);
  assert.deepEqual(versions,[0,1]);
  bridge.emit('changed', false, 'allowed-chat');
  t.mock.timers.tick(0);
  assert.equal(scheduled.mock.callCount(),1);
  assert.deepEqual(versions,[0,1]);
  t.mock.timers.tick(250);
  assert.deepEqual(versions,[0,1,2]);
});

test('a timed reply includes a delta arriving after expiry but before the check phase', async t => {
  const { bridge, versions, scheduled } = fastReader(t);
  t.mock.method(performance, 'now', () => 0);
  const snapshots = [];
  let text = '';
  const snapshot = bridge.snapshot.bind(bridge);
  bridge.snapshot = () => { snapshots.push(text); return snapshot(); };
  const delta = value => { text += value; bridge.emit('changed', false, 'allowed-chat'); };
  delta('a');
  await nextTurn();
  delta('b');
  t.mock.timers.tick(94);
  assert.equal(scheduled.mock.callCount(), 1);
  t.mock.timers.tick(1);
  assert.ok(scheduled.mock.calls[1].result.hasRef());
  delta('c');
  assert.equal(scheduled.mock.callCount(), 2);
  assert.deepEqual(versions, [0, 1]);
  await nextTurn();
  t.mock.timers.tick(250);
  await nextTurn();
  assert.deepEqual(versions, [0, 1, 2]);
  assert.deepEqual(snapshots, ['a', 'abc']);
});

for (const preempt of ['regular', 'urgent', 'close']) {
  test(`${preempt} cancels an expired reply before its queued write`, async t => {
    const { bridge, server, versions, scheduled, cancelled } = fastReader(t);
    t.mock.method(performance, 'now', () => 0);
    bridge.emit('changed', false, 'allowed-chat');
    await nextTurn();
    bridge.emit('changed', false, 'allowed-chat');
    t.mock.timers.tick(95);
    const pending = scheduled.mock.calls[1].result;
    if (preempt === 'close') server.emit('close');
    if (preempt === 'urgent') bridge.emit('changed', true);
    t.mock.timers.tick(250);
    assert.equal(cancelled.mock.calls.at(-1).arguments[0], pending);
    await nextTurn();
    assert.deepEqual(versions, preempt === 'close' ? [0, 1] : [0, 1, 2]);
  });
}

test('state frames preserve standalone gzip members across window sizes and reject oversized UTF-8', t => {
  const res = new EventEmitter();
  let payload, frame, writes = 0, stops = 0;
  res.writeHead = res.destroy = () => {};
  res.write = bytes => { frame = bytes; writes++; return true; };
  const stream = streamState(res, () => ({ payload }), () => true, () => stops++);
  t.after(stream.stop);
  const text = Array.from({length: 520}, (_, i) => createHash('sha256').update(String(i)).digest('hex')).join('');
  const overhead = Buffer.byteLength(JSON.stringify({ text: '中文' }));
  for (const limit of [512, 1024, 16384, 32768]) {
    for (const size of [limit - 1, limit, limit + 1]) {
      payload = { text: '中文' + text.slice(0, size - overhead) };
      const raw = Buffer.from(JSON.stringify(payload));
      assert.equal(raw.length, size);
      frame = undefined;
      stream.send();
      assert.equal(frame.readUInt32BE(), frame.length - 4);
      assert.deepEqual(gunzipSync(frame.subarray(4)), raw);
      assert.deepEqual(frame.subarray(4), gzipSync(raw, {level: 1}));
    }
  }
  const limit = 8 * 1024 * 1024;
  const budget = limit - Buffer.byteLength(JSON.stringify({ text: '' }));
  const remaining = budget - Buffer.byteLength('🌏');
  const mixed = '界'.repeat(Math.floor(remaining / 3)) + 'x'.repeat(remaining % 3) + '🌏';
  for (const text of ['x'.repeat(budget), mixed]) {
    payload = { text };
    const raw = Buffer.from(JSON.stringify(payload));
    assert.equal(raw.length, limit);
    frame = undefined;
    stream.send();
    assert.equal(frame.readUInt32BE(), frame.length - 4);
    assert.ok(gunzipSync(frame.subarray(4)).equals(raw));
  }
  assert.equal(stops, 0);
  const before = writes;
  payload = { text: mixed + 'x' };
  stream.send();
  stream.send(true);
  assert.equal(stops, 1);
  assert.equal(writes, before);
});

test('a slow reader receives a single catch-up frame and idle heartbeat', {timeout:2000}, async t => {
  const res = new EventEmitter(), frames = [];
  res.writeHead = res.destroy = () => {};
  res.write = frame => { frames.push(frame); res.emit('written'); return frames.length !== 1; };
  let version = 1;
  const stream = streamState(res, base => ({baseline:version,payload:{base,version}}),()=>true,()=>{},20);
  t.after(stream.stop);
  for (;version<=20; version++) stream.send();
  assert.equal(frames.length,1);
  assert.equal(stream.backlogged,true);
  res.emit('drain');
  assert.deepEqual(JSON.parse(gunzipSync(frames[1].subarray(4))),{base:1,version:21});
  await once(res,'written');
  assert.deepEqual(frames[2],Buffer.alloc(4));
});

test('sidebar status is paired, bounded, and never selects a conversation', async t => {
  const f = await fixture(t);
  f.bridge.openThread = () => assert.fail('must not select');
  f.bridge.sidebarStatus = async ids => {
    assert.deepEqual(ids,['one','two']);
    return {one:true,two:false};
  };
  const post = (ids,headers) => f.request('POST','/v1/thread-status',{ids},headers);
  assert.equal((await post(['one'])).status,401);
  const auth = {authorization:'Bearer '+await f.pair()};
  for (const ids of [[],['not/an/id'],Array(33).fill('one'),[42]]) assert.equal((await post(ids,auth)).status,400);
  assert.deepEqual((await post(['one','two','one'],auth)).data,{working:{one:true,two:false}});
});

test('sidebar status holds the session slot until the previous bridge read settles', {timeout:8000}, async t => {
  const f = await fixture(t);
  const auth = {authorization:'Bearer '+await f.pair()};
  const post = id => f.request('POST','/v1/thread-status',{ids:[id]},auth);
  const entered = Promise.withResolvers(), finish = Promise.withResolvers();
  const reads = [];
  f.bridge.sidebarStatus = async ([id]) => {
    reads.push(id);
    if (id === 'previous') {
      entered.resolve();
      await finish.promise;
    }
    return {[id]:true};
  };
  const previous = post('previous');
  await entered.promise;
  try {
    assert.equal((await post('current')).status,429);
    assert.deepEqual(reads,['previous']);
  } finally {
    finish.resolve();
  }
  assert.equal((await previous).status,200);
  assert.deepEqual((await post('current')).data,{working:{current:true}});
  assert.deepEqual(reads,['previous','current']);
});

test('history edit validates confirmed positions and deduplicates replacement requests', async t => {
  const f = await fixture(t);
  const headers = {authorization:'Bearer '+await f.pair(),'idempotency-key':'history-edit-command-01'};
  const body = {threadId:'allowed-chat', op:'history-edit', messageId:'u', turnId:'t', latestTurnId:'last', text:'edit',confirmReplace:true};
  const post = input => f.request('POST','/v1/command',input,headers);
  for (const patch of [{messageId:''},{latestTurnId:''},{turnId:null},{text:' '},{confirmReplace:false},{attachments:[]}]) {
    assert.equal((await post({...body,...patch})).status,400);
  }
  const responses = await Promise.all([post(body),post(body)]);
  assert.deepEqual(responses.map(row=>row.status),[200,200]);
  assert.equal(f.bridge.count,1);
  assert.equal((await post({...body,text:'another edit'})).status,409);
});

test('missing chat selection is distinct from a transport or permission failure',async t=>{
  const f=await fixture(t),token=await f.pair(),headers={authorization:'Bearer '+token};
  f.bridge.openThread=async()=>{const error=Error('Missing chat');error.code='THREAD_NOT_FOUND';throw error;};
  assert.equal((await f.request('POST','/v1/select',{threadId:'gone'},headers)).status,404);
  assert.equal((await f.request('GET','/v1/threads',undefined,headers)).status,200);
  assert.equal((await f.request('GET','/v1/state',undefined,headers)).status,200);
  f.bridge.openThread=async()=>{throw Error('Permission denied');};assert.equal((await f.request('POST','/v1/select',{threadId:'private'},headers)).status,403);
});

test('chat creation retries share one operation and require pairing',async t=>{
  const f=await fixture(t);let calls=0;f.bridge.createThread=async()=>{calls++;await new Promise(resolve=>setTimeout(resolve,15));return{id:'created',name:'new'};};
  f.bridge.allowSelectedChats=true;
  f.bridge.chatCreator={};
  f.bridge.hasThread=id=>id==='created'||id==='allowed-chat';
  const body={baseThreadId:'allowed-chat',name:'new'},key='new-chat-request-001';assert.equal((await f.request('POST','/v1/threads/new',body,{'idempotency-key':key})).status,401);
  const token=await f.pair(),headers={authorization:'Bearer '+token,'idempotency-key':key};const responses=await Promise.all([f.request('POST','/v1/threads/new',body,headers),f.request('POST','/v1/threads/new',body,headers)]);
  assert.deepEqual(responses.map(row=>row.status),[200,200]);assert.equal(calls,1);assert.equal((await f.request('POST','/v1/threads/new',{...body,name:'other'},headers)).status,409);assert.equal(calls,1);
});

test('desktop style new chat does not require a title',async t=>{
  const f=await fixture(t);let received;f.bridge.createThread=async input=>{received=input;return{id:'new',name:'新聊天'};};
  f.bridge.allowSelectedChats=true;
  f.bridge.chatCreator={};
  f.bridge.hasThread=id=>id==='new'||id==='allowed-chat';
  const token=await f.pair();const response=await f.request('POST','/v1/threads/new',{baseThreadId:'allowed-chat'},{authorization:'Bearer '+token,'idempotency-key':'untitled-chat-request-001'});
  assert.equal(response.status,200);assert.equal(received.name,undefined);assert.equal(response.data.name,'新聊天');
});
test('installed desktop version is advertised separately from sync revision',async t=>{
  const f=await fixture(t,{desktopVersion:'0.5.0'});const info=await f.request('GET','/v1/info');assert.equal(info.data.desktopVersion,'0.5.0');const token=await f.pair();const state=await f.request('GET','/v1/state',undefined,{authorization:'Bearer '+token});assert.equal(state.data.desktopVersion,'0.5.0');assert.equal(typeof state.data.version,'number');
});
test('model discovery requires pairing and a known chat',async t=>{
  const {request,pair}=await fixture(t);assert.equal((await request('GET','/v1/models?threadId=allowed-chat')).status,401);
  const token=await pair(),headers={authorization:`Bearer ${token}`};
  assert.equal((await request('GET','/v1/models?threadId=unknown',undefined,headers)).status,403);
  const response=await request('GET','/v1/models?threadId=allowed-chat',undefined,headers);assert.equal(response.status,200);assert.equal(response.data.models[0].model,'available');
});

test('model discovery rechecks device and chat access before returning settings or errors', async t => {
  for (const revoke of ['device','chat','chat-error']) {
    const f = await fixture(t);
    const headers = {authorization:'Bearer '+await f.pair()};
    f.bridge.modelOptions = async () => {
      if (revoke === 'device') await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);
      else f.bridge.snapshot = () => [];
      if (revoke === 'chat-error') throw Error('private-model');
      return {models:[{model:'private-model'}]};
    };
    const response = await f.request('GET','/v1/models?threadId=allowed-chat',undefined,headers);
    assert.equal(response.status,revoke === 'device' ? 401 : 403, revoke);
    assert.deepEqual(Object.keys(response.data),['error']);
    assert.doesNotMatch(response.data.error,/private-model/);
  }
});

test('tool detail lookup requires a visible tool in the same chat and turn', async t => {
  const f = await fixture(t);
  const item = {id:'edit', type:'tool', toolType:'fileChange'};
  f.bridge.snapshot = () => [{id:'allowed-chat',turns:[{id:'t',timeline:[item,{id:'reply',type:'message'}]}]}];
  f.bridge.toolDetail = async () => item;
  const route = '/v1/tool-detail?threadId=allowed-chat&turnId=t&itemId=';
  assert.equal((await f.request('GET', route+'edit')).status, 401);
  const headers = {authorization:'Bearer '+await f.pair()};
  assert.equal((await f.request('GET', route+'reply', undefined, headers)).status, 403);
  assert.equal((await f.request('GET', route.replace('allowed-chat','other')+'edit', undefined, headers)).status, 403);
  assert.deepEqual((await f.request('GET', route+'edit', undefined, headers)).data, item);
});

test('session verification checks authorization without loading chats or consuming a pairing slot', async t => {
  const f = await fixture(t);
  let reads = 0;
  f.bridge.catalog = async () => { reads++; return []; };
  f.bridge.snapshot = () => { reads++; return []; };
  assert.equal((await f.request('GET', '/v1/session')).status, 401);
  const auth = {authorization:'Bearer '+await f.pair()};
  for (let i = 0; i < 2; i++) {
    const result = await f.request('GET', '/v1/session', undefined, auth);
    assert.equal(result.status, 200);
    assert.deepEqual(result.data, {authenticated:true});
  }
  assert.equal(reads, 0);
  assert.equal(f.gateway.listDevices().length, 1);
  await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);
  assert.equal((await f.request('GET', '/v1/session', undefined, auth)).status, 401);
});

test('account quota is available only to paired clients',async t=>{
  const f=await fixture(t);f.bridge.usage=async()=>({available:true,primary:{remainingPercent:60,windowDurationMins:300,resetsAt:12345},secondary:null,updatedAt:1,stale:false});
  assert.equal((await f.request('GET','/v1/usage')).status,401);
  const token=await f.pair();const response=await f.request('GET','/v1/usage',undefined,{authorization:'Bearer '+token});
  assert.equal(response.status,200);assert.equal(response.data.primary.remainingPercent,60);
});
test('an authenticated idle connection can be reused but must pass authorization on every request',async t=>{
  const f=await fixture(t), token=await f.pair();
  const agent=new https.Agent({keepAlive:true,maxSockets:1,ca:certificate.toString()});
  t.after(()=>agent.destroy());
  const get=async path=>{
    const req=https.get({hostname:'127.0.0.1',port:f.gateway.server.address().port,path,agent,
      headers:{authorization:'Bearer '+token}});
    const [res]=await once(req,'response');
    res.resume();
    await once(res,'end');
    return {status:res.statusCode,headers:res.headers,reused:req.reusedSocket};
  };
  const first=await get('/v1/session');
  assert.equal(first.status,200);
  assert.equal((await get('/v1/session')).reused,true);
  await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);
  const denied=await get('/v1/session');
  assert.equal(denied.reused,true);
  assert.equal(denied.status,401);
});
async function fixture(t, options = {}) {
  const bridge = new FakeBridge(); const saved = [];
  const gateway = createGateway({ tls, bridge, deviceId: 'test-device', pairingCode: 'test-pairing-code', saveDevices: async value => saved.push(structuredClone(value)), ...options });
  const testHost=options.testHost || '127.0.0.1';
  gateway.server.listen(0, testHost); await once(gateway.server, 'listening');
  t.after(async () => { gateway.server.closeAllConnections(); await new Promise(resolve => gateway.server.close(resolve)); });
  const request = (method, path, value, headers = {}, trust = true, listener = gateway.server) => new Promise((resolve, reject) => {
    const payload = value === undefined ? null : Buffer.isBuffer(value)?value:Buffer.from(JSON.stringify(value));
    const req = https.request({ hostname: testHost, port: listener.address().port, path, method,
      checkServerIdentity:()=>undefined,
      ca: trust ? certificate.toString() : undefined,
      headers: { ...(payload ? { 'content-type': 'application/json', 'content-length': payload.length } : {}), ...headers } }, response => {
      const chunks = []; response.on('data', chunk => chunks.push(chunk)); response.on('end', () => {
        try { const raw=Buffer.concat(chunks);resolve({ status: response.statusCode, data: response.headers['content-type']==='application/octet-stream'?raw:JSON.parse(response.headers['content-encoding']==='gzip'?gunzipSync(raw):raw), encoding:response.headers['content-encoding'],wireBytes:raw.length }); } catch (error) { reject(error); }
      });
    }); req.on('error', reject); req.end(payload);
  });
  const pair = async () => {
    const response = await request('POST', '/v1/pair', { code: 'test-pairing-code', name: '小米测试' });
    assert.equal(response.status, 200); return response.data.token;
  };
  return { bridge, saved, gateway, request, pair };
}

function openUploadStream(f, key, size, path='/v1/upload?threadId=allowed-chat&name=stream.bin', headers={}) {
  const request = https.request({
    hostname: '127.0.0.1',
    port: f.gateway.server.address().port,
    path,
    method: 'POST',
    checkServerIdentity: () => undefined,
    ca: certificate.toString(),
    headers: {
      authorization: `Bearer ${key.token}`,
      'content-type': 'application/octet-stream',
      'content-length': size,
      'idempotency-key': key.id,
      ...headers,
    },
  });
  const response = new Promise((resolve, reject) => {
    request.on('response', incoming => {
      const chunks = [];
      incoming.on('data', chunk => chunks.push(chunk));
      incoming.on('end', () => resolve({
        status: incoming.statusCode,
        data: JSON.parse(Buffer.concat(chunks).toString('utf8')),
      }));
      incoming.on('error', reject);
    });
    request.on('error', reject);
  });
  request.flushHeaders();
  return { request, response };
}

async function waitForUploadState(store, predicate) {
  const deadline = Date.now() + 3000;
  while (Date.now() < deadline) {
    if (await predicate()) return;
    await new Promise(resolve => setTimeout(resolve, 5));
  }
  assert.fail(`upload state did not settle: active=${store.activeUploads}, inflight=${store.inflight.size}, waiting=${store.uploadWaiters.length}`);
}

test('negotiated compression and sparse snapshots retain order, repairs and session authorization',async t=>{
  const f=await fixture(t),token=await f.pair(),headers={authorization:`Bearer ${token}`,'accept-encoding':'gzip'};
  let rows=[{id:'one',input:'a'.repeat(10000)},{id:'two',input:'b'.repeat(10000)}];
  f.bridge.snapshot=()=>[{id:'allowed-chat',ready:true,turns:rows}];
  const full=await f.request('GET','/v1/state?delta=1',undefined,headers);assert.equal(full.encoding,'gzip');assert.equal(full.data.sync,'full');assert.equal(full.data.threads[0].turns.length,2);assert.ok(full.wireBytes<1000);
  rows=[rows[1],{id:'three',input:'new'}];f.bridge.emit('changed');
  const delta=await f.request('GET','/v1/state?delta=1&after='+full.data.version,undefined,headers);
  assert.equal(delta.data.sync,'delta');assert.equal(delta.data.baseVersion,full.data.version);assert.deepEqual(delta.data.threads[0].turnOrder,['two','three']);assert.deepEqual(delta.data.threads[0].turns,[rows[1]]);
  const repair=await f.request('GET','/v1/state?delta=1&after=-1',undefined,headers);assert.equal(repair.data.sync,'full');assert.equal(repair.data.threads[0].turns.length,2);
  const plain=await f.request('GET','/v1/state',undefined,{...headers,'accept-encoding':'gzip;q=0'});assert.equal(plain.encoding,undefined);assert.equal(plain.data.threads[0].turns.length,2);
  await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);assert.equal((await f.request('GET','/v1/state?delta=1&after=-1',undefined,headers)).status,401);
});

test('chunk status, retry after restart, out of order delivery and completion replay',async t=>{
  const root=await mkdtemp(join(tmpdir(),'gateway-chunks-'));t.after(()=>rm(root,{recursive:true,force:true}));
  const store=new UploadStore(root);
  const f=await fixture(t,{uploadStore:store});
  assert.equal(f.gateway.server.maxConnections,128);
  const route='/v1/upload/chunk?threadId=allowed-chat&name=chunks.bin&key=chunk-operation-001';
  const auth={authorization:'Bearer '+await f.pair()};
  const payload=Buffer.alloc(3*1048576+37,21);
  const digest=createHash('sha256').update(payload).digest('hex');
  const send=(offset)=>f.request('POST',route,payload.subarray(offset,offset+1048576),{...auth,
    'content-type':'application/octet-stream','upload-offset':offset,'upload-length':payload.length,'upload-sha256':digest});
  const status=async()=> (await f.request('GET',route,undefined,auth)).data;
  assert.equal((await status()).offset,0);
  await send(0);
  assert.equal((await status()).offset,1048576);
  const restarted=new UploadStore(root);await restarted.ready;
  store.chunk=restarted.chunk.bind(restarted);
  await Promise.all([send(2097152),send(1048576)]);
  assert.equal((await status()).offset,3145728);
  const result=await send(3145728);
  assert.equal(result.data.done,true);
  assert.deepEqual((await send(0)).data.file,result.data.file);
  assert.deepEqual((await status()).file,result.data.file);
  assert.deepEqual(await readFile(join(root,result.data.file.id,'chunks.bin')),payload);
});
test('negotiated batch recovers an actual dropped TLS body from its durable offset',async t=>{
  const root=await mkdtemp(join(tmpdir(),'gateway-batch-'));t.after(()=>rm(root,{recursive:true,force:true}));
  const store=new UploadStore(root), f=await fixture(t,{uploadStore:store});
  const token=await f.pair(), id='batch-connection-00001', size=1048576;
  const route='/v1/upload/chunk?threadId=allowed-chat&name=large.bin&key='+id;
  const payload=Buffer.concat([Buffer.alloc(size,42),Buffer.alloc(size+61,87)]);
  const headers={authorization:'Bearer '+token,'content-type':'application/octet-stream','upload-length':payload.length,
    'upload-sha256':createHash('sha256').update(payload).digest('hex'),'upload-offset':0};
  const status=async()=> (await f.request('GET',route,undefined,headers)).data;
  assert.equal((await status()).batchBytes,32*size);
  assert.equal((await f.request('POST',route,payload,headers)).status,400);
  headers['upload-batch']='1';
  const lost=openUploadStream(f,{token,id},payload.length,route,headers);
  const stopped=assert.rejects(lost.response);
  lost.request.write(payload.subarray(0,size+73));
  try {
    for(let i=0;i<100 && (await status()).offset!==size;i++)await delay(10);
    assert.equal((await status()).offset,size);
  } finally {lost.request.destroy();await stopped;}
  await waitForUploadState(store,()=>!store.activeUploads && !store.inflight.size);
  const stale=await f.request('POST',route,payload.subarray(0,32),headers);
  assert.equal(stale.status,409);
  assert.equal(stale.data.reason,'UPLOAD_OFFSET_CHANGED');
  const sent=await f.request('POST',route,payload.subarray(size),{...headers,'upload-offset':size});
  assert.equal(sent.data.done,true);
  assert.deepEqual(await readFile(join(root,sent.data.file.id,'large.bin')),payload);
  assert.equal(store.records.size,1);
});
test('uploads require session and chat authorization and resolve server-owned paths before commands',async t=>{
  const root=await mkdtemp(join(tmpdir(),'gateway-uploads-'));t.after(()=>rm(root,{recursive:true,force:true}));
  const uploadStore=new UploadStore(root);await uploadStore.ready;const f=await fixture(t,{uploadStore});
  const route='/v1/upload?threadId=allowed-chat&name=arbitrary.custom-binary&mime=application%2Foctet-stream';
  const payload=Buffer.from([0,255,19,200,127,8]);const raw={'content-type':'application/octet-stream','idempotency-key':'upload-request-unique-001'};
  assert.equal((await f.request('POST',route,payload,raw)).status,401);
  const token=await f.pair(),headers={...raw,authorization:'Bearer '+token};
  assert.equal((await f.request('POST',route.replace('allowed-chat','private-chat'),payload,headers)).status,403);
  assert.equal((await f.request('POST',route,payload,{...headers,origin:'https://example.com'})).status,403);
  const uploaded=await f.request('POST',route,payload,headers);assert.equal(uploaded.status,200);assert.equal(uploaded.data.file.size,payload.length);assert.equal(uploaded.data.file.path,undefined);
  assert.deepEqual((await f.request('POST',route,payload,headers)).data,uploaded.data);
  const other=await f.pair();const command={threadId:'allowed-chat',op:'start',text:'',attachments:[uploaded.data.file.id]};
  assert.equal((await f.request('POST','/v1/command',command,{authorization:'Bearer '+other,'idempotency-key':'other-device-command-001'})).status,403);
  let received;f.bridge.command=async(id,input)=>{received=input;return{accepted:true};};
  assert.equal((await f.request('POST','/v1/command',command,{authorization:'Bearer '+token,'idempotency-key':'file-only-command-001'})).status,200);
  assert.equal(received.attachments[0].name,'arbitrary.custom-binary');assert.deepEqual(await readFile(received.attachments[0].path),payload);
  const ref=fileReference(received.attachments[0].path);f.bridge.snapshot=()=>[{id:'allowed-chat',turns:[{timeline:[{files:[ref]}]}]}];
  const downloaded=await f.request('GET','/v1/file?threadId=allowed-chat&id='+ref.id,undefined,{authorization:'Bearer '+token});assert.equal(downloaded.status,200);assert.deepEqual(downloaded.data,payload);
  const resume=await f.request('GET','/v1/file?threadId=allowed-chat&id='+ref.id,undefined,{authorization:'Bearer '+token,range:'bytes=2-'});
  assert.equal(resume.status,206);assert.deepEqual(resume.data,payload.subarray(2));
  const changed=await f.request('GET','/v1/file?threadId=allowed-chat&id='+ref.id,undefined,{authorization:'Bearer '+token,range:'bytes=2-','if-range':'"old"'});
  assert.equal(changed.status,200);assert.deepEqual(changed.data,payload);
  assert.equal((await f.request('DELETE',route+'&id='+uploaded.data.file.id,undefined,{authorization:'Bearer '+token})).data.removed,false);
});

test('HTTP upload queue returns 429 only when full, then drains every accepted upload', async t => {
  const root = await mkdtemp(join(tmpdir(), 'gateway-upload-queue-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const store = new UploadStore(root);
  await store.ready;
  const f = await fixture(t, { uploadStore: store });
  const token = await f.pair();
  const other = await f.pair();
  f.bridge.snapshot = () => [{id:'allowed-chat'}, {id:'another-chat'}];
  const expected = JSON.parse(await readFile(new URL('../android/app/src/test/resources/upload-capacity.json', import.meta.url), 'utf8'));
  let clock = 100;
  t.mock.method(performance, 'now', () => clock);
  const active = [1, 2].map(index => openUploadStream(f, {
    token,
    id: `active-upload-operation-${String(index).padStart(3, '0')}`,
  }, 32));
  for (const upload of active) upload.request.write(Buffer.alloc(16, 7));
  await waitForUploadState(store, async () => {
    if (store.inflight.size !== 2) return false;
    for (const id of store.inflight) {
      const file = await stat(join(root, id, 'content.partial')).catch(() => null);
      if (file?.size !== 16) return false;
    }
    return true;
  });
  clock += 8200;

  const payload = Buffer.from('queued upload');
  const queued = Array.from({ length: 8 }, (_, index) => f.request(
    'POST',
    '/v1/upload?threadId=allowed-chat&name=queued.bin',
    payload,
    {
      authorization: `Bearer ${token}`,
      'content-type': 'application/octet-stream',
      'idempotency-key': `queued-upload-operation-${String(index).padStart(3, '0')}`,
    },
  ));
  await waitForUploadState(store, () => store.uploadWaiters.length === 8);
  const overflow = await f.request(
    'POST',
    '/v1/upload?threadId=allowed-chat&name=overflow.bin',
    payload,
    {
      authorization: `Bearer ${token}`,
      'content-type': 'application/octet-stream',
      'idempotency-key': 'overflow-upload-operation-01',
    },
  );
  const otherScopes = [];
  for (const [device,chat] of [[other,'allowed-chat'], [token,'another-chat']]) {
    otherScopes.push(await f.request('POST',`/v1/upload?threadId=${chat}&name=another.bin`,payload,{
      authorization:`Bearer ${device}`, 'content-type':'application/octet-stream',
      'idempotency-key':'overflow-another-scope-01',
    }));
  }

  for (const upload of active) upload.request.end(Buffer.alloc(16, 7));
  const activeResults = await Promise.all(active.map(upload => upload.response));
  const queuedResults = await Promise.all(queued);
  assert.ok(activeResults.every(result => result.status === 200));
  assert.ok(queuedResults.every(result => result.status === 200));
  await waitForUploadState(store, () => store.activeUploads === 0 && store.inflight.size === 0 && store.uploadWaiters.length === 0);
  assert.equal(store.records.size, 10);
  assert.equal(overflow.status, 429);
  assert.deepEqual(overflow.data, expected);
  for (const result of otherScopes) {
    assert.equal(result.status, 429);
    assert.deepEqual(result.data, {...expected, activeUploads:[]});
  }
});

test('HTTP upload capacity measures only current chunk and batch bodies and forgets a disconnected stream', async t => {
  const root = await mkdtemp(join(tmpdir(), 'gateway-upload-progress-'));
  t.after(() => rm(root, {recursive:true,force:true}));
  const store = new UploadStore(root), f = await fixture(t, {uploadStore:store});
  const token = await f.pair(), other = await f.pair();
  const route = '/v1/upload/chunk?threadId=allowed-chat&name=private.bin';
  const payload = Buffer.alloc(32, 42);
  const headers = {'upload-offset':0, 'upload-length':32, 'upload-sha256':createHash('sha256').update(payload).digest('hex')};
  const streams = [];
  function start(id, device, size, batch) {
    const entry = openUploadStream(f, {token:device,id}, 32, route, {...headers,'upload-batch':batch});
    streams.push(entry);
    entry.response.catch(() => {});
    entry.request.write(payload.subarray(0,size));
    return entry;
  }
  const overflow = (device, batch) => f.request('POST',route,payload,{
    ...headers, authorization:`Bearer ${device}`, 'content-type':'application/octet-stream',
    'upload-batch':batch, 'idempotency-key':'overflow-chunk-operation-01',
  });
  const counts = async (device, batch, expected) => {
    await waitForUploadState(store, async () => {
      const {data,status} = await overflow(device,batch);
      assert.equal(status,429);
      assert.equal(data.reason,'UPLOAD_CAPACITY');
      for (const item of data.activeUploads) {
        assert.deepEqual(Object.keys(item).sort(), ['idleMs','receivedBytes']);
        assert.ok(Number.isSafeInteger(item.idleMs) && item.idleMs >= 0);
      }
      const received = data.activeUploads.map(item => item.receivedBytes).sort((a,b)=>a-b);
      return received.length === expected.length && received.every((bytes,i) => bytes === expected[i]);
    });
  };
  try {
    const legacy = start('legacy-chunk-operation-01',token,7,'0');
    const batch = start('active-batch-operation-01',token,10,'1');
    await waitForUploadState(store, () => store.activeUploads === 2);
    for (let i=0;i<8;i++) start(`waiting-batch-operation-${i}`,other,3,'1');
    await waitForUploadState(store, () => store.uploadWaiters.length === 8);
    await counts(token,'0',[7,10]);
    batch.request.write(payload.subarray(10,21));
    await counts(token,'1',[7,21]);
    legacy.request.destroy();
    await assert.rejects(legacy.response);
    await waitForUploadState(store, () => store.uploadWaiters.length === 7 && store.inflight.size === 2);
    start('replacement-batch-operation-01',other,4,'1');
    await waitForUploadState(store, () => store.uploadWaiters.length === 8);
    await counts(token,'0',[21]);
    await counts(other,'1',[3]);
  } finally {
    for (const stream of streams.reverse()) stream.request.destroy();
    await Promise.allSettled(streams.map(stream => stream.response));
    await waitForUploadState(store, () => !store.activeUploads && !store.inflight.size && !store.uploadWaiters.length);
  }
  assert.equal(store.records.size,0);
});

test('upload capacity rechecks pairing and writable chat, and never forwards arbitrary 429 details', async t => {
  let reject, lookups = 0;
  const uploadStore = {
    async receive() { await reject(); },
    activeFor() { lookups++; return []; },
  };
  const f = await fixture(t,{uploadStore});
  const token = await f.pair();
  const post = () => f.request('POST','/v1/upload?threadId=allowed-chat',Buffer.from('body'),{
    authorization:`Bearer ${token}`, 'content-type':'application/octet-stream',
    'idempotency-key':'other-queue-operation-01',
  });
  const failure = reason => Object.assign(Error('busy'),{status:429,reason,activeUploads:[{name:'private'}]});
  reject = () => { throw failure('OTHER_LIMIT'); };
  const generic = await post();
  assert.equal(generic.status,429);
  assert.deepEqual(generic.data,{error:'busy'});
  let writable = true;
  f.bridge.snapshot = () => [{id:'allowed-chat',writable}];
  reject = () => { writable = false; throw failure('UPLOAD_CAPACITY'); };
  const denied = await post();
  assert.equal(denied.status,403);
  assert.deepEqual(Object.keys(denied.data),['error']);
  writable = true;
  reject = async () => {
    await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);
    throw failure('UPLOAD_CAPACITY');
  };
  const revoked = await post();
  assert.equal(revoked.status,401);
  assert.deepEqual(Object.keys(revoked.data),['error']);
  assert.equal(lookups,0);
});

test('HTTP upload disconnect removes a queued waiter and an interrupted key can retry', async t => {
  const root = await mkdtemp(join(tmpdir(), 'gateway-upload-retry-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const store = new UploadStore(root);
  await store.ready;
  const f = await fixture(t, { uploadStore: store });
  const token = await f.pair();
  const first = openUploadStream(f, { token, id: 'retry-blocker-operation-001' }, 32);
  const second = openUploadStream(f, { token, id: 'retry-blocker-operation-002' }, 32);
  first.request.write(Buffer.alloc(16, 3));
  second.request.write(Buffer.alloc(16, 4));
  await waitForUploadState(store, () => store.activeUploads === 2);

  const abandoned = openUploadStream(f, { token, id: 'disconnect-upload-operation-01' }, 32);
  const abandonedResponse = abandoned.response.catch(() => undefined);
  abandoned.request.write(Buffer.alloc(8, 9));
  await waitForUploadState(store, () => store.uploadWaiters.length === 1);
  abandoned.request.destroy();
  await abandonedResponse;
  await waitForUploadState(store, () => store.uploadWaiters.length === 0);

  const retry = openUploadStream(f, { token, id: 'disconnect-upload-operation-01' }, 32);
  retry.request.end(Buffer.alloc(32, 9));
  await waitForUploadState(store, () => store.uploadWaiters.length === 1);

  first.request.end(Buffer.alloc(16, 3));
  second.request.end(Buffer.alloc(16, 4));
  const [retryResult, ...blockers] = await Promise.all([retry.response, first.response, second.response]);
  assert.equal(retryResult.status, 200);
  assert.equal(retryResult.data.file.size, 32);
  assert.ok(blockers.every(result => result.status === 200));
  await waitForUploadState(store, () => store.activeUploads === 0 && store.inflight.size === 0 && store.uploadWaiters.length === 0);
  assert.equal(store.records.size, 3);
});

test('computer files use scoped selection, immutable drafts and the existing attachment command', async t => {
  const root = await computerFixture(t);
  const project = join(root, 'project');
  const folder = join(project, '文件 1');
  await mkdir(folder, { recursive: true });
  const source = join(folder, '测试 文档.md');
  await writeFile(source, '添加时的内容');
  for (const name of ['.env', '.git', 'credentials.json', 'key.pem', 'auth.json', 'secrets.local.json']) await writeFile(join(project, name), '');
  await symlink(root, join(project, 'outside'), 'junction');
  const computerFiles = new ComputerFiles({ rootProvider: async () => [{ name: '桌面', path: project }] });
  const f = await fixture(t, { computerFiles, uploadStore: new UploadStore(join(root, 'uploads')) });
  const threadId = 'allowed-chat';
  f.bridge.fileRoot = () => project;
  f.bridge.snapshot = () => [{ id: threadId, writable: true }, { id: 'readonly', writable: false }, { id: 'other', writable: true }];
  const list = '/v1/computer-files/list', attach = '/v1/computer-files/attach';
  const headers = { authorization: 'Bearer ' + await f.pair(), 'idempotency-key': 'computer-file-000001' };
  assert.equal((await f.request('POST', list, { threadId })).status, 401);
  assert.equal((await f.request('POST', list, { threadId: 'readonly' }, headers)).status, 403);
  const roots = (await f.request('POST', list, { threadId }, headers)).data.entries;
  const cwd = roots.find(row => row.name === '桌面');
  assert.ok(cwd?.directory);
  assert.equal(cwd.path, undefined);
  const directory = (await f.request('POST', list, { threadId, id: cwd.id }, headers)).data.entries;
  assert.deepEqual(directory.map(item => item.name), ['文件 1']);
  const folderBody = { threadId, id: directory[0].id };
  const folderHeaders = { ...headers, 'idempotency-key': 'computer-folder-000001' };
  const folderDraft = (await f.request('POST', attach, folderBody, folderHeaders)).data.file;
  assert.equal(folderDraft.kind,'directory');
  assert.equal(folderDraft.path,undefined);
  assert.equal((await f.request('POST', attach, {threadId, id:folder}, folderHeaders)).status,403);
  assert.equal((await f.request('POST', attach, {...folderBody, threadId:'other'}, folderHeaders)).status,403);
  const files = (await f.request('POST', list, { threadId, id: directory[0].id }, headers)).data.entries;
  const id = files[0].id;
  const other = { ...headers, authorization: 'Bearer ' + await f.pair() };
  assert.equal((await f.request('POST', attach, folderBody, other)).status,403);
  assert.equal((await f.request('POST', attach, { threadId, id }, other)).status, 403);
  assert.equal((await f.request('POST', attach, { threadId: 'other', id }, headers)).status, 403);
  assert.equal((await f.request('POST', attach, { threadId, id: source }, headers)).status, 403);
  const draft = (await f.request('POST', attach, { threadId, id }, headers)).data.file;
  assert.equal(draft.name, '测试 文档.md');
  assert.equal(draft.path, undefined);
  assert.deepEqual((await f.request('POST', attach, { threadId, id }, headers)).data.file, draft);
  assert.equal(f.bridge.count, 0);
  const preview = '/v1/file?draft=1&threadId=' + threadId + '&id=';
  assert.equal((await f.request('GET', preview + draft.id, undefined, headers)).status, 403);
  const png = Buffer.from('89504e470d0a1a0a0000', 'hex');
  await writeFile(join(folder, '图片.png'), png);
  await writeFile(join(folder,'index.htm'),'<link rel="stylesheet" href="style.css">');
  await writeFile(join(folder,'style.css'),'body{color:red}');
  const images = (await f.request('POST', list, { threadId, id: directory[0].id }, headers)).data.entries;
  const pageId=images.find(row=>row.name==='index.htm').id;
  const asset=`/v1/file?threadId=${threadId}&id=${pageId}&computer=1&asset=`;
  assert.equal((await f.request('GET',asset+'style.css',undefined,headers)).data.toString(),'body{color:red}');
  assert.deepEqual((await f.request('GET',asset+encodeURIComponent('图片.png'),undefined,headers)).data,png);
  assert.equal((await f.request('GET',asset+'style.css',undefined,other)).status,403);
  const image = images.find(row => row.name === '图片.png');
  const imageDraft = (await f.request('POST', attach, { threadId, id: image.id }, { ...headers, 'idempotency-key': 'computer-file-000002' })).data.file;
  assert.equal(imageDraft.kind, 'image');
  assert.equal((await f.request('GET', preview + imageDraft.id, undefined, other)).status, 403);
  assert.deepEqual((await f.request('GET', preview + imageDraft.id, undefined, headers)).data, png);
  const removed = await f.request('DELETE', '/v1/upload?threadId=' + threadId + '&id=' + imageDraft.id, undefined, headers);
  assert.equal(removed.data.removed, true);
  assert.equal((await f.request('GET', preview + imageDraft.id, undefined, headers)).status, 403);
  await writeFile(source, '后续编辑');
  let received;
  f.bridge.command = async (_, command) => { received = command; return { accepted: true }; };
  const result = await f.request('POST', '/v1/command', { threadId, op: 'start', text: '', attachments: [draft.id,folderDraft.id] }, headers);
  assert.equal(result.status, 200);
  assert.equal(await readFile(received.attachments[0].path, 'utf8'), '添加时的内容');
  assert.equal(received.attachments[1].path,folder);
  assert.equal(await readFile(join(received.attachments[1].path,'测试 文档.md'),'utf8'),'后续编辑');
  await rm(folder, { recursive: true });
  await symlink(root, folder, 'junction');
  await writeFile(join(root, '测试 文档.md'), '');
  assert.equal((await f.request('POST','/v1/command',{threadId,op:'queue',text:'',attachments:[folderDraft.id]},folderHeaders)).status,409);
  assert.equal((await f.request('POST', attach, { threadId, id }, headers)).status, 403);
});

test('large upload and streaming download have no former 32 MB ceiling or total request deadline',async t=>{
  const root=await mkdtemp(join(tmpdir(),'gateway-large-'));t.after(()=>rm(root,{recursive:true,force:true}));
  const store=new UploadStore(root);await store.ready;const f=await fixture(t,{uploadStore:store});
  assert.equal(f.gateway.server.requestTimeout,0);const listener=f.gateway.createListener();assert.equal(listener.requestTimeout,0);
  const info=(await f.request('GET','/v1/info')).data;assert.equal(info.capabilities.maxUploadBytes,null);assert.equal(info.capabilities.maxAttachments,null);
  const token=await f.pair(),headers={authorization:'Bearer '+token};
  const payload=Buffer.alloc(33*1024*1024,77);
  const result=await f.request('POST','/v1/upload?threadId=allowed-chat&name=large.bin',payload,{...headers,'content-type':'application/octet-stream','idempotency-key':'large-upload-operation-001'});
  assert.equal(result.status,200);assert.equal(result.data.file.size,payload.length);
  const [file]=await store.resolve([result.data.file.id],f.saved.at(-1)[0].tokenHash,'allowed-chat');
  const ref=fileReference(file.path);f.bridge.snapshot=()=>[{id:'allowed-chat',turns:[{timeline:[{files:[ref]}]}]}];
  const downloaded=await f.request('GET','/v1/file?threadId=allowed-chat&id='+ref.id,undefined,headers);
  assert.equal(downloaded.status,200);assert.deepEqual(downloaded.data,payload);
});

test('authorized commands retain attachment lists beyond the old JSON and item limits',async t=>{
  let receivedIds,receivedCommand;
  const f=await fixture(t,{uploadStore:{resolve:async ids=>{receivedIds=ids;return ids.map(id=>({id,name:id+'.bin',path:id}));},commit:async()=>{}}});
  const token=await f.pair();f.bridge.command=async(id,input)=>{receivedCommand=input;return{accepted:true};};
  const ids=Array.from({length:1200},(_,i)=>i.toString(16).padStart(64,'0'));
  const result=await f.request('POST','/v1/command',{threadId:'allowed-chat',op:'start',text:'',attachments:ids},{authorization:'Bearer '+token,'idempotency-key':'many-files-command-001'});
  assert.equal(result.status,200);assert.deepEqual(receivedIds,ids);assert.equal(receivedCommand.attachments.length,1200);
  assert.equal((await f.request('POST','/v1/pair',{code:'test-pairing-code',name:'x'.repeat(70000)})).status,413);
});

test('LAN direct admission is opt-in, subnet restricted, TLS encrypted and revocable',async t=>{
  const disabled=await fixture(t);
  assert.equal((await disabled.request('POST','/v1/lan-connect',{name:'phone'})).status,403);
  const host=Object.values(networkInterfaces()).flat().find(row=>privateV4(row.address))?.address;
  if(!host){t.skip('No private LAN interface');return;}
  const f=await fixture(t,{testHost:host,lanHost:host,lanNoPair:true,pairingTtlMs:0});
  assert.equal((await f.request('GET','/v1/info')).data.lanNoPair,true);
  assert.equal((await f.request('POST','/v1/lan-connect',{name:'phone'},{origin:'https://example.com'})).status,403);
  const direct=await f.request('POST','/v1/lan-connect',{name:'phone'});
  assert.equal(direct.status,200);assert.equal(direct.data.token.length,64);
  const headers={authorization:'Bearer '+direct.data.token};
  assert.equal((await f.request('GET','/v1/state',undefined,headers)).status,200);
  assert.equal(JSON.stringify(f.saved).includes(direct.data.token),false);
  await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);
  assert.equal((await f.request('GET','/v1/state',undefined,headers)).status,401);
  const overlay=await fixture(t,{testHost:host,lanHost:'192.168.199.1',lanNoPair:true});
  assert.equal((await overlay.request('POST','/v1/lan-connect',{name:'phone'})).status,403);
  const optedIn=await fixture(t,{testHost:host,lanHost:'192.168.199.1',directHosts:[host],lanNoPair:true});
  assert.equal((await optedIn.request('GET','/v1/info')).data.lanNoPair,true);
  assert.equal((await optedIn.request('POST','/v1/lan-connect',{name:'overlay-phone'})).status,200);
});

test('automatic LAN listener confirms network trust before issuing a direct credential', async t => {
  const host = Object.values(networkInterfaces()).flat().find(row => privateV4(row.address))?.address;
  if (!host) return t.skip('No private LAN interface');
  const directHosts = [host];
  const f = await fixture(t, { testHost: host, directHosts, lanNoPair: true });
  let trusted = false, checks = 0;
  const lan = f.gateway.createListener({ confirmDirect: async () => { checks++; return trusted; } });
  lan.listen(0, host); await once(lan, 'listening');
  t.after(() => { lan.closeAllConnections(); lan.close(); });
  const connect = () => f.request('POST', '/v1/lan-connect', { name: 'fixture' }, {}, true, lan);
  assert.equal((await connect()).status, 403);
  assert.equal(f.saved.length, 0);
  trusted = true;
  assert.equal((await connect()).status, 200);
  directHosts.length = 0;
  assert.equal((await connect()).status, 403);
  assert.equal(checks, 2);
  assert.equal(f.saved.length, 1);
});

test('direct admission works with all 16 legacy slots occupied and remains separate after restart', async t => {
  const host = Object.values(networkInterfaces()).flat().find(row => privateV4(row.address))?.address;
  if (!host) { t.skip('No private LAN interface'); return; }
  const options = {testHost:host, directHosts:[host], lanNoPair:true};
  const devices = Array.from({length:16}, (_, i) => ({
    name:'legacy', tokenHash:createHash('sha256').update(String(i)).digest('hex'), createdAt:1,
  }));
  const f = await fixture(t, {...options, devices});
  const pair = {code:'test-pairing-code', direct:true};
  assert.equal((await f.request('POST','/v1/pair',pair)).status,409);
  const direct = await f.request('POST','/v1/lan-connect',{name:'phone'});
  assert.equal(direct.status,200);
  const saved = f.saved.at(-1);
  assert.deepEqual(saved.slice(0,16),devices);
  assert.equal(saved[16].direct,true);
  const restored = await fixture(t, {...options,devices:saved});
  const auth = {authorization:'Bearer '+direct.data.token};
  assert.equal((await restored.request('GET','/v1/session',undefined,auth)).status,200);
  await restored.gateway.revokeDevice(restored.gateway.listDevices()[0].id);
  assert.equal((await restored.request('POST','/v1/pair',pair)).status,200);
  assert.equal((await restored.request('POST','/v1/pair',pair)).status,409);
  const rows = restored.gateway.listDevices();
  assert.equal(rows.filter(row=>row.direct).length,1);
  await restored.gateway.revokeDevice(rows.find(row=>row.direct).id);
  assert.equal((await restored.request('GET','/v1/session',undefined,auth)).status,401);
});

test('TLS and pairing protect private chat state; persisted credentials contain hashes only', async t => {
  const f = await fixture(t);
  await assert.rejects(f.request('GET', '/v1/info', undefined, {}, false));
  const info = await f.request('GET', '/v1/info');
  assert.equal(info.data.protocol, 1); assert.equal(info.data.threads, undefined);
  assert.equal((await f.request('GET', '/v1/state')).status, 401);
  assert.equal((await f.request('POST', '/v1/pair', { code: 'wrong' })).status, 403);
  const token = await f.pair();
  assert.equal(token.length, 64); assert.equal(JSON.stringify(f.saved).includes(token), false);
  const state = await f.request('GET', '/v1/state', undefined, { authorization: `Bearer ${token}` });
  assert.equal(state.status, 200); assert.equal(state.data.threads[0].id, 'allowed-chat');
});

test('LAN listener shares pairing, session revocation and authorization with overlay listener', async t => {
  const f=await fixture(t);const token=await f.pair();const lan=f.gateway.createListener();lan.listen(0,'127.0.0.1');await once(lan,'listening');
  t.after(async()=>{lan.closeAllConnections();await new Promise(resolve=>lan.close(resolve));});
  const get=authorization=>new Promise((resolve,reject)=>{const req=https.get({hostname:'127.0.0.1',port:lan.address().port,path:'/v1/state',ca:certificate.toString(),headers:authorization?{authorization:`Bearer ${authorization}`}:{ }},res=>{res.resume();res.on('end',()=>resolve(res.statusCode));});req.on('error',reject);});
  assert.equal(await get(),401);assert.equal(await get(token),200);
  await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);
  assert.equal(await get(token),401);
});
test('local management rotates pairing without dropping existing devices and revokes a selected device', async t => {
  const f = await fixture(t); const token = await f.pair();
  const before = f.gateway.listDevices(); assert.equal(before.length, 1);
  assert.ok(!JSON.stringify(before).includes('tokenHash')); assert.ok(!JSON.stringify(before).includes(token));
  const rotated = f.gateway.rotatePairing(); assert.notEqual(rotated.code, 'test-pairing-code');
  assert.equal((await f.request('POST', '/v1/pair', { code: 'test-pairing-code' })).status, 403);
  const auth = { authorization: 'Bearer ' + token };
  assert.equal((await f.request('GET', '/v1/state', undefined, auth)).status, 200);
  assert.equal((await f.request('POST', '/v1/pair', { code: rotated.code })).status, 200);
  await f.gateway.revokeDevice(before[0].id);
  assert.equal((await f.request('GET', '/v1/state', undefined, auth)).status, 401);
  assert.equal(f.gateway.listDevices().length, 1);
});

test('browser-origin pairing is rejected and pairing expires/rate-limits', async t => {
  const f = await fixture(t);
  assert.equal((await f.request('POST', '/v1/pair', { code: 'test-pairing-code' }, { origin: 'https://example.com' })).status, 403);
  for (let i = 0; i < 5; i++) assert.equal((await f.request('POST', '/v1/pair', { code: 'wrong' })).status, 403);
  assert.equal((await f.request('POST', '/v1/pair', { code: 'test-pairing-code' })).status, 429);
  const expired = await fixture(t, { pairingTtlMs: 0 });
  assert.equal((await expired.request('POST', '/v1/pair', { code: 'test-pairing-code' })).status, 403);
});

test('duplicate and concurrent command retries execute once; changed payload cannot reuse an ID', async t => {
  const f = await fixture(t); const token = await f.pair();
  const headers = { authorization: `Bearer ${token}`, 'idempotency-key': 'test-operation-00001' };
  const command = { threadId: 'allowed-chat', op: 'start', text: 'hello' };
  const [a, b] = await Promise.all([f.request('POST', '/v1/command', command, headers), f.request('POST', '/v1/command', command, headers)]);
  assert.equal(a.status, 200); assert.deepEqual(a, b); assert.equal(f.bridge.count, 1);
  assert.equal((await f.request('POST', '/v1/command', { ...command, text: 'changed' }, headers)).status, 409);
  assert.equal((await f.request('POST', '/v1/command', { ...command, threadId: 'private-chat' }, headers)).status, 403);
  assert.equal((await f.request('POST', '/v1/command', { ...command, op: 'shell' }, headers)).status, 400);
  assert.equal(f.bridge.count, 1);
});

test('new chat receipts require the same device, creation target, operation and current chat access', async t => {
  let clock=1000;
  const f=await fixture(t,{idempotencyTtlMs:5000,now:()=>clock});
  const key='create-receipt-00001';
  const headers={authorization:'Bearer '+await f.pair(),'idempotency-key':key};
  const other={...headers,authorization:'Bearer '+await f.pair()};
  const receipt=(auth=headers,target='workspaceId=p%2B1')=>
    f.request('GET','/v1/threads/new/receipt?'+target,undefined,auth);
  const body={workspaceId:'p+1'};
  const started=Promise.withResolvers(), finish=Promise.withResolvers();
  let writes=0;
  f.bridge.allowSelectedChats=true;
  f.bridge.chatCreator={};
  f.bridge.hasThread=id=>['allowed-chat','new'].includes(id);
  f.bridge.createThread=()=>{ writes++; started.resolve(); return finish.promise; };
  assert.equal((await receipt({})).status,401);
  assert.equal((await receipt(headers,'')).status,400);
  assert.equal((await receipt()).data.state,'unknown');
  const post=f.request('POST','/v1/threads/new',body,headers);
  await started.promise;
  try {
    assert.equal((await receipt()).data.state,'pending');
    assert.equal((await receipt(other)).data.state,'unknown');
    assert.equal((await receipt(headers,'baseThreadId=p%2B1')).data.state,'unknown');
    assert.equal((await receipt(headers,'workspaceId=other')).data.state,'unknown');
    assert.equal((await f.request('GET','/v1/command/receipt?threadId=allowed-chat',undefined,headers)).data.state,'unknown');
  } finally { finish.resolve({id:'new',name:'New'}); }
  const result=await post;
  assert.equal(result.status,200);
  assert.deepEqual((await receipt()).data,{state:'complete',id:key,result:result.data});
  assert.equal((await f.request('POST','/v1/threads/new',body,headers)).status,200);
  f.bridge.hasThread=()=>false;
  assert.equal((await receipt()).status,403);
  const duplicate = await f.request('POST','/v1/threads/new',body,headers);
  assert.equal(duplicate.status,403);
  assert.equal(duplicate.data.reason,'OUTCOME_UNCONFIRMED');
  assert.equal(duplicate.data.id,undefined);
  clock+=5000;
  assert.equal((await receipt()).data.state,'unknown');
  assert.equal(writes,1);
});

test('slow chat and model writes can acknowledge pending, then return the exact result through reads', async t => {
  const f=await fixture(t);
  const token=await f.pair();
  const created=Promise.withResolvers(), model=Promise.withResolvers();
  let writes=0;
  f.bridge.allowSelectedChats=true;
  f.bridge.chatCreator={};
  f.bridge.hasThread=()=>true;
  f.bridge.createThread=()=>{ writes++; return created.promise; };
  f.bridge.command=()=>{ writes++; return model.promise; };
  const headers=id=>({authorization:'Bearer '+token,'idempotency-key':id,prefer:'respond-async'});
  const chatKey='create-pending-00001', modelKey='model-pending-00001';
  const chat=f.request('POST','/v1/threads/new',{baseThreadId:'allowed-chat'},headers(chatKey));
  const change=f.request('POST','/v1/command',{threadId:'allowed-chat',op:'model',model:'m',effort:'high'},headers(modelKey));
  try {
    await Promise.race([Promise.all([chat,change]).then(([a,b])=>{
      assert.equal(a.status,202);
      assert.equal(b.status,202);
      assert.deepEqual(a.data,{state:'pending',id:chatKey});
      assert.deepEqual(b.data,{state:'pending',id:modelKey});
    }),delay(3500,undefined,{ref:false}).then(()=>assert.fail('pending acknowledgement blocked'))]);
  } finally {
    created.resolve({id:'new',name:'New'});
    model.reject(Object.assign(Error('模型设置回执尚未确认'),{reason:'OUTCOME_UNCONFIRMED'}));
  }
  const result=await f.request('GET','/v1/threads/new/receipt?baseThreadId=allowed-chat',undefined,headers(chatKey));
  assert.equal(result.data.result.id,'new');
  const failure=await f.request('GET','/v1/command/receipt?threadId=allowed-chat',undefined,headers(modelKey));
  assert.equal(failure.status,409);
  assert.equal(failure.data.reason,'OUTCOME_UNCONFIRMED');
  assert.equal(writes,2);
});

test('new chat receipt failures preserve explicit rejection and never repeat creation', async t => {
  const f=await fixture(t);
  const headers={authorization:'Bearer '+await f.pair(),'idempotency-key':'rejected-chat-00001'};
  let writes=0;
  f.bridge.allowSelectedChats=true;
  f.bridge.chatCreator={};
  f.bridge.createThread=async()=>{ writes++; throw Error('拒绝创建'); };
  const create=()=>f.request('POST','/v1/threads/new',{workspaceId:'p'},headers);
  assert.equal((await create()).status,409);
  const receipt=await f.request('GET','/v1/threads/new/receipt?workspaceId=p',undefined,headers);
  assert.equal(receipt.status,409);
  assert.deepEqual(receipt.data,{error:'拒绝创建'});
  assert.equal((await create()).status,409);
  assert.equal(writes,1);
});

test('a late chat receipt and duplicate lookup respect a newer selection', async t => {
  const f=await fixture(t);
  const headers={authorization:'Bearer '+await f.pair(),'idempotency-key':'late-create-key-0001'};
  const started=Promise.withResolvers(), finish=Promise.withResolvers();
  f.bridge.allowSelectedChats=true;
  f.bridge.chatCreator={};
  f.bridge.snapshot=()=>[{id:'new',turns:[]},{id:'allowed-chat',turns:[]},{id:'other',turns:[]}];
  f.bridge.openThread=async id=>assert.ok(['other','allowed-chat'].includes(id));
  f.bridge.createThread=()=>{ f.bridge.count++; started.resolve(); return finish.promise; };
  const create=()=>f.request('POST','/v1/threads/new',{workspaceId:'p'},headers);
  const select=async threadId=>assert.equal((await f.request('POST','/v1/select',{threadId},headers)).status,200);
  await select('allowed-chat');
  const post=create();
  await started.promise;
  const receipt=f.request('GET','/v1/threads/new/receipt?workspaceId=p',undefined,{...headers,prefer:'wait=3'});
  try {
    await select('other');
    await select('allowed-chat');
  } finally { finish.resolve({id:'new',name:'New'}); }
  assert.equal((await post).status,200);
  assert.equal((await receipt).data.result.id,'new');
  assert.equal((await create()).data.id,'new');
  const state=await f.request('GET','/v1/state',undefined,headers);
  assert.equal(state.data.threads[0].id,'allowed-chat');
  assert.equal(f.bridge.count,1);
});

test('receipt waits recheck authorization before disclosing a completed model operation', async t => {
  const f=await fixture(t);
  const headers={authorization:'Bearer '+await f.pair(),'idempotency-key':'pending-model-key-01'};
  const started=Promise.withResolvers(), finish=Promise.withResolvers(), checking=Promise.withResolvers();
  f.bridge.command=()=>{ f.bridge.count++; started.resolve(); return finish.promise; };
  const post=f.request('POST','/v1/command',{threadId:'allowed-chat',op:'model',model:'m',effort:'high'},headers);
  await started.promise;
  let allowed=true;
  f.bridge.hasThread=()=>{ checking.resolve(); return allowed; };
  const receipt=f.request('GET','/v1/command/receipt?threadId=allowed-chat',undefined,{...headers,prefer:'wait=3'});
  await checking.promise;
  allowed=false;
  finish.resolve({accepted:true});
  const response=await post;
  assert.equal(response.status,403);
  assert.equal(response.data.reason,'OUTCOME_UNCONFIRMED');
  assert.equal(response.data.accepted,undefined);
  assert.equal((await receipt).status,403);
  assert.equal(f.bridge.count,1);
});

test('device revocation after dispatch hides a model result without claiming rejection', async t => {
  const f = await fixture(t);
  const headers = {authorization:'Bearer '+await f.pair(),'idempotency-key':'dispatched-model-key-01',prefer:'respond-async'};
  f.bridge.command = async () => {
    f.bridge.count++;
    await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);
    return {accepted:true};
  };
  const response = await f.request('POST','/v1/command',
    {threadId:'allowed-chat',op:'model',model:'m',effort:'high'},headers);
  assert.equal(response.status,401);
  assert.equal(response.data.reason,'OUTCOME_UNCONFIRMED');
  assert.equal(response.data.accepted,undefined);
  assert.equal(f.bridge.count,1);
});

test('receipt lookup is read-only, scoped, and distinguishes pending, complete and expired actions', async t => {
  let clock = 1000;
  const f = await fixture(t, { idempotencyTtlMs: 5000, now: () => clock });
  const key = 'receipt-key-00000001';
  const headers = { authorization: 'Bearer ' + await f.pair(), 'idempotency-key': key };
  const other = { ...headers, authorization: 'Bearer ' + await f.pair() };
  const receipt = (auth = headers, thread = 'allowed-chat') =>
    f.request('GET', '/v1/command/receipt?threadId=' + thread, undefined, auth);
  assert.equal((await receipt({})).status, 401);
  assert.equal((await receipt({authorization:headers.authorization})).status, 400);
  assert.equal((await receipt()).data.state, 'unknown');
  const started = Promise.withResolvers(), finish = Promise.withResolvers();
  f.bridge.command = () => { f.bridge.count++; started.resolve(); return finish.promise; };
  const post = f.request('POST', '/v1/command', {threadId:'allowed-chat',op:'steer',text:'test'}, headers);
  await started.promise;
  try { assert.equal((await receipt()).data.state, 'pending'); }
  finally { finish.resolve({ accepted: true, messageId: 'expected' }); }
  const actual = await post;
  assert.deepEqual((await receipt()).data, {state:'complete',id:key,result:actual.data});
  assert.deepEqual((await receipt(other)).data, {state:'unknown'});
  assert.equal((await receipt(headers, 'not-authorized')).status, 403);
  f.bridge.hasThread = () => true;
  assert.deepEqual((await receipt(headers, 'different')).data, {state:'unknown'});
  clock += 5000;
  assert.deepEqual((await receipt()).data, {state:'unknown'});
  await f.request('DELETE', '/v1/session', undefined, headers);
  assert.equal((await receipt()).status, 401);
  assert.equal(f.bridge.count, 1);
});

test('uncertain failures are cached and never replayed automatically', async t => {
  const f = await fixture(t); const token = await f.pair();
  f.bridge.command = async () => { f.bridge.count++; throw new Error('uncertain transport timeout'); };
  const headers = { authorization: `Bearer ${token}`, 'idempotency-key': 'test-operation-00002' };
  const command = { threadId: 'allowed-chat', op: 'start', text: 'hello' };
  assert.equal((await f.request('POST', '/v1/command', command, headers)).status, 409);
  assert.equal((await f.request('POST', '/v1/command', command, headers)).status, 409);
  assert.equal((await f.request('GET', '/v1/command/receipt?threadId=allowed-chat', undefined, headers)).status, 409);
  assert.equal(f.bridge.count, 1);
});

test('long poll wakes on state changes; revoked sessions lose access', async t => {
  const f = await fixture(t); const token = await f.pair(); const headers = { authorization: `Bearer ${token}` };
  const state = await f.request('GET', '/v1/state', undefined, headers);
  const waiting = f.request('GET', `/v1/state?after=${state.data.version}`, undefined, headers);
  await new Promise(resolve => setTimeout(resolve, 50)); f.bridge.emit('changed');
  const next = await waiting; assert.equal(next.data.version, state.data.version + 1);
  assert.equal((await f.request('DELETE', '/v1/session', undefined, headers)).status, 200);
  assert.equal((await f.request('GET', '/v1/state', undefined, headers)).status, 401);
});

test('bridge enforces live approval identity, offered choices, and single submission', async () => {
  const bridge = new DesktopBridge([{ id: 'allowed-chat' }]);
  let count = 0;
  bridge.client = { initialized: true, replyCommandApproval: async () => { count++; } };
  const entry = bridge.entries.get('allowed-chat'); entry.ready = true; entry.owner = 'owner';
  entry.store.apply({ type: 'snapshot', revision: 1, conversationState: { turns: [{ turnId: 'turn-1', status: 'inProgress', items: [] }],
    requests: [{ id: 15, type: 'commandExecutionApproval', params: { availableDecisions: ['accept', 'cancel'], command: 'echo hello' } }] } });
  await assert.rejects(bridge.command('private-chat', { op: 'approve', requestId: 15, decision: 'accept' }), /未就绪/);
  await assert.rejects(bridge.command('allowed-chat', { op: 'approve', requestId: 14, decision: 'accept' }), /失效/);
  await assert.rejects(bridge.command('allowed-chat', { op: 'approve', requestId: 15, decision: 'decline' }), /选项/);
  await assert.rejects(bridge.command('allowed-chat', { op: 'approve', turnId: 'previous-turn', requestId: 15, decision: 'accept' }), /轮次/);
  await bridge.command('allowed-chat', { op: 'approve', requestId: 15, decision: 'accept' });
  await assert.rejects(bridge.command('allowed-chat', { op: 'approve', requestId: 15, decision: 'cancel' }), /已提交/);
  assert.equal(count, 1);
  await assert.rejects(bridge.command('allowed-chat', { op: 'interrupt', turnId: 'old-turn' }), /变化/);
});

async function workspaceFixture(t, options = {}) {
  const parent = await computerFixture(t), root = join(parent,'Projects');
  await mkdir(root);
  const writes = [];
  const workspaceClient = {
    runSession(_name, _label, perform) {
      return perform(async (method, params) => {
        writes.push({method,params});
        return {project:{id:'private-id',...params}};
      });
    },
  };
  const f = await fixture(t, {workspaceClient,...options});
  const auth = {authorization:'Bearer '+await f.pair(),'idempotency-key':'workspace-request-01'};
  const {id:device,workspaceSession} = f.gateway.listDevices().at(-1);
  const grant = () => f.gateway.grantWorkspace(device,root,workspaceSession);
  const catalog = async (headers=auth) => (await f.request('GET','/v1/threads',undefined,headers)).data;
  const post = (input, headers=auth) => f.request('POST','/v1/workspaces/new',input,headers);
  const receipt = (headers=auth) => f.request('GET','/v1/workspaces/receipt',undefined,headers);
  return {...f,parent,root,writes,workspaceClient,auth,device,grant,catalog,post,receipt};
}

test('workspace creation is off by default, rejects direct and unknown admission, and never persists a grant', async t => {
  const devices = [true,undefined].map((direct,i) => ({
    name:'test',tokenHash:createHash('sha256').update(String(i)).digest('hex'),createdAt:1,direct,
  }));
  const f = await workspaceFixture(t,{devices});
  f.bridge.allowSelectedChats = true;
  f.bridge.chatCreator = f.workspaceClient;
  assert.equal((await f.catalog()).canCreateThreads,true);
  assert.equal((await f.catalog()).workspaceRoots,undefined);
  assert.equal((await f.post({},{})).status,401);
  assert.equal((await f.post({})).status,403);
  for (const row of f.gateway.listDevices().slice(0,2)) {
    assert.equal(row.workspaceSession,undefined);
    await assert.rejects(f.gateway.grantWorkspace(row.id,f.root),{status:403});
  }
  f.bridge.allowSelectedChats = false;
  const root = await f.grant();
  await assert.rejects(f.grant(),{status:409});
  const catalog = await f.catalog();
  assert.deepEqual(catalog.workspaceRoots,[{id:root.id,name:'Projects'}]);
  assert.equal(catalog.canCreateWorkspaces,true);
  assert.equal(catalog.canCreateThreads,false);
  assert.equal(JSON.stringify(catalog).includes(f.parent),false);
  const second = {...f.auth,authorization:'Bearer '+await f.pair()};
  assert.equal((await f.catalog(second)).canCreateWorkspaces,undefined);
  assert.equal((await f.post({rootId:root.id,name:'other'},second)).status,403);
  assert.equal(JSON.stringify(f.saved).includes(root.id),false);
  const restarted = await fixture(t,{devices:f.saved.at(-1),workspaceClient:f.workspaceClient});
  assert.equal((await restarted.request('GET','/v1/threads',undefined,f.auth)).data.workspaceRoots,undefined);
  const staleSession = f.gateway.listDevices().find(row=>row.id===f.device).workspaceSession;
  await assert.rejects(restarted.gateway.grantWorkspace(f.device,f.root,staleSession),{status:409});
  assert.deepEqual(await readdir(f.root),[]);
});

test('workspace HTTPS writes validate the exact shape, share a pending operation and confirm the sidebar separately', async t => {
  let clock = 1;
  const f = await workspaceFixture(t,{idempotencyTtlMs:1000,now:()=>clock});
  const {id:rootId} = await f.grant(), input = {rootId,name:'示例'};
  for (const invalid of [{...input,path:f.root},{...input,operation:'other'},{...input,name:'../bad'}])
    assert.equal((await f.post(invalid)).status,400);
  assert.equal((await f.post({...input,rootId:f.root})).status,403);
  assert.equal((await f.post(input,{authorization:f.auth.authorization})).status,400);
  assert.equal((await f.receipt()).data.state,'unknown');
  const entered = Promise.withResolvers(), ready = Promise.withResolvers();
  const run = f.workspaceClient.runSession;
  f.workspaceClient.runSession = async (...args) => { entered.resolve(); await ready.promise; return run(...args); };
  f.bridge.allowSelectedChats = true;
  f.bridge.chatCreator = f.workspaceClient;
  f.bridge.refreshCatalog = async ({force}) => {
    assert.equal(force,true);
    f.bridge.historyReader = {desktopWorkspaceCatalog:true,workspaces:new Map([
      ['public',{id:'public',nativeId:'private-id',name:input.name,rootPaths:[join(f.root,input.name)]}],
    ])};
    return true;
  };
  const first = f.post(input);
  await entered.promise;
  const second = f.post({name:input.name,rootId});
  try {
    assert.equal((await f.receipt()).data.state,'pending');
    assert.equal((await f.post({...input,name:'Other'})).status,409);
  } finally { ready.resolve(); }
  const expected = {directoryCreated:true,projectRegistered:true,sidebarVisible:true,workspaceId:'public'};
  for (const response of await Promise.all([first,second])) assert.deepEqual(response.data,expected);
  clock += 2000;
  assert.deepEqual((await f.receipt()).data,{state:'complete',id:f.auth['idempotency-key'],result:expected});
  assert.deepEqual((await f.post(input)).data,expected);
  assert.equal((await f.post(input,{...f.auth,'idempotency-key':'workspace-request-02'})).status,409);
  assert.deepEqual(f.writes.map(row=>row.method),['project/create']);
  assert.deepEqual(await readdir(f.root),[input.name]);
});

test('workspace registration is not proof of desktop visibility or chat access', async t => {
  const f = await workspaceFixture(t);
  const {id:rootId} = await f.grant();
  f.bridge.historyReader = {workspaces:new Map(),desktopWorkspaceCatalog:true};
  f.bridge.refreshCatalog = async () => true;
  for (const [index,sidebarVisible] of [false,true,null].entries()) {
    if (index===1) f.bridge.historyReader.workspaces.set('secret',{id:'secret',nativeId:'private-id'});
    if (index===2) f.bridge.refreshCatalog = async () => { throw Error(f.root); };
    const result = await f.post({rootId,name:`Notes${index}`},{...f.auth,'idempotency-key':`new-workspace-test-${index}`});
    assert.deepEqual(result.data,{directoryCreated:true,projectRegistered:true,sidebarVisible});
  }
});

test('a stalled sidebar cannot hold a confirmed workspace receipt or replay the native write', {timeout:8000}, async t => {
  const f = await workspaceFixture(t);
  const {id:rootId} = await f.grant(), input = {rootId,name:'Slow'};
  const refresh = Promise.withResolvers();
  f.bridge.refreshCatalog = () => refresh.promise;
  try {
    const result = await f.post(input);
    assert.deepEqual(result.data,{directoryCreated:true,projectRegistered:true,sidebarVisible:null});
    assert.deepEqual((await f.receipt()).data.result,result.data);
    assert.equal(f.writes.length,1);
  } finally { refresh.resolve(true); }
});

test('workspace receipts are separate from chat capacity and disappear when a phone unpairs itself', async t => {
  const f = await workspaceFixture(t,{maxIdempotencyEntries:1});
  const {id:rootId} = await f.grant();
  const input = {rootId,name:'Project'};
  assert.equal((await f.post(input)).status,200);
  const other = {authorization:'Bearer '+await f.pair(),'idempotency-key':'other-phone-request-01'};
  const command = headers => f.request('POST','/v1/command',{threadId:'allowed-chat',op:'start',text:'ok'},headers);
  assert.equal((await command(f.auth)).status,409);
  assert.equal((await command(other)).status,200);
  assert.equal((await command({...other,'idempotency-key':'other-phone-request-02'})).status,200);
  assert.equal((await f.receipt()).data.state,'complete');
  assert.equal((await f.post(input)).status,200);
  assert.equal(f.writes.length,1);
  assert.equal((await f.request('DELETE','/v1/session',undefined,f.auth)).status,200);
  assert.equal((await f.receipt()).status,401);
  assert.equal((await command(other)).status,200);
});

test('an unknown workspace registration stays read-only even if the directory moves and normal receipts expire', async t => {
  let clock = 1;
  const f = await workspaceFixture(t,{idempotencyTtlMs:1,now:()=>clock});
  const {id:rootId} = await f.grant(), input = {rootId,name:'Pending'};
  let count = 0;
  f.workspaceClient.runSession = (_,__,perform) => perform(async () => {count++; throw Error(f.root);});
  const first = await f.post(input);
  assert.equal(first.status,409);
  assert.equal(first.data.directoryCreated,true);
  assert.equal(first.data.projectRegistered,null);
  assert.equal(JSON.stringify(first.data).includes(f.root),false);
  await rename(join(f.root,input.name),join(f.root,'moved'));
  clock += 100;
  assert.deepEqual((await f.receipt()).data,first.data);
  assert.deepEqual((await f.post(input)).data,first.data);
  assert.equal(count,1);
  assert.deepEqual(await readdir(f.root),['moved']);
});

test('revoking a workspace or device cancels pending creation even after authorizing the same parent again', async t => {
  for (const deviceRevoked of [true,false]) {
    const f = await workspaceFixture(t);
    const {id:rootId} = await f.grant(), input = {rootId,name:'stale'};
    const entered = Promise.withResolvers(), ready = Promise.withResolvers(), run = f.workspaceClient.runSession;
    f.workspaceClient.runSession = async (...args) => {entered.resolve(); await ready.promise; return run(...args);};
    const pending = f.post(input);
    await entered.promise;
    try {
      if (deviceRevoked) await f.gateway.revokeDevice(f.device);
      else {
        f.gateway.revokeWorkspace(f.device,rootId);
        assert.equal((await f.receipt()).status,403);
        assert.notEqual((await f.grant()).id,rootId);
        assert.throws(()=>f.gateway.revokeWorkspace(f.device,rootId),{status:409});
        assert.equal((await f.receipt()).data.state,'unknown');
      }
    } finally { ready.resolve(); }
    assert.equal((await pending).status,403);
    assert.equal((await f.post(input)).status,deviceRevoked ? 401 : 403);
    assert.deepEqual(await readdir(f.root),[]);
    assert.equal(f.writes.length,0);
  }
});

test('workspace choices expose only authorized labels; create is scoped, validated and idempotent', async t => {
  const f = await fixture(t);
  const headers = {authorization:'Bearer '+await f.pair(), 'idempotency-key':'new-workspace-chat-001'};
  f.bridge.historyReader = {workspaces:new Map([['p',{id:'p',name:'Empty',nativeId:'private',rootPaths:['D:/private']}]])};
  f.bridge.chatCreator = {};
  const choices = async () => (await f.request('GET','/v1/threads',undefined,headers)).data.workspaces;
  assert.deepEqual(await choices(), []);
  f.bridge.allowSelectedChats = true;
  assert.deepEqual(await choices(), [{id:'p',name:'Empty'}]);
  let calls = 0;
  f.bridge.hasThread = id => id==='created' || id==='allowed-chat';
  f.bridge.createThread = async (input, authorized) => {
    assert.equal(authorized(), true);
    assert.deepEqual(input,{workspaceId:'p'});
    calls++;
    return {id:'created',name:'New'};
  };
  const create = body => f.request('POST','/v1/threads/new',body,headers);
  for (const body of [{workspaceId:' '},{workspaceId:'p',cwd:'D:/other'},
    {baseThreadId:'t',workspaceId:42},{workspaceId:'p',baseThreadId:'t'}]) {
    assert.equal((await create(body)).status, 400);
  }
  assert.equal((await create({workspaceId:'p'})).status,200);
  assert.equal((await create({workspaceId:'p'})).status,200);
  assert.equal((await create({workspaceId:'other'})).status,409);
  assert.equal(calls,1);
});

test('revocation during a catalog refresh cannot return workspace labels', async t => {
  const f = await fixture(t);
  const headers = {authorization:'Bearer '+await f.pair()};
  f.bridge.catalog = async () => {
    await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);
    return [];
  };
  assert.equal((await f.request('GET','/v1/threads',undefined,headers)).status,401);
});

test('catalog and selection require pairing and never accept an arbitrary thread ID', async t => {
  const f = await fixture(t);
  assert.equal((await f.request('GET', '/v1/threads')).status, 401);
  assert.equal((await f.request('POST', '/v1/select', { threadId: 'allowed-chat' })).status, 401);
  const token = await f.pair(), headers = { authorization: `Bearer ${token}` };
  assert.equal((await f.request('GET', '/v1/threads', undefined, headers)).data.threads[0].id, 'allowed-chat');
  assert.equal((await f.request('POST', '/v1/select', { threadId: 'arbitrary-private-id' }, headers)).status, 403);
  assert.equal((await f.request('POST', '/v1/select', { threadId: 'allowed-chat' }, headers)).status, 200);
  assert.equal(f.bridge.count, 0);
});

test('background chat history requires pairing and validates catalog membership',async t=>{
  const f=await fixture(t);f.bridge.history=async id=>{if(id!=='allowed-chat')throw Error('聊天不在可同步列表中');return {id,ready:false,historyReady:true,turns:[]};};
  assert.equal((await f.request('GET','/v1/history?threadId=allowed-chat')).status,401);
  const token=await f.pair(),headers={authorization:'Bearer '+token};
  assert.equal((await f.request('GET','/v1/history?threadId=allowed-chat',undefined,headers)).data.thread.historyReady,true);
  assert.equal((await f.request('GET','/v1/history?threadId=unknown',undefined,headers)).status,403);
});

test('paged history authorizes older SVG and HTML previews only for the requesting device and open chat', async t => {
  const root = await mkdtemp(join(tmpdir(), 'gateway-history-'));
  t.after(() => rm(root, {recursive:true, force:true}));
  const svg = '<svg xmlns="http://www.w3.org/2000/svg"/>';
  const html = '<img src="chart.svg">';
  await writeFile(join(root, 'chart.svg'), svg);
  await writeFile(join(root, 'index.html'), html);
  const turns = Array.from({length:51}, (_, i) => ({id:`turn-${i}`, items:[], status:'completed'}));
  turns[0].items.push({id:'answer', type:'agentMessage', text:'[chart](chart.svg) [page](index.html)'});
  const reader = new HistoryReader();
  reader.threadDirectories = new Map([['chat', root], ['other', root]]);
  reader.connect = async () => {};
  reader.request = async (method, {threadId, cursor, limit}) => {
    assert.equal(method, 'thread/turns/list');
    assert.equal(threadId, 'chat');
    const end = cursor ? turns.findIndex(turn => turn.id === cursor) : turns.length;
    const start = Math.max(0, end - limit);
    return {data:turns.slice(start, end).reverse(), nextCursor:start ? turns[start].id : null};
  };
  const bridge = new DesktopBridge([{id:'chat'}, {id:'other'}], {historyReader:reader});
  t.after(() => bridge.close());
  bridge.entries.get('chat').history = await reader.turns('chat');
  assert.equal(bridge.thread('chat').turns[0].id, 'turn-1');
  const f = await fixture(t, {bridge});
  const auth = {authorization:'Bearer ' + await f.pair()};
  const second = {authorization:'Bearer ' + await f.pair()};
  const get = (path, headers = auth) => f.request('GET', path, undefined, headers);
  const file = (id, threadId = 'chat') => `/v1/file?threadId=${threadId}&id=${id}`;
  assert.equal((await get(file(fileReference('chart.svg').id))).status, 403);
  let page;
  do {
    const cursor = page?.nextCursor || '';
    const result = await get('/v1/history?paged=1&threadId=chat&limit=15&cursor=' + cursor);
    assert.equal(result.status, 200);
    page = result.data.thread;
  } while (page.nextCursor);
  const [chart, index] = page.turns[0].timeline[0].files;
  const asset = file(index.id) + '&asset=chart.svg';
  assert.equal((await get(file(chart.id))).data.toString(), svg);
  assert.equal((await get(file(index.id))).data.toString(), html);
  assert.equal((await get(asset)).data.toString(), svg);
  assert.equal((await get(file(index.id) + '&asset=../chart.svg')).status, 403);
  assert.equal((await get(file(chart.id), second)).status, 403);
  assert.equal((await get(asset, second)).status, 403);
  assert.equal((await get(file(chart.id, 'other'))).status, 403);
  assert.equal(bridge.thread('chat').turns.length, 50);

  turns[0].items[0].text = '[page](index.html)';
  assert.equal((await get(file(chart.id))).status, 403);
  reader.threadDirectories.set('chat', join(root, 'moved'));
  assert.equal((await get(asset)).status, 403);
  reader.threadDirectories.set('chat', root);
  bridge.dropEntry('chat');
  assert.equal((await get(file(index.id))).status, 403);
  bridge.entries.set('chat', {...bridge.entries.get('other'), id:'chat'});
  assert.equal((await get(file(index.id))).status, 403);
});

test('file bytes require pairing and an exact file reference in the authorized chat',async t=>{
  const root=await mkdtemp(join(tmpdir(),'gateway-file-'));t.after(()=>rm(root,{recursive:true,force:true}));await writeFile(join(root,'result.txt'),'preview');
  const f=await fixture(t),ref=fileReference(join(root,'result.txt'));
  f.bridge.snapshot=()=>[{id:'allowed-chat',turns:[{timeline:[{files:[ref]}]}]}];
  const route='/v1/file?threadId=allowed-chat&id='+ref.id;
  assert.equal((await f.request('GET',route)).status,401);
  const token=await f.pair(),headers={authorization:'Bearer '+token};
  assert.equal((await f.request('GET',route,undefined,headers)).data.toString(),'preview');
  assert.equal((await f.request('GET','/v1/file?threadId=other&id='+ref.id,undefined,headers)).status,403);
  assert.equal((await f.request('GET','/v1/file?threadId=allowed-chat&id=unknown&path='+encodeURIComponent(join(root,'result.txt')),undefined,headers)).status,403);
  await f.gateway.revokeDevice(f.gateway.listDevices()[0].id);assert.equal((await f.request('GET',route,undefined,headers)).status,401);
});

test('idempotency cache evicts settled entries via LRU and TTL instead of locking up', async t => {
  let clock = 1000;
  const f = await fixture(t, { maxIdempotencyEntries: 2, idempotencyTtlMs: 5000, now: () => clock });
  const token = await f.pair();
  const cmd = (text, id) => f.request('POST', '/v1/command', { threadId: 'allowed-chat', op: 'start', text }, { authorization: `Bearer ${token}`, 'idempotency-key': id });
  assert.equal((await cmd('one', 'idem-lru-key-00001')).status, 200);
  assert.equal((await cmd('two', 'idem-lru-key-00002')).status, 200);
  // Touch key 1 so key 2 becomes oldest settled entry.
  assert.equal((await cmd('one', 'idem-lru-key-00001')).status, 200);
  assert.equal(f.bridge.count, 2);
  // Adding key 3 evicts key 2 instead of returning 429.
  assert.equal((await cmd('three', 'idem-lru-key-00003')).status, 200);
  assert.equal(f.bridge.count, 3);
  // Key 1 is still cached and deduplicated; key 2 was evicted so reusing it re-executes.
  assert.equal((await cmd('one', 'idem-lru-key-00001')).status, 200);
  assert.equal(f.bridge.count, 3);
  clock += 6000;
  // After TTL expires, key 1 can be reused cleanly.
  assert.equal((await cmd('one', 'idem-lru-key-00001')).status, 200);
  assert.equal(f.bridge.count, 4);
});

test('long chat commands preserve Unicode tails and deduplicate only identical payloads', async t => {
  const f = await fixture(t);
  const authorization = 'Bearer ' + await f.pair();
  const calls = [];
  f.bridge.command = async (_, input) => { calls.push(input); return { accepted: true }; };
  const text = '  ' + '文'.repeat(15997) + '\u{20000}' + '长文\r\n'.repeat(3000) + '尾部\n  ';
  for (const op of ['start', 'steer', 'queue', 'queue-edit', 'history-edit']) {
    const body = {threadId:'allowed-chat', op, text};
    if (op === 'queue-edit') body.messageId = 'q1';
    if (op === 'history-edit') Object.assign(body, {messageId:'u',turnId:'t',latestTurnId:'tip',confirmReplace:true});
    const headers = { authorization, 'idempotency-key': `long-command-test-${op}` };
    const post = patch => f.request('POST','/v1/command',{...body,...patch},headers);
    const before = calls.length;
    for (const invalid of [' '.repeat(16001), null, 1]) assert.equal((await post({text:invalid})).status,400);
    assert.equal((await post({threadId:'unauthorized'})).status,403);
    const pair = await Promise.all([post(),post()]);
    assert.deepEqual(pair.map(r => r.status), [200,200], op);
    assert.equal((await post({text:text + 'X'})).status,409);
    assert.equal(calls.length, before + 1);
    assert.deepEqual(calls.at(-1), body);
  }
});

test('command endpoint bounds raw JSON body size with maxCommandBytes', async t => {
  const f = await fixture(t, { maxCommandBytes: 256 });
  const token = await f.pair();
  const res = await f.request('POST', '/v1/command', { threadId: 'allowed-chat', op: 'start', text: 'a'.repeat(300) }, { authorization: `Bearer ${token}`, 'idempotency-key': 'oversize-command-0001' });
  assert.equal(res.status, 413);
  assert.equal(f.bridge.count, 0);
});

test('thread management endpoints validate payloads, enforce idempotency, and clear deleted selections', async t => {
  const f = await fixture(t);
  const ops = [];
  let seenHistoryLimit = 0;
  f.bridge.allowSelectedChats = true;
  f.bridge.chatCreator = {};
  f.bridge.renameThread = async (threadId, name) => { ops.push(['rename', threadId, name]); return { id: threadId, name: name.trim() }; };
  f.bridge.pinThread = async (threadId, pinned) => { ops.push(['pin', threadId, pinned]); return { id: threadId, pinned }; };
  f.bridge.archiveThread = async threadId => { ops.push(['archive', threadId]); return { id: threadId, archived: true }; };
  f.bridge.deleteThread = async threadId => { ops.push(['delete', threadId]); return { id: threadId, deleted: true }; };
  f.bridge.history = async (id, options = {}) => { seenHistoryLimit = options.limit ?? 10; return { id, ready: false, historyReady: true, turns: [] }; };

  assert.equal((await f.request('POST', '/v1/threads/rename', { threadId: 'allowed-chat', name: 'Renamed' }, { 'idempotency-key': 'thread-op-key-00001' })).status, 401);
  const token = await f.pair();
  const auth = { authorization: `Bearer ${token}` };

  const catalog = await f.request('GET', '/v1/threads', undefined, auth);
  assert.equal(catalog.status, 200);
  assert.equal(catalog.data.canManageThreads, true);

  assert.equal((await f.request('POST', '/v1/threads/rename', { threadId: 'allowed-chat', name: '   ' }, { ...auth, 'idempotency-key': 'thread-op-key-00001' })).status, 400);
  assert.equal((await f.request('POST', '/v1/threads/pin', { threadId: 'allowed-chat', pinned: 'yes' }, { ...auth, 'idempotency-key': 'thread-op-key-00001' })).status, 400);

  const renameHeaders = { ...auth, 'idempotency-key': 'thread-op-key-00002' };
  const [r1, r2] = await Promise.all([
    f.request('POST', '/v1/threads/rename', { threadId: 'allowed-chat', name: 'New Name' }, renameHeaders),
    f.request('POST', '/v1/threads/rename', { threadId: 'allowed-chat', name: 'New Name' }, renameHeaders),
  ]);
  assert.equal(r1.status, 200);
  assert.deepEqual(r1, r2);
  assert.equal(ops.filter(item => item[0] === 'rename').length, 1);

  assert.equal((await f.request('POST', '/v1/threads/pin', { threadId: 'allowed-chat', pinned: true }, { ...auth, 'idempotency-key': 'thread-op-key-00003' })).status, 200);
  assert.equal((await f.request('POST', '/v1/select', { threadId: 'allowed-chat' }, auth)).status, 200);
  assert.equal((await f.request('POST', '/v1/threads/archive', { threadId: 'allowed-chat' }, { ...auth, 'idempotency-key': 'thread-op-key-00004' })).status, 200);
  assert.equal((await f.request('POST', '/v1/threads/delete', { threadId: 'allowed-chat' }, { ...auth, 'idempotency-key': 'thread-op-key-00005' })).status, 200);

  const history = await f.request('GET', '/v1/history?threadId=allowed-chat&limit=50', undefined, auth);
  assert.equal(history.status, 200);
  assert.equal(seenHistoryLimit, 50);
  assert.deepEqual(ops.map(item => item[0]), ['rename', 'pin', 'archive', 'delete']);
});

test('command endpoint validates queue-edit and queue-send-now payloads', async t => {
  const f = await fixture(t);
  const commands = [];
  f.bridge.command = async (_id, command) => { commands.push(command); return { accepted: true }; };
  const token = await f.pair();
  const auth = { authorization: `Bearer ${token}` };

  assert.equal((await f.request('POST', '/v1/command', { threadId: 'allowed-chat', op: 'queue-edit', messageId: 'q1', text: '   ' }, { ...auth, 'idempotency-key': 'queue-op-key-00001' })).status, 400);
  assert.equal((await f.request('POST', '/v1/command', { threadId: 'allowed-chat', op: 'queue-send-now', messageId: '' }, { ...auth, 'idempotency-key': 'queue-op-key-00002' })).status, 400);
  assert.equal((await f.request('POST', '/v1/command', { threadId: 'allowed-chat', op: 'queue-edit', messageId: 'q1', text: 'updated' }, { ...auth, 'idempotency-key': 'queue-op-key-00003' })).status, 200);
  assert.equal((await f.request('POST', '/v1/command', { threadId: 'allowed-chat', op: 'queue-send-now', messageId: 'q1' }, { ...auth, 'idempotency-key': 'queue-op-key-00004' })).status, 200);
  assert.deepEqual(commands.map(c => c.op), ['queue-edit', 'queue-send-now']);
});


test('usage threadId scoping and prompt endpoints validate auth, scope, and idempotency', async t => {
  const f = await fixture(t);
  let seenUsageArgs = null;
  const promptCalls = [];
  f.bridge.usage = async (date, threadId) => { seenUsageArgs = { date, threadId }; return { available: true, tokenStats: { totalTokens: 10, currentThread: { threadId: threadId || '' } } }; };
  f.bridge.listPrompts = async () => ({ available: true, active: { enabled: false }, saved: [{ id: 'p1', title: '猫娘', content: '喵' }], builtin: [] });
  f.bridge.activatePrompt = async input => { promptCalls.push(['activate', input]); return { available: true, active: { enabled: true, templateId: input.id } }; };
  f.bridge.disablePrompt = async () => { promptCalls.push(['disable']); return { available: true, active: { enabled: false } }; };
  f.bridge.savePrompt = async input => { promptCalls.push(['save', input.title]); return { available: true, saved: [{ id: 'p2', title: input.title, content: input.content }] }; };
  f.bridge.deletePrompt = async input => { promptCalls.push(['delete', input.id]); return { available: true, saved: [] }; };

  assert.equal((await f.request('GET', '/v1/prompts')).status, 401);
  const token = await f.pair();
  const auth = { authorization: `Bearer ${token}` };

  assert.equal((await f.request('GET', '/v1/usage?threadId=unknown-chat', undefined, auth)).status, 403);
  const usageResp = await f.request('GET', '/v1/usage?threadId=allowed-chat', undefined, auth);
  assert.equal(usageResp.status, 200);
  assert.equal(seenUsageArgs.threadId, 'allowed-chat');

  const list = await f.request('GET', '/v1/prompts', undefined, auth);
  assert.equal(list.status, 200);
  assert.equal(list.data.saved[0].title, '猫娘');

  const actHeaders = { ...auth, 'idempotency-key': 'prompt-op-key-00001' };
  const [a1, a2] = await Promise.all([
    f.request('POST', '/v1/prompts/activate', { kind: 'saved', id: 'p1' }, actHeaders),
    f.request('POST', '/v1/prompts/activate', { kind: 'saved', id: 'p1' }, actHeaders),
  ]);
  assert.equal(a1.status, 200);
  assert.deepEqual(a1, a2);
  assert.equal(promptCalls.filter(c => c[0] === 'activate').length, 1);

  assert.equal((await f.request('POST', '/v1/prompts/save', { title: '新模板', content: '内容' }, { ...auth, 'idempotency-key': 'prompt-op-key-00002' })).status, 200);
  assert.equal((await f.request('POST', '/v1/prompts/disable', {}, { ...auth, 'idempotency-key': 'prompt-op-key-00003' })).status, 200);
  assert.equal((await f.request('POST', '/v1/prompts/delete', { id: 'p1' }, { ...auth, 'idempotency-key': 'prompt-op-key-00004' })).status, 200);
  assert.deepEqual(promptCalls.map(c => c[0]), ['activate', 'save', 'disable', 'delete']);
});
