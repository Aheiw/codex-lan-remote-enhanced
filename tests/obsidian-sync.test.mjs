import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,mkdir,writeFile,readFile,rm,readdir,realpath} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {configureVault,configureLocalRoute,liveSyncOptions} from '../scripts/configure-obsidian-sync.mjs';
import {createHash} from 'node:crypto';
import {forwardSync} from '../desktop/live-sync.mjs';
import {createServer,request} from 'node:http';
import {once} from 'node:events';
import {EventEmitter} from 'node:events';
import {createRequire} from 'node:module';
import {runInNewContext} from 'node:vm';

test('desktop loopback is vault-specific and only substitutes the exact configured origin',async t=>{
  const root=await mkdtemp(join(tmpdir(),'lan-obsidian-local-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const source=await readFile(new URL('../integrations/obsidian-note-guard/main.js',import.meta.url),'utf8');
  const require=createRequire(import.meta.url),module={};
  const calls=[];
  const open=function(...args){assert.equal(this,remote);calls.push(args);return true;};
  const remote={openCouchDBConnection:open};
  const plugin={manifest:{version:'1.0.53'},core:{services:{remote}}};
  const base=join(root,'CodexLAN');
  await mkdir(base);
  const vault=await realpath(root);
  const file=join(base,'obsidian-'+createHash('sha256').update(vault.toLowerCase()).digest('hex')+'.local.json');
  const processStub={pid:123,env:{LOCALAPPDATA:root}};
  runInNewContext(source,{module,Buffer,process:processStub,require:name=>name==='obsidian'?{Plugin:class{}}:require(name)});
  async function start(){
    const guard=new module.exports();
    guard.app={plugins:{plugins:{'obsidian-livesync':plugin}},vault:{adapter:{getBasePath:()=>vault}},workspace:{onLayoutReady(){}}};
    guard.addStatusBarItem=()=>({setText(){}});
    guard.manifest={version:'test'};
    await guard.onload();
    return guard;
  }
  const inactive=await start();
  assert.equal(remote.openCouchDBConnection,open);
  inactive.onunload();
  await writeFile(file,JSON.stringify({address:'10.5.6.7'}));
  const guard=await start();
  const options={private:'demo-only'};
  const urls=['http://10.5.6.7:5984/db%2Fnotes','http://10.5.6.7:59840/db','https://10.5.6.7:5984/db','http://10.5.6.7:5984@example.com/db','http://10.5.6.8:5984/db'];
  for(const url of urls)assert.equal(remote.openCouchDBConnection(url,options,false),true);
  assert.deepEqual(calls.map(row=>row[0]),['http://127.0.0.1:5984/db%2Fnotes',...urls.slice(1)]);
  assert.ok(calls.every(row=>row[1]===options&&row[2]===false));
  guard.onunload();
  assert.equal(remote.openCouchDBConnection,open);
  const deadline=Date.now()+2000;
  while(guard.reporting&&Date.now()<deadline)await new Promise(resolve=>setTimeout(resolve,10));
  assert.doesNotMatch(await readFile(file+'.status','utf8'),/demo-only|notes|10\.5/);
  if(process.env.LOCALAPPDATA)await assert.rejects(configureLocalRoute(root,'127.0.0.1'),/内网/);
});

test('isolated vault serializes repeated edits, preserves competing drafts and deduplicates conflict copies',async t=>{
  const root=await mkdtemp(join(tmpdir(),'lan-note-guard-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const file=join(root,'note.md');
  const source=await readFile(new URL('../integrations/obsidian-note-guard/main.js',import.meta.url),'utf8');
  const require=createRequire(import.meta.url);
  const module={};
  runInNewContext(source,{module,Buffer,require:name=>name==='obsidian'?{Plugin:class{}}:require(name)});
  const guard=new module.exports();
  const feed=new EventEmitter();
  feed.cancel=()=>feed.removeAllListeners();
  const db={localDatabase:{changes:()=>feed},getConflictedDoc:async(path,rev)=>({path,rev,data:'offline phone edit'})};
  let tail=Promise.resolve(),dirty=false,delegated=0;
  const original=async()=>{delegated++;};
  const storage={writeFileAuto:original,vaultAccess:{_writeOp:(_,fn)=>tail=tail.catch(()=>{}).then(fn)}};
  const plugin={manifest:{version:'1.0.53'},core:{storageAccess:storage,localDatabase:db}};
  guard.app={plugins:{plugins:{'obsidian-livesync':plugin}},workspace:{getLeavesOfType:()=>dirty?
    [{view:{file:{path:'note.md'},editor:{getValue:()=> 'local unsaved edit'}}}]:[]}};
  guard.label={setText(){}};
  // Match NoteGuard.onload even when Windows TEMP uses a short directory alias.
  guard.root=await realpath(root);
  guard.tick();
  const write=value=>storage.writeFileAuto('note.md',value,{mtime:Date.now()});
  await Promise.all(['first','second','third'].map(write));
  assert.equal(await readFile(file,'utf8'),'third');
  dirty=true;
  await assert.rejects(write('phone edit'),/冲突副本/);
  await assert.rejects(write('phone edit'),/冲突副本/);
  assert.equal(await readFile(file,'utf8'),'third');
  feed.emit('change',{doc:{path:'note.md',_conflicts:['2-test','2-test']}});
  // A staged .tmp can be the third entry before the conflict copy is published.
  const deadline=Date.now()+4000;
  let entries,copies;
  do{
    entries=await readdir(root);
    copies=entries.filter(name=>name.includes('冲突副本')&&name.endsWith('.md'));
    if(copies.length===2&&!entries.some(name=>name.endsWith('.tmp')))break;
    await new Promise(resolve=>setTimeout(resolve,10));
  }while(Date.now()<deadline);
  assert.equal(copies.length,2);
  assert.deepEqual((await Promise.all(copies.map(name=>readFile(join(root,name),'utf8')))).sort(),['offline phone edit','phone edit']);
  assert.equal((await readdir(root)).some(name=>name.endsWith('.tmp')),false);
  await storage.writeFileAuto('.obsidian/workspace.json','ignored',{mtime:Date.now()});
  assert.equal(delegated,1);
  guard.onunload();
  assert.equal(storage.writeFileAuto,original);
  assert.equal(feed.listenerCount('change'),0);
});

test('empty LiveSync conflict reads recover inline text only from the matching revision',async t=>{
  const root=await mkdtemp(join(tmpdir(),'lan-legacy-conflict-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const source=await readFile(new URL('../integrations/obsidian-note-guard/main.js',import.meta.url),'utf8');
  const require=createRequire(import.meta.url),module={};
  runInNewContext(source,{module,Buffer,require:name=>name==='obsidian'?{Plugin:class{}}:require(name)});
  const guard=new module.exports();
  const feed=new EventEmitter();
  feed.cancel=()=>feed.removeAllListeners();
  const requests=[];
  const local={changes:()=>feed,get:async(id,{rev})=>{
    requests.push([id,rev]);
    const raw={_id:id,_rev:rev,path:'note.md',type:'notes',data:'异地修改',size:12};
    if(rev==='1-wrong')return {...raw,path:'other.md'};
    if(rev==='1-chunks')return {...raw,type:'plain',children:['h:missing'],data:''};
    return raw;
  }};
  const db={localDatabase:local,getConflictedDoc:async(path,rev)=>({path,rev,data:''})};
  const storage={vaultAccess:{_writeOp(){}},writeFileAuto(){}};
  const plugin={manifest:{version:'1.0.53'},core:{storageAccess:storage,localDatabase:db}};
  guard.app={plugins:{plugins:{'obsidian-livesync':plugin}}};
  guard.label={setText(){}};
  guard.root=await realpath(root);
  guard.tick();
  t.after(()=>guard.onunload());
  const revisions=['1-wrong','1-chunks','1-legacy'];
  feed.emit('change',{doc:{_id:'legacy',path:'note.md',_conflicts:revisions}});
  const deadline=Date.now()+4000;
  let entries;
  do{
    await new Promise(resolve=>setTimeout(resolve,15));
    entries=await readdir(root);
  }while((!entries.length||entries.some(e=>e.endsWith('.tmp')))&&Date.now()<deadline);
  assert.deepEqual(requests,revisions.map(rev=>['legacy',rev]));
  assert.equal(entries.length,1);
  assert.match(entries[0],/冲突副本/);
  assert.equal(await readFile(join(root,entries[0]),'utf8'),'异地修改');
  assert.match(guard.failure,/冲突副本保存失败/);
});

test('note guard retries when LiveSync services are still starting',async t=>{
  const root=await mkdtemp(join(tmpdir(),'lan-note-guard-start-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const source=await readFile(new URL('../integrations/obsidian-note-guard/main.js',import.meta.url),'utf8');
  const require=createRequire(import.meta.url),module={};
  runInNewContext(source,{module,Buffer,require:name=>name==='obsidian'?{Plugin:class{}}:require(name)});
  const guard=new module.exports(),label={setText(value){this.value=value;}};
  guard.app={vault:{adapter:{getBasePath:()=>root}},workspace:{getLeavesOfType:()=>[]}};
  guard.label=label;guard.root=root;
  let ready=false,writeFileAuto=async()=>true;
  const storage={vaultAccess:{_writeOp:(_,fn)=>fn()}};
  Object.defineProperty(storage,'writeFileAuto',{configurable:true,get(){if(!ready)throw Error('database starting');return writeFileAuto;}});
  const db={localDatabase:{changes:()=>{const feed=new EventEmitter();feed.cancel=()=>{};return feed;}},getConflictedDoc:async()=>null};
  const core={storageAccess:storage,get localDatabase(){if(!ready)throw Error('database starting');return db;},services:{replicator:{replicationStatics:{value:{syncStatus:'idle'}}}}};
  guard.app.plugins={plugins:{'obsidian-livesync':{manifest:{version:'1.0.53'},core}}};
  guard.tick();
  assert.match(label.value,/等待 LiveSync 初始化|等待 LiveSync 数据库/);
  ready=true;Object.defineProperty(storage,'writeFileAuto',{configurable:true,writable:true,value:writeFileAuto});guard.tick();
  assert.equal(typeof guard.wrapper,'function');
  guard.onunload();
});

test('LiveSync distinguishes denied requests, successful data transfers and committed checkpoints',async t=>{
  const state={};
  async function listen(handler){
    const server=createServer(handler);
    server.listen(0,'127.0.0.1');
    await once(server,'listening');
    t.after(()=>{server.closeAllConnections();server.close();});
    return server.address().port;
  }
  const db=await listen(async(req,res)=>{
    if(!req.headers.authorization)return res.writeHead(401).end();
    if(req.url.endsWith('/conflict')){
      // Test a conflict after the entire document has arrived.
      req.resume();
      await once(req,'end');
      return res.writeHead(409).end();
    }
    res.writeHead(201);
    for await(const bytes of req)res.write(bytes);
    res.end();
  });
  const port=await listen((req,res)=>forwardSync(req,res,state,db));
  const url=`http://127.0.0.1:${port}/notes/`;
  const put={method:'PUT',body:'private-data'.repeat(50000),headers:{authorization:'private-value'}};
  assert.equal((await fetch(url+'_local/test',{method:'PUT'})).status,401);
  assert.equal(state.error,'HTTP 401');
  assert.equal((await fetch(url,{method:'OPTIONS',headers:put.headers})).status,201);
  assert.equal(state.lastProbe.status,201);
  assert.equal(state.error,'HTTP 401');
  assert.equal(state.lastResponse,undefined);
  assert.equal(await (await fetch(url+'doc',put)).text(),put.body);
  assert.ok(state.lastResponse);
  assert.equal((await fetch(url+'_local/conflict',put)).status,409);
  assert.equal(state.lastCheckpoint,undefined);
  assert.equal(await (await fetch(url+'_local/test',put)).text(),put.body);
  assert.ok(state.lastCheckpoint);
  assert.equal(state.error,null);
  const last=state.lastResponse;
  assert.equal((await fetch(new URL('/',url))).status,401);
  assert.equal(state.lastProbe.status,401);
  assert.equal(state.lastResponse,last);
  assert.equal(state.error,null);
  assert.doesNotMatch(JSON.stringify(state),/private|notes|test/);
});

test('LiveSync returns an early rejection while the caller is still sending a checkpoint',async t=>{
  const state={};
  const db=createServer((req,res)=>res.writeHead(409,{'connection':'close'}).end('conflict'));
  const proxy=createServer((req,res)=>forwardSync(req,res,state,db.address().port));
  for(const server of [db,proxy]){
    server.listen(0,'127.0.0.1');
    await once(server,'listening');
    t.after(()=>{server.closeAllConnections();server.close();});
  }
  const upload=request(`http://127.0.0.1:${proxy.address().port}/notes/_local/test`,{
    method:'PUT',headers:{'content-length':600000},agent:false,signal:AbortSignal.timeout(5000)
  });
  t.after(()=>upload.destroy());
  const response=once(upload,'response');
  upload.write('first bytes');
  const [reply]=await response;
  assert.equal(reply.statusCode,409);
  let body='';
  for await(const chunk of reply)body+=chunk;
  assert.equal(body,'conflict');
  assert.equal(state.error,'HTTP 409');
  assert.equal(state.lastCheckpoint,undefined);
});

test('LiveSync streams large responses intact and does not confirm an interrupted checkpoint',async t=>{
  const state={};
  const data=Buffer.from('中文笔记测试'.repeat(37000));
  const db=createServer((req,res)=>{
    res.writeHead(200,{'content-length':data.length});
    if(req.method==='GET')return res.end(data);
    res.write(data.subarray(0,65536));
    res.once('close',()=>{state.closed=true;});
  });
  const proxy=createServer((req,res)=>forwardSync(req,res,state,db.address().port));
  for(const server of [db,proxy]){
    server.listen(0,'127.0.0.1');
    await once(server,'listening');
    t.after(()=>{server.closeAllConnections();server.close();});
  }
  const url=`http://127.0.0.1:${proxy.address().port}/db/`;
  const partial=await fetch(url+'_local/stop',{method:'PUT'});
  await partial.body.cancel();
  const full=await fetch(url+'doc');
  assert.deepEqual(Buffer.from(await full.arrayBuffer()),data);
  assert.ok(state.closed);
  assert.ok(state.lastResponse);
  assert.equal(state.lastCheckpoint,undefined);
});

test('LiveSync forwards only client credentials and never shares them between requests',async t=>{
  const state={};
  async function listen(handler){
    const server=createServer(handler);
    server.listen(0,'127.0.0.1');
    await once(server,'listening');
    t.after(()=>{server.closeAllConnections();server.close();});
    return server.address().port;
  }
  const db=await listen((req,res)=>{
    res.writeHead(req.headers.authorization==='Bearer test-only'?200:401).end();
  });
  const port=await listen((req,res)=>forwardSync(req,res,state,db));
  const url=`http://127.0.0.1:${port}/db/`;
  assert.equal((await fetch(url,{headers:{authorization:'Bearer test-only'}})).status,200);
  assert.equal((await fetch(url)).status,401);
  assert.doesNotMatch(JSON.stringify(state),/test-only/);
});

test('LiveSync tuning retains existing profiles, queues edits and preserves conflict revisions',async t=>{
  const root=await mkdtemp(join(tmpdir(),'sync-options-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const folder=join(root,'.obsidian','plugins','obsidian-livesync');
  await mkdir(folder,{recursive:true});
  const config=join(folder,'data.json');
  await writeFile(config,JSON.stringify({liveSync:true,profile:'keep-me',syncIgnoreRegEx:'^existing',resolveConflictsByNewerFile:true}));
  assert.equal(await configureVault(root),true);
  assert.equal(await configureVault(root),false);
  const saved=JSON.parse(await readFile(config));
  assert.equal(saved.profile,'keep-me');
  assert.equal(saved.resolveConflictsByNewerFile,false);
  assert.equal(saved.writeDocumentsIfConflicted,false);
  assert.equal(saved.batchSaveInLiveSync,true);
  const filters=saved.syncIgnoreRegEx.split('|[]|').map(pattern=>new RegExp(pattern));
  for(const file of ['existing','a.tmp','.obsidian/workspace-mobile.json','sub/.cache/image','notes/a.md~']){
    assert.ok(filters.some(filter=>filter.test(file)));
  }
  assert.ok(!filters.some(filter=>filter.test('sub/笔记.md')));
  const backup=(await readdir(folder)).find(f=>f.endsWith('.bak'));
  assert.doesNotMatch(await readFile(join(folder,backup),'utf8'),/keep-me/);
  assert.throws(()=>liveSyncOptions({liveSync:false}));
});
