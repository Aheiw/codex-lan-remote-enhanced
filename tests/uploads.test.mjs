import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdir,mkdtemp,rm,rmdir,readdir,readFile,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {PassThrough,Readable} from 'node:stream';
import {UploadStore,safeFilename} from '../server/upload-store.mjs';
import {attachmentInput,attachmentText} from '../server/attachment-input.mjs';
import {fileReference,readChatFile,messageFiles,htmlAsset} from '../server/chat-files.mjs';
import {createHash} from 'node:crypto';
import {ModernDesktopClient} from '../server/modern-desktop.mjs';

async function fixture(t,options={}){const root=await mkdtemp(path.join(tmpdir(),'codex-upload-'));t.after(()=>rm(root,{recursive:true,force:true}));const store=new UploadStore(root,options);await store.ready;return{root,store};}
const options={session:'device-a',threadId:'chat-a',name:'sample.unknown-format',mime:'application/octet-stream',key:'test-upload-operation-001'};
const content=Buffer.from([0,255,1,2,10,128,32]);
const MiB=1024*1024;
function batch(bytes,offset=0,length=bytes.length-offset) {
  return {...options,batch:true,digest:createHash('sha256').update(bytes).digest('hex'),total:bytes.length,offset,length};
}
test('an interrupted batch only publishes full checkpoints, including after a restart',async t=>{
  const {root,store}=await fixture(t);
  const bytes=Buffer.concat([Buffer.alloc(MiB,1),Buffer.alloc(2*MiB,2),content]);
  const first=await store.chunk(Readable.from([bytes.subarray(0,MiB)]),batch(bytes,0,MiB));
  assert.equal(first.offset,MiB);
  async function* interrupt(){
    yield bytes.subarray(MiB,MiB+123);
    yield bytes.subarray(MiB+123,2*MiB+50);
    assert.equal((await store.chunk(null,options)).offset,2*MiB);
    assert.equal(store.activeUploads,1);
    throw Error('lost connection');
  }
  await assert.rejects(store.chunk(interrupt(),batch(bytes,MiB)),/lost connection/);
  assert.equal(store.activeUploads,0);
  assert.equal(store.inflight.size,0);
  assert.equal(store.records.size,0);
  const next=new UploadStore(root);
  const resumed=await next.chunk(null,options);
  assert.equal(resumed.offset,2*MiB);
  assert.equal(resumed.digest,batch(bytes).digest);
  assert.equal((await next.chunk(null,{...options,session:'other'})).offset,0);
  await assert.rejects(next.chunk(Readable.from([]),batch(bytes,MiB)),{status:409,reason:'UPLOAD_OFFSET_CHANGED'});
  const result=await next.chunk(Readable.from([bytes.subarray(resumed.offset)]),batch(bytes,resumed.offset));
  assert.equal(result.done,true);
  assert.deepEqual(await readFile(next.records.get(result.file.id).path),bytes);
  assert.deepEqual(await next.chunk(Readable.from([bytes]),batch(bytes)),result);
  assert.equal(next.used,bytes.length);
});
test('a failed checkpoint keeps the last saved offset and releases the batch for retry',async t=>{
  const {root,store}=await fixture(t);
  const bytes=Buffer.concat([Buffer.alloc(MiB,1),Buffer.alloc(MiB,2),Buffer.alloc(MiB,3),content]);
  let blocked;
  async function* upload(){
    yield bytes.subarray(0,MiB);
    assert.equal((await store.chunk(null,options)).offset,MiB);
    // Block only the next metadata write, leaving the content file writable.
    const [id]=store.inflight;
    blocked=path.join(root,id,'metadata.json.tmp');
    await mkdir(blocked);
    yield bytes.subarray(MiB);
  }
  await assert.rejects(store.chunk(upload(),batch(bytes)),error=>['EISDIR','EPERM','EACCES'].includes(error.code));
  assert.equal(store.activeUploads,0);
  assert.equal(store.inflight.size,0);
  assert.equal(store.records.size,0);
  assert.equal((await store.chunk(null,options)).offset,MiB);
  await rmdir(blocked);
  const {file}=await store.chunk(Readable.from([bytes.subarray(MiB)]),batch(bytes,MiB));
  assert.deepEqual(await readFile(store.records.get(file.id).path),bytes);
});
test('batch bounds, empty file, incomplete body, revocation and legacy holes',async t=>{
  const {store}=await fixture(t);
  const bytes=Buffer.alloc(2*MiB,9), args=batch(bytes);
  const send=(data,options)=>store.chunk(Readable.from([data]),options);
  await assert.rejects(send(bytes,{...args,batch:false}),{status:400});
  await assert.rejects(send(bytes,{...args,total:33*MiB,length:32*MiB+1}),{status:400});
  await assert.rejects(send(content,args),{status:400});
  assert.equal((await store.chunk(null,options)).offset,0);
  let allowed=true;
  async function* revoke(wait){
    yield bytes.subarray(0,MiB);
    if(wait)assert.equal((await store.chunk(null,options)).offset,MiB);
    allowed=false;
    yield bytes.subarray(MiB);
  }
  for(const wait of [false,true]){
    allowed=true;
    await assert.rejects(store.chunk(revoke(wait),{...args,authorized:()=>allowed}),{status:401});
    assert.equal((await store.chunk(null,options)).offset,wait?MiB:0);
  }
  assert.equal(store.records.size,0);
  const other={...args,key:'batch-legacy-hole-01'};
  await send(bytes.subarray(MiB),{...other,offset:MiB,length:MiB,batch:false});
  assert.equal((await store.chunk(null,other)).batchBytes,MiB);
  await assert.rejects(send(bytes,other),{status:409,reason:'UPLOAD_OFFSET_CHANGED'});
  assert.equal((await send(bytes.subarray(0,MiB),{...other,batch:false,length:MiB})).done,true);
  const empty=Buffer.alloc(0);
  assert.equal((await send(empty,{...batch(empty),key:'batch-empty-file-01'})).file.size,0);
  assert.equal(store.activeUploads,0);
  assert.equal(store.inflight.size,0);
});
test('resumed verification rejects stale bytes beyond the declared end and handles a short final read', async t => {
  const {root, store} = await fixture(t);
  const bytes = Buffer.concat([content, Buffer.alloc(MiB / 2, 1), Buffer.alloc(MiB / 2, 2)]);
  const begin = () => store.chunk(Readable.from([content]), batch(bytes, 0, content.length));
  const finish = () => store.chunk(Readable.from([bytes.subarray(content.length)]), batch(bytes, content.length));

  await begin();
  const [id] = await readdir(root);
  await writeFile(path.join(root, id, 'content.partial'), Buffer.concat([bytes, content]));
  await assert.rejects(finish(), /校验/);
  assert.equal(store.records.size, 0);
  assert.equal((await store.chunk(null, options)).offset, 0);

  await begin();
  const {file} = await finish();
  assert.deepEqual(await readFile(store.records.get(file.id).path), bytes);
});
test('invalid final digest resets a partial transfer and a replay cannot erase the finished upload',async t=>{
 const {store}=await fixture(t);
 const digest=createHash('sha256').update(content).digest('hex');
 const data={...options,digest,total:content.length,length:content.length,offset:0};
 await assert.rejects(store.chunk(Readable.from([Buffer.alloc(content.length)]),data),/校验/);
 assert.equal((await store.chunk(null,options)).offset,0);
 const {file}=await store.chunk(Readable.from([content]),data);
 await assert.rejects(store.chunk(Readable.from([content]),{...data,digest:'1'.repeat(64)}),/另一文件/);
 const [record]=await store.resolve([file.id],options.session,options.threadId);
 assert.deepEqual(await readFile(record.path),content);
});
test('HTML can load adjacent CSS but not private or parent files',async t=>{
 const {root}=await fixture(t);
 await writeFile(path.join(root,'view.htm'),'<link rel="stylesheet" href="layout.css">');
 await writeFile(path.join(root,'layout.css'),'body{}');
 const ref=fileReference(path.join(root,'view.htm'));
 assert.equal((await readChatFile(await htmlAsset(ref,root,'layout.css'))).toString(),'body{}');
 for(const name of ['../other.css','.git/style.css','C:/app.js','config.json'])await assert.rejects(htmlAsset(ref,root,name),{status:403});
});
test('arbitrary binary uploads are exact, idempotent, scoped, and restorable',async t=>{
 const {root,store}=await fixture(t);const file=await store.receive(Readable.from([content]),options);
 assert.equal(file.kind,'document');assert.equal(file.size,content.length);assert.equal(file.path,undefined);
 assert.deepEqual(await store.receive(Readable.from([content]),options),file);
 await assert.rejects(store.receive(Readable.from([Buffer.from('different')]),options),/另一文件/);
 await assert.rejects(store.resolve([file.id],'other','chat-a'),/不属于/);
 await assert.rejects(store.resolve([file.id],'device-a','chat-b'),/不属于/);
 const resolved=await store.resolve([file.id],'device-a','chat-a');
 assert.deepEqual(await readFile(resolved[0].path),content);
 const ref=fileReference(resolved[0].path);assert.equal(ref.uploadId,file.id);assert.deepEqual(await readChatFile(ref),content);
 await store.commit(resolved);assert.deepEqual(await store.discard(file.id,'device-a','chat-a'),{removed:false});
 const restored=new UploadStore(root);await restored.ready;assert.equal((await restored.resolve([file.id],'device-a','chat-a'))[0].committed,true);
});
test('unsubmitted removal, revocation, and filename normalization',async t=>{
 const {store}=await fixture(t);
 await assert.rejects(store.receive(Readable.from([content]),{...options,authorized:()=>false}),/撤销/);
 const file=await store.receive(Readable.from([content]),{...options,name:'../..\\NUL?.exe'});
 const [resolved]=await store.resolve([file.id],'device-a','chat-a');assert.ok(resolved.path.startsWith(store.root+path.sep));assert.ok(!resolved.name.includes('/'));
 await store.discard(file.id,'device-a','chat-a');await assert.rejects(store.resolve([file.id],'device-a','chat-a'),/不属于/);
 for(const name of ['metadata.json','content.partial','CON','nul.txt'])assert.notEqual(safeFilename(name),name);
 assert.equal(safeFilename('a\nb%20.txt'),'a_b_20.txt');
});

test('concurrent uploads queue within the bound and aborted waiters release cleanly',async t=>{
 const {store}=await fixture(t);
 const gate=()=>{let release;const promise=new Promise(resolve=>release=resolve);return{promise,release};};
 const firstGate=gate(),secondGate=gate();
 const paused=wait=>Readable.from((async function*(){yield content;await wait.promise;})());
 const first=store.receive(paused(firstGate),options);
 const second=store.receive(paused(secondGate),{...options,key:'parallel-upload-operation-01'});
 const waitFor=async predicate=>{for(let i=0;i<100;i++){if(predicate())return;await new Promise(resolve=>setTimeout(resolve,1));}throw Error('upload state did not settle');};
 await waitFor(()=>store.inflight.size===2);
 const abandoned=new Readable({read(){}});abandoned.aborted=false;abandoned.complete=false;
 const canceled=store.receive(abandoned,{...options,key:'abandoned-upload-operation-01'});
 await waitFor(()=>store.uploadWaiters.length===1);
 abandoned.aborted=true;abandoned.emit('aborted');
 await assert.rejects(canceled,error=>error.status===499);
 assert.equal(store.uploadWaiters.length,0);
 const third=store.receive(Readable.from([content]),{...options,key:'queued-upload-operation-001'});
 await waitFor(()=>store.uploadWaiters.length===1);
 firstGate.release();
 const uploaded=await third;
 assert.equal(uploaded.size,content.length);
 secondGate.release();
 await Promise.all([first,second]);
 assert.equal(store.activeUploads,0);
 assert.equal(store.inflight.size,0);
});

test('only incoming body progress resets idle time; local copies and durable offsets are excluded',async t=>{
  const {store}=await fixture(t);
  const bytes=Buffer.alloc(MiB+100,5);
  await store.chunk(Readable.from([bytes.subarray(0,MiB)]),batch(bytes,0,MiB));
  const active=()=>store.activeFor(options.session,options.threadId);
  let clock=100;
  t.mock.method(performance,'now',()=>clock);
  async function* localCopy(){
    yield content;
    assert.equal(store.activeUploads,1);
    assert.deepEqual(active(),[]);
    async function* resume(){
      clock+=5300;
      assert.deepEqual(active(),[{idleMs:5300,receivedBytes:0}]);
      yield bytes.subarray(MiB,MiB+40);
      clock+=210;
      assert.deepEqual(active(),[{idleMs:210,receivedBytes:40}]);
      yield bytes.subarray(MiB+40);
      clock+=7;
      assert.deepEqual(active(),[{idleMs:7,receivedBytes:100}]);
    }
    assert.equal((await store.chunk(resume(),batch(bytes,MiB))).done,true);
    assert.deepEqual(active(),[]);
  }
  await store.receive(localCopy(),{...options,key:'local-copy-operation-01',local:true});
  assert.equal(store.activeUploads,0);
});

test('a concurrent retry with the same upload key waits and reuses the stored receipt',async t=>{
 const {store}=await fixture(t);
 let release;const gate=new Promise(resolve=>release=resolve);
 const original=store.receive(Readable.from((async function*(){yield content;await gate;})()),options);
 for(let i=0;i<100&&store.inflight.size===0;i++)await new Promise(resolve=>setTimeout(resolve,1));
 const retry=store.receive(Readable.from([content]),options);
 for(let i=0;i<100&&store.uploadWaiters.length===0;i++)await new Promise(resolve=>setTimeout(resolve,1));
 assert.equal(store.uploadWaiters.length,1);
 release();
 const [first,second]=await Promise.all([original,retry]);
 assert.deepEqual(second,first);
 assert.equal(store.activeUploads,0);
});

test('an interrupted active upload releases its slot and allows the same key to retry',async t=>{
 const {store}=await fixture(t);
 const stream=new PassThrough();
 stream.on('error',()=>{});
 const uploading=store.receive(stream,options);
 for(let i=0;i<100&&stream.listenerCount('readable')===0;i++)await new Promise(resolve=>setTimeout(resolve,1));
 assert.ok(stream.listenerCount('readable')>0);
 stream.write(content);
 await new Promise(resolve=>setImmediate(resolve));
 stream.destroy(new Error('client disconnected'));
 await assert.rejects(uploading,/client disconnected/);
 assert.equal(store.activeUploads,0);
 assert.equal(store.inflight.size,0);
 const retry=await store.receive(Readable.from([content]),options);
 assert.equal(retry.size,content.length);
});

test('uploads exceed the former size, count, and total quota and restore every attachment',async t=>{
 const {root,store}=await fixture(t);store.used=3*1024*1024*1024;
 const block=Buffer.alloc(1024*1024,73);
 async function* large(){for(let i=0;i<33;i++)yield block;}
 const first=await store.receive(Readable.from(large()),options);assert.equal(first.size,33*1024*1024);
 const ids=[first.id];
 for(let i=1;i<40;i++)ids.push((await store.receive(Readable.from([content]),{...options,key:'many-files-operation-'+String(i).padStart(3,'0'),name:'file-'+i+'.custom'})).id);
 const resolved=await store.resolve(ids,'device-a','chat-a');assert.equal(resolved.length,40);
 assert.equal(messageFiles(attachmentText('',resolved)).length,40);
 await assert.rejects(store.resolve([ids[0],ids[0]],'device-a','chat-a'),/重复/);
 // Loading metadata must not silently drop files above the former per-file or total quota.
 const metadataPath=path.join(root,ids[1],'metadata.json');
 const metadata=JSON.parse(await readFile(metadataPath,'utf8'));metadata.size=3*1024*1024*1024;
 await writeFile(metadataPath,JSON.stringify(metadata));
 const restored=new UploadStore(root);await restored.ready;
 assert.equal((await restored.resolve(ids,'device-a','chat-a')).length,40);assert.ok(restored.used>2*1024*1024*1024);
});
test('only real raster files become image input; generic files remain accessible through explicit message links',async t=>{
 const {store}=await fixture(t);const png=Buffer.from('89504e470d0a1a0a0000000049454e44ae426082','hex');
 const file=await store.receive(Readable.from([png]),{...options,name:'测试图片.png',key:'test-image-operation-001'});
 const generic=await store.receive(Readable.from([content]),{...options,name:'looks-like.png',key:'test-image-operation-002'});
 assert.equal(file.kind,'image');assert.equal(generic.kind,'document');
 const files=await store.resolve([file.id,generic.id],'device-a','chat-a');
 const input=attachmentInput('分析附件',files);assert.equal(input.length,2);assert.equal(input[1].type,'localImage');assert.equal(input[1].path,files[0].path);
 assert.match(input[0].text,/## My request:\n分析附件$/);assert.equal(messageFiles(input[0].text,input).length,2);
 assert.equal(attachmentText('normal'),'normal');
});
test('modern desktop start, steer and queue retain native images and exact file references',async()=>{
 const client=new ModernDesktopClient({controlThreadIds:['chat-a']});client.initialized=true;
 client.states.set('chat-a',{turns:[{turnId:'active',status:'inProgress'}]});
 const calls=[];client.rpc=async(method,params)=>{calls.push({method,params});return method==='thread/queue/list'?{data:[]}:{};};
 const files=[{name:'image.png',path:'local-image.png',kind:'image'},{name:'data.bin',path:'local-data.bin',kind:'document'}, {name:'项目',path:'D:/项目',kind:'directory'}];
 await client.startTurn('chat-a','看附件',{attachments:files});await client.steerTurn('chat-a','补充',{attachments:files});
 await client.setQueuedFollowUps('chat-a',[{id:'queued',prompt:'wrapped',context:{prompt:'queued text'},attachments:files}]);
 for(const method of ['turn/start','turn/steer','thread/queue/add']){const params=calls.find(call=>call.method===method).params;assert.equal(params.input[1].type,'localImage');assert.equal(params.input[1].path,'local-image.png');assert.match(params.input[0].text,/local-data\.bin/);}
 for (const {params} of calls.filter(row=>row.params.input)) {
   assert.equal(params.input.length,2);
   assert.equal(messageFiles(params.input[0].text).find(row=>row.kind==='directory').path,'D:/项目');
 }
 assert.equal(calls.find(call=>call.method==='turn/steer').params.expectedTurnId,'active');assert.match(calls.find(call=>call.method==='thread/queue/add').params.input[0].text,/## My request:\nqueued text$/);
});
test('resuming a paused queue uses atomic native dispatch and refuses stale first items or active turns',async()=>{
 const client=new ModernDesktopClient({controlThreadIds:['chat-a']});client.initialized=true;let status='interrupted',first='queued-one';const calls=[];
 client.rpc=async(method,params)=>{calls.push({method,params});if(method==='thread/turns/list')return{data:[{id:'turn',status}]};if(method==='thread/queue/list')return{data:[{id:first,input:[{type:'localImage',path:'kept.png'}]}]};return{};};
 await client.resumeQueue('chat-a','queued-one');assert.deepEqual(calls.find(row=>row.method==='thread/queue/start').params,{threadId:'chat-a',queuedSubmissionId:'queued-one'});
 assert.ok(!calls.some(row=>row.method==='thread/queue/delete'||row.method==='turn/start'));
 calls.length=0;status='inProgress';await assert.rejects(client.resumeQueue('chat-a','queued-one'),/仍在执行/);assert.ok(!calls.some(row=>row.method==='thread/queue/start'));
 status='interrupted';first='new-first';await assert.rejects(client.resumeQueue('chat-a','queued-one'),/首条已变化/);
});
