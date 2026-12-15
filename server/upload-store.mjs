import { mkdir, readdir, readFile, writeFile, rename, rm, open } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import path from 'node:path';
import { registerUploadedFile, unregisterUploadedFile } from './chat-files.mjs';
import { verifyComputerFolder } from './computer-files.mjs';

const fail=(status,message)=>Object.assign(Error(message),{status});
export function safeFilename(value){
  const name=String(value||'文件').normalize('NFC').replace(/[<>:"/\\|?*%\x00-\x1f\x7f]/g,'_').replace(/[. ]+$/g,'').slice(0,80);
  return !name||/^(?:con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\.|$)/i.test(name)||/^(?:metadata\.json|content\.partial)$/i.test(name)?'file_'+name:name;
}
export class UploadStore {
  constructor(root){this.root=path.resolve(root);this.records=new Map();this.inflight=new Set();this.used=0;this.ready=this.load();}
  async load(){
    await mkdir(this.root,{recursive:true,mode:0o700});
    for(const entry of await readdir(this.root,{withFileTypes:true})){
      if(!entry.isDirectory()||!/^[a-f0-9]{64}$/.test(entry.name))continue;
      const directory=path.join(this.root,entry.name);
      try{
        const value=JSON.parse(await readFile(path.join(directory,'metadata.json'),'utf8'));
        if(value.id!==entry.name||!Number.isSafeInteger(value.size)||value.size<0||safeFilename(value.name)!==value.name)continue;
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
  #begin(session,threadId,key){
    if(!/^[a-zA-Z0-9-]{16,80}$/.test(key||''))throw fail(400,'缺少有效上传编号');
    const id=createHash('sha256').update(JSON.stringify([session,threadId,key])).digest('hex');
    if(this.inflight.has(id)||this.inflight.size>=2)throw fail(429,'已有文件正在上传，请稍后重试');
    this.inflight.add(id);
    return id;
  }
  // Only metadata belongs to the store. A directory never enters the download registry.
  async referenceDirectory({session,threadId,key,name,target,identity,authorized=()=>true}) {
    await this.ready;
    const id = this.#begin(session,threadId,key);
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
      } finally { this.inflight.delete(id); }
    }
  }
  async receive(stream,{session,threadId,name,mime,key,authorized=()=>true}){
    await this.ready;
    name=safeFilename(name);mime=String(mime||'application/octet-stream').slice(0,160);
    const id=this.#begin(session,threadId,key);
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
      const prefix=await open(path.join(directory,'content.partial'),'r');let magic=Buffer.alloc(16);try{const read=await prefix.read(magic,0,16,0);magic=magic.subarray(0,read.bytesRead);}finally{await prefix.close();}
      const raster=(/\.png$/i.test(name)&&magic.subarray(0,8).equals(Buffer.from([137,80,78,71,13,10,26,10])))||(/\.jpe?g$/i.test(name)&&magic[0]===255&&magic[1]===216&&magic[2]===255)||(/\.gif$/i.test(name)&&/^GIF8[79]a/.test(magic.toString('ascii')))||(/\.webp$/i.test(name)&&magic.toString('ascii',0,4)==='RIFF'&&magic.toString('ascii',8,12)==='WEBP');
      const text=/\.(txt|md|markdown|mmd|mermaid|csv|tsv|json|jsonl|log|xml|ya?ml|toml|ini|tex|bib|py|js|mjs|ts|tsx|jsx|java|kt|c|h|cpp|rs|go|css|html|svg|sh|ps1|bat|sql|diff|patch)$/i.test(name);
      const value={id,name,size,mime,digest,session,threadId,kind:raster?'image':text?'text':'document',createdAt:Date.now(),committed:false,path:path.join(directory,name)};
      await rename(path.join(directory,'content.partial'),value.path);await writeFile(path.join(directory,'metadata.json'),JSON.stringify(value),{mode:0o600});
      this.records.set(id,value);this.used+=size;registerUploadedFile(value);completed=true;return this.public(value);
    }catch(error){if(error.code==='ENOSPC'||error.code==='EDQUOT')throw fail(507,'电脑磁盘空间不足，请释放空间后重试');throw error;}
    finally{try{if(handle)await handle.close();if(!prior&&!completed)await rm(directory,{recursive:true,force:true});}finally{this.inflight.delete(id);}}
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
