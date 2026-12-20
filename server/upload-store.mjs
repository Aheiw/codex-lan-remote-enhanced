import { mkdir, readdir, readFile, writeFile, rename, rm, open } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import path from 'node:path';
import { registerUploadedFile, unregisterUploadedFile } from './chat-files.mjs';
import { verifyComputerFolder } from './computer-files.mjs';

const fail=(status,message)=>Object.assign(Error(message),{status});
const MAX_ACTIVE_UPLOADS=2;
const MAX_WAITING_UPLOADS=8;
async function fileKind(name,partial){
  const prefix=await open(partial,'r');
  let magic=Buffer.alloc(16);
  try{const read=await prefix.read(magic,0,16,0);magic=magic.subarray(0,read.bytesRead);}
  finally{await prefix.close();}
  const raster=(/\.png$/i.test(name)&&magic.subarray(0,8).equals(Buffer.from([137,80,78,71,13,10,26,10])))||
    (/\.jpe?g$/i.test(name)&&magic[0]===255&&magic[1]===216&&magic[2]===255)||
    (/\.gif$/i.test(name)&&/^GIF8[79]a/.test(magic.toString('ascii')))||
    (/\.webp$/i.test(name)&&magic.toString('ascii',0,4)==='RIFF'&&magic.toString('ascii',8,12)==='WEBP');
  const text=/\.(txt|md|markdown|mmd|mermaid|csv|tsv|json|jsonl|log|xml|ya?ml|toml|ini|tex|bib|py|js|mjs|ts|tsx|jsx|java|kt|c|h|cpp|rs|go|css|html?|svg|sh|ps1|bat|sql|diff|patch)$/i.test(name);
  return raster?'image':text?'text':'document';
}
export function safeFilename(value){
  const name=String(value||'文件').normalize('NFC').replace(/[<>:"/\\|?*%\x00-\x1f\x7f]/g,'_').replace(/[. ]+$/g,'').slice(0,80);
  return !name||/^(?:con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\.|$)/i.test(name)||/^(?:metadata\.json(?:\.tmp)?|content\.partial)$/i.test(name)?'file_'+name:name;
}
export class UploadStore {
  constructor(root){this.root=path.resolve(root);this.records=new Map();this.inflight=new Set();this.activeUploads=0;this.uploadWaiters=[];this.used=0;this.ready=this.load();}
  async load(){
    await mkdir(this.root,{recursive:true,mode:0o700});
    for(const entry of await readdir(this.root,{withFileTypes:true})){
      if(!entry.isDirectory()||!/^[a-f0-9]{64}$/.test(entry.name))continue;
      const directory=path.join(this.root,entry.name);
      try{
        const value=JSON.parse(await readFile(path.join(directory,'metadata.json'),'utf8'));
        if(value.id!==entry.name||safeFilename(value.name)!==value.name)continue;
        if(value.received!=null && Date.now()-(value.updatedAt||value.createdAt)>86400000){
          await rm(directory,{recursive:true,force:true});continue;
        }
        if(!Number.isSafeInteger(value.size)||value.size<0)continue;
        if (value.kind === 'directory') {
          if (typeof value.path !== 'string' || !path.isAbsolute(value.path) || !value.identity || value.size !== 0) continue;
        } else value.path=path.join(directory,value.name);
        if(!value.committed&&Date.now()-value.createdAt>86400000){await rm(directory,{recursive:true,force:true});continue;}
        this.records.set(value.id,value);this.used+=value.size;
        if (value.kind !== 'directory') registerUploadedFile(value);
      }catch{/* Interrupted uploads have no valid metadata and cannot become attachments. */}
    }
  }
  public(value){return{id:value.id,name:value.name,size:value.size,mime:value.mime,kind:value.kind};}
  #uploadLease(){
    let released=false;
    return()=>{if(released)return;released=true;this.#releaseUploadSlot();};
  }
  #releaseUploadSlot(){
    const waiting=this.uploadWaiters.length;
    for(let i=0;i<waiting;i++){
      const waiter=this.uploadWaiters.shift();
      if(waiter.signal?.aborted){waiter.signal.removeEventListener('abort',waiter.onAbort);waiter.reject(fail(499,'上传连接已中断'));continue;}
      if(!waiter.ready()){this.uploadWaiters.push(waiter);continue;}
      waiter.signal?.removeEventListener('abort',waiter.onAbort);
      waiter.resolve(this.#uploadLease());
      return;
    }
    this.activeUploads=Math.max(0,this.activeUploads-1);
  }
  #acquireUploadSlot(signal,ready=()=>true){
    if(signal?.aborted)throw fail(499,'上传连接已中断');
    if(this.activeUploads<MAX_ACTIVE_UPLOADS&&ready()){
      this.activeUploads++;
      return Promise.resolve(this.#uploadLease());
    }
    if(this.uploadWaiters.length>=MAX_WAITING_UPLOADS)throw fail(429,'电脑上传队列已满，请稍后重试');
    return new Promise((resolve,reject)=>{
      const waiter={resolve,reject,signal,ready,onAbort:null};
      waiter.onAbort=()=>{
        const index=this.uploadWaiters.indexOf(waiter);
        if(index<0)return;
        this.uploadWaiters.splice(index,1);
        signal.removeEventListener('abort',waiter.onAbort);
        reject(fail(499,'上传连接已中断'));
      };
      signal?.addEventListener('abort',waiter.onAbort,{once:true});
      if(signal?.aborted){waiter.onAbort();return;}
      this.uploadWaiters.push(waiter);
    });
  }
  async #begin(session,threadId,key,signal){
    if(!/^[a-zA-Z0-9-]{16,80}$/.test(key||''))throw fail(400,'缺少有效上传编号');
    const id=createHash('sha256').update(JSON.stringify([session,threadId,key])).digest('hex');
    const releaseSlot=await this.#acquireUploadSlot(signal,()=>!this.inflight.has(id));
    if(this.inflight.has(id)){releaseSlot();return this.#begin(session,threadId,key,signal);}
    this.inflight.add(id);
    let released=false;
    return{id,release:()=>{if(released)return;released=true;this.inflight.delete(id);releaseSlot();}};
  }
  // Only metadata belongs to the store. A directory never enters the download registry.
  async referenceDirectory({session,threadId,key,name,target,identity,authorized=()=>true}) {
    await this.ready;
    const operation = await this.#begin(session,threadId,key);
    const {id}=operation;
    const directory = path.join(this.root,id);
    try {
      if (!authorized()) throw fail(401,'设备授权已撤销');
      const prior = this.records.get(id);
      if (prior) {
        if (prior.kind !== 'directory' || prior.path !== target || prior.identity !== identity) throw fail(409,'上传编号已被另一附件使用');
        return this.public(prior);
      }
      const value = {id, session, threadId, name:safeFilename(name), kind:'directory', mime:'inode/directory',
        path:target, identity, size:0, createdAt:Date.now(), committed:false};
      await mkdir(directory,{recursive:true,mode:0o700});
      const metadata = path.join(directory,'metadata.json');
      await writeFile(metadata+'.tmp',JSON.stringify(value),{mode:0o600});
      if (!authorized()) throw fail(401,'设备授权已撤销');
      await rename(metadata+'.tmp',metadata);
      this.records.set(id,value);
      return this.public(value);
    } finally {
      try {
        if (!this.records.has(id)) await rm(directory,{recursive:true,force:true});
      } finally { operation.release(); }
    }
  }
  async receive(stream,{session,threadId,name,mime,key,authorized=()=>true}){
    await this.ready;
    name=safeFilename(name);mime=String(mime||'application/octet-stream').slice(0,160);
    const aborted=new AbortController();
    const onAborted=()=>aborted.abort();
    const onClose=()=>{if(stream.aborted||('complete' in stream&&!stream.complete))aborted.abort();};
    stream.once?.('aborted',onAborted);
    stream.once?.('close',onClose);
    if(stream.aborted)onAborted();
    let operation;
    try{operation=await this.#begin(session,threadId,key,aborted.signal);}
    catch(error){stream.removeListener?.('aborted',onAborted);stream.removeListener?.('close',onClose);throw error;}
    const {id}=operation;
    const prior=this.records.get(id),directory=path.join(this.root,id);
    let handle,completed=false;
    try{
      if(!prior){await mkdir(directory,{recursive:true,mode:0o700});handle=await open(path.join(directory,'content.partial'),'w',0o600);}
      const hash=createHash('sha256');let size=0;
      for await(const chunk of stream){size+=chunk.length;if(!authorized())throw fail(401,'设备授权已撤销');hash.update(chunk);if(handle){let offset=0;while(offset<chunk.length){const {bytesWritten}=await handle.write(chunk,offset,chunk.length-offset);offset+=bytesWritten;}}}
      if(!authorized())throw fail(401,'设备授权已撤销');
      const digest=hash.digest('hex');
      if(prior){if(prior.digest!==digest||prior.name!==name||prior.mime!==mime)throw fail(409,'上传编号已被另一文件使用');return this.public(prior);}
      await handle.close();handle=null;
      const kind=await fileKind(name,path.join(directory,'content.partial'));
      const value={id,name,size,mime,digest,session,threadId,kind,createdAt:Date.now(),committed:false,path:path.join(directory,name)};
      await rename(path.join(directory,'content.partial'),value.path);await writeFile(path.join(directory,'metadata.json'),JSON.stringify(value),{mode:0o600});
      this.records.set(id,value);this.used+=size;registerUploadedFile(value);completed=true;return this.public(value);
    }catch(error){if(error.code==='ENOSPC'||error.code==='EDQUOT')throw fail(507,'电脑磁盘空间不足，请释放空间后重试');throw error;}
    finally{
      try{if(handle)await handle.close();if(!prior&&!completed)await rm(directory,{recursive:true,force:true});}
      finally{operation.release();stream.removeListener?.('aborted',onAborted);stream.removeListener?.('close',onClose);}
    }
  }
  async chunk(stream,{session,threadId,name,mime,key,total,digest,offset,length,authorized=()=>true}){
    await this.ready;
    if(!/^[a-zA-Z0-9-]{16,80}$/.test(key||''))throw fail(400,'缺少有效上传编号');
    if(!authorized())throw fail(401,'设备授权已撤销');
    name=safeFilename(name); mime=String(mime||'application/octet-stream').slice(0,160);
    if (!stream) {
      const id=createHash('sha256').update(JSON.stringify([session,threadId,key])).digest('hex');
      const value=this.records.get(id);
      if (value) return {done:true,offset:value.size,digest:value.digest,file:this.public(value)};
      const metadata=JSON.parse(await readFile(path.join(this.root,id,'metadata.json'),'utf8').catch(()=>null)||'null');
      return {done:false,offset:Number(metadata?.received||0),digest:metadata?.digest,file:null};
    }
    if (!Number.isSafeInteger(total) || total < 0) throw fail(400,'上传总大小无效');
    if (!Number.isSafeInteger(offset) || offset < 0 || offset > total) throw fail(400,'上传偏移无效');
    if (!/^[a-f0-9]{64}$/i.test(digest)) throw fail(400,'上传校验值无效');
    if(!Number.isSafeInteger(length)||length<0||length>1048576||offset+length>total||(!length&&total))throw fail(400,'分片长度无效');
    // Receive bounded chunks in parallel. Serialize only the per-file commit.
    const aborted=new AbortController(), onAborted=()=>aborted.abort();
    stream.once?.('aborted',onAborted);
    if(stream.aborted)onAborted();
    let release;
    const data=Buffer.alloc(length);
    try{
      release=await this.#acquireUploadSlot(aborted.signal);
      let count=0;
      for await(const chunk of stream){
        if(count+chunk.length>length)throw fail(413,'分片过大');
        data.set(chunk,count);count+=chunk.length;
      }
      if(count!==length)throw fail(400,'分片不完整');
    }finally{release?.();stream.removeListener?.('aborted',onAborted);}
    const operation=await this.#begin(session,threadId,key,aborted.signal);
    const {id}=operation, directory=path.join(this.root,id), partial=path.join(directory,'content.partial'), metadataPath=path.join(directory,'metadata.json');
    let handle;
    try {
      if (!authorized()) throw fail(401,'设备授权已撤销');
      await mkdir(directory,{recursive:true,mode:0o700});
      const prior=this.records.get(id);
      if (prior) {
        if (prior.name!==name||prior.mime!==mime||prior.size!==total||prior.digest!==digest) throw fail(409,'上传编号已被另一文件使用');
        return {done:true,offset:prior.size,file:this.public(prior)};
      }
      const old=JSON.parse(await readFile(metadataPath,'utf8').catch(()=>null)||'null');
      if (old && (old.name!==name||old.mime!==mime||old.total!==total||old.digest!==(digest||''))) throw fail(409,'上传编号已被另一文件使用');
      let received=old?.received||0;
      if(offset>received+4*1048576)throw fail(409,'分片距离过远');
      const ranges=[...(old?.ranges||[]),[offset,offset+length]].sort((a,b)=>a[0]-b[0]);
      const pending=[];
      for(const [start,end] of ranges){
        if(start<=received)received=Math.max(received,end);
        else if(pending.length && start<=pending.at(-1)[1])pending.at(-1)[1]=Math.max(pending.at(-1)[1],end);
        else pending.push([start,end]);
      }
      if(pending.length>16)throw fail(409,'分片过多，请从断点继续');
      handle=await open(partial, old ? 'r+' : 'w', 0o600);
      let pos=0;
      while(pos<length)pos+=(await handle.write(data,pos,length-pos,offset+pos)).bytesWritten;
      await handle.close();handle=null;
      if(!authorized())throw fail(401,'设备授权已撤销');
      if (received<total) {
        await writeFile(metadataPath+'.tmp',JSON.stringify({id,session,threadId,name,mime,total,digest,received,ranges:pending,updatedAt:Date.now(),createdAt:old?.createdAt||Date.now(),committed:false}),{mode:0o600});
        await rename(metadataPath+'.tmp',metadataPath);
        return {done:false,offset:received,file:null};
      }
      const hash=createHash('sha256'), input=await open(partial,'r');
      try { for await (const data of input.createReadStream()) hash.update(data); } finally { await input.close(); }
      const actual=hash.digest('hex');
      if (actual!==digest.toLowerCase()) {
        await rm(directory,{recursive:true,force:true});
        throw fail(409,'上传校验失败，请重试');
      }
      if(!authorized())throw fail(401,'设备授权已撤销');
      const value={id,name,size:total,mime,digest:actual,session,threadId,kind:await fileKind(name,partial),createdAt:Date.now(),committed:false,path:path.join(directory,name)};
      await writeFile(metadataPath+'.tmp',JSON.stringify(value),{mode:0o600});
      await rename(partial,value.path);
      try{await rename(metadataPath+'.tmp',metadataPath);}
      catch(error){await rename(value.path,partial);throw error;}
      this.records.set(id,value); this.used+=total; registerUploadedFile(value);
      return {done:true,offset:total,file:this.public(value)};
    } catch(error){
      if(error.code==='ENOSPC'||error.code==='EDQUOT')throw fail(507,'电脑磁盘空间不足，请释放空间后重试');
      throw error;
    } finally {
      try { if(handle) await handle.close(); }
      finally { operation.release(); }
    }
  }
  async resolve(ids,session,threadId){
    await this.ready;if(!Array.isArray(ids)||!ids.length||new Set(ids).size!==ids.length)throw fail(400,'附件列表无效或包含重复附件');
    const files=ids.map(id=>{const file=this.records.get(id);if(!file||file.session!==session||file.threadId!==threadId)throw fail(403,'附件不属于此设备和会话，请重新上传');return {...file};});
    for (const file of files) if (file.kind === 'directory') await verifyComputerFolder(file);
    return files;
  }
  async commit(files){const records=files.map(file=>{const stored=this.records.get(file.id);if(!stored)throw fail(409,'附件已移除，请重新上传');return stored;});for(const stored of records)stored.committed=true;for(const stored of records){const target=path.join(this.root,stored.id,'metadata.json');await writeFile(target+'.tmp',JSON.stringify(stored),{mode:0o600});await rename(target+'.tmp',target);}}
  async discard(id,session,threadId){
    await this.ready;const file=this.records.get(id);if(!file)return{removed:true};if(file.session!==session||file.threadId!==threadId)throw fail(403,'附件不属于此设备和会话');if(file.committed)return{removed:false};
    if (this.inflight.has(id)) throw fail(409,'附件正在处理，请稍后重试');
    this.inflight.add(id);
    this.records.delete(id);
    try {
      await rm(path.join(this.root,id),{recursive:true,force:true});
      this.used-=file.size;
      if (file.kind !== 'directory') unregisterUploadedFile(file);
      return {removed:true};
    } catch (error) {
      this.records.set(id,file);
      throw error;
    } finally { this.inflight.delete(id); }
  }
}
