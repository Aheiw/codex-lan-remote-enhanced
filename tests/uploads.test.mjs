import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,rm,readFile,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {Readable} from 'node:stream';
import {UploadStore,safeFilename} from '../server/upload-store.mjs';
import {attachmentInput,attachmentText} from '../server/attachment-input.mjs';
import {fileReference,readChatFile,messageFiles} from '../server/chat-files.mjs';
import {ModernDesktopClient} from '../server/modern-desktop.mjs';

async function fixture(t,options={}){const root=await mkdtemp(path.join(tmpdir(),'codex-upload-'));t.after(()=>rm(root,{recursive:true,force:true}));const store=new UploadStore(root,options);await store.ready;return{root,store};}
const options={session:'device-a',threadId:'chat-a',name:'sample.unknown-format',mime:'application/octet-stream',key:'test-upload-operation-001'};
const content=Buffer.from([0,255,1,2,10,128,32]);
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
