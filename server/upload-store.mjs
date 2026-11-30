import { mkdir, readdir, readFile, writeFile, rename, rm, open } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import path from 'node:path';
import { registerUploadedFile, unregisterUploadedFile } from './chat-files.mjs';

export const MAX_UPLOAD_BYTES=32*1024*1024;
const fail=(status,message)=>Object.assign(Error(message),{status});
export function safeFilename(value){
  const name=String(value||'文件').normalize('NFC').replace(/[<>:"/\\|?*%\x00-\x1f\x7f]/g,'_').replace(/[. ]+$/g,'').slice(0,80);
  return !name||/^(?:con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\.|$)/i.test(name)||/^(?:metadata\.json|content\.partial)$/i.test(name)?'file_'+name:name;
}
export class UploadStore {
  constructor(root,{maxBytes=MAX_UPLOAD_BYTES,quotaBytes=2*1024*1024*1024}={}){this.root=path.resolve(root);this.maxBytes=maxBytes;this.quotaBytes=quotaBytes;this.records=new Map();this.inflight=new Set();this.used=0;this.ready=this.load();}
  async load(){
    await mkdir(this.root,{recursive:true,mode:0o700});
    for(const entry of await readdir(this.root,{withFileTypes:true})){
      if(!entry.isDirectory()||!/^[a-f0-9]{64}$/.test(entry.name))continue;
      const directory=path.join(this.root,entry.name);
      try{
        const value=JSON.parse(await readFile(path.join(directory,'metadata.json'),'utf8'));
        if(value.id!==entry.name||!Number.isSafeInteger(value.size)||value.size<0||value.size>this.maxBytes||safeFilename(value.name)!==value.name)continue;
        value.path=path.join(directory,value.name);
        if(!value.committed&&Date.now()-value.createdAt>86400000){await rm(directory,{recursive:true,force:true});continue;}
        this.records.set(value.id,value);this.used+=value.size;registerUploadedFile(value);
      }catch{/* Interrupted uploads have no valid metadata and cannot become attachments. */}
    }
  }
  public(value){return{id:value.id,name:value.name,size:value.size,mime:value.mime,kind:value.kind};}
  async receive(stream,{session,threadId,name,mime,key,authorized=()=>true}){
    await this.ready;
    if(!/^[a-zA-Z0-9-]{16,80}$/.test(key||''))throw fail(400,'缺少有效上传编号');
    name=safeFilename(name);mime=String(mime||'application/octet-stream').slice(0,160);
    const id=createHash('sha256').update(JSON.stringify([session,threadId,key])).digest('hex');
    const prior=this.records.get(id),directory=path.join(this.root,id);
    if(this.inflight.has(id)||this.inflight.size>=2)throw fail(429,'已有文件正在上传，请稍后重试');
    if(!prior&&this.used+this.maxBytes*(this.inflight.size+1)>this.quotaBytes)throw fail(507,'电脑附件空间已满，请清理上传文件');
    this.inflight.add(id);let handle,completed=false;
    try{
      if(!prior){await mkdir(directory,{recursive:true,mode:0o700});handle=await open(path.join(directory,'content.partial'),'w',0o600);}
      const hash=createHash('sha256');let size=0;
      for await(const chunk of stream){size+=chunk.length;if(size>this.maxBytes)throw fail(413,'单个文件最多 32 MB');if(!authorized())throw fail(401,'设备授权已撤销');hash.update(chunk);if(handle){let offset=0;while(offset<chunk.length){const {bytesWritten}=await handle.write(chunk,offset,chunk.length-offset);offset+=bytesWritten;}}}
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
    }finally{if(handle)await handle.close();this.inflight.delete(id);if(!prior&&!completed)await rm(directory,{recursive:true,force:true});}
  }
  async resolve(ids,session,threadId){
    await this.ready;if(!Array.isArray(ids)||!ids.length||ids.length>8||new Set(ids).size!==ids.length)throw fail(400,'每条消息最多 8 个附件');
    return ids.map(id=>{const file=this.records.get(id);if(!file||file.session!==session||file.threadId!==threadId)throw fail(403,'附件不属于此设备和会话，请重新上传');return {...file};});
  }
  async commit(files){const records=files.map(file=>{const stored=this.records.get(file.id);if(!stored)throw fail(409,'附件已移除，请重新上传');return stored;});for(const stored of records)stored.committed=true;for(const stored of records){const target=path.join(this.root,stored.id,'metadata.json');await writeFile(target+'.tmp',JSON.stringify(stored),{mode:0o600});await rename(target+'.tmp',target);}}
  async discard(id,session,threadId){
    await this.ready;const file=this.records.get(id);if(!file)return{removed:true};if(file.session!==session||file.threadId!==threadId)throw fail(403,'附件不属于此设备和会话');if(file.committed)return{removed:false};
    await rm(path.join(this.root,id),{recursive:true,force:true});this.records.delete(id);this.used-=file.size;unregisterUploadedFile(file);return{removed:true};
  }
}
