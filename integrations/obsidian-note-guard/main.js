const {Plugin}=require('obsidian');
const {createHash,randomUUID}=require('crypto');
const fs=require('fs').promises;
const path=require('path');

const digest=bytes=>createHash('sha256').update(bytes).digest('hex');
const note=name=>typeof name==='string'&&/\.md$/i.test(name)&&!/[\\:\x00-\x1f]/.test(name)
  &&!name.split('/').some(part=>!part||part.startsWith('.')||part==='node_modules');

async function snapshot(target){
  try{
    const info=await fs.lstat(target);
    if(!info.isFile()||info.nlink!==1)throw Error('不支持链接文件');
    return {hash:digest(await fs.readFile(target)),mode:info.mode,mtime:info.mtimeMs};
  }catch(error){if(error.code==='ENOENT')return null;throw error;}
}

async function stage(target,bytes,mtime,mode){
  const temp=path.join(path.dirname(target),`.codex-${randomUUID()}.tmp`);
  const handle=await fs.open(temp,'wx',mode??0o600);
  try{
    try{
      await handle.writeFile(bytes);
      if(Number.isFinite(mtime)&&mtime>0)await handle.utimes(new Date(),new Date(mtime));
      await handle.sync();
    }finally{await handle.close();}
    if(digest(await fs.readFile(temp))!==digest(bytes))throw Error('临时文件校验失败');
    return temp;
  }catch(error){await fs.unlink(temp).catch(()=>{});throw error;}
}

// Link a fully flushed file into place without overwriting an existing revision.
async function publishCopy(target,bytes){
  const hash=digest(bytes);
  const name=path.join(path.dirname(target),path.basename(target).slice(0,-3)+` (冲突副本 ${hash.slice(0,12)}).md`);
  const temp=await stage(target,bytes);
  try{
    try{await fs.link(temp,name);}catch(error){if(error.code!=='EEXIST')throw error;}
    if(digest(await fs.readFile(name))!==hash)throw Error('已有同名副本');
  }finally{await fs.unlink(temp).catch(()=>{});}
}

async function resolveNote(root,name){
  if(!note(name))throw Error('无效笔记路径');
  const target=path.join(root,name);
  if(path.relative(root,await fs.realpath(path.dirname(target)))!==path.dirname(name).split('/').join(path.sep).replace(/^\.$/,'')){
    throw Error('笔记位置已变更');
  }
  return target;
}

async function writeNote(root,name,text,mtime,dirty){
  const target=await resolveNote(root,name);
  const bytes=Buffer.from(text);
  const before=await snapshot(target);
  const hash=digest(bytes);
  if(before?.hash===hash)return true;
  const temp=await stage(target,bytes,mtime,before?.mode);
  try{
    const current=await snapshot(target);
    if(current?.hash!==before?.hash||dirty(before?.hash)){
      await publishCopy(target,bytes);
      throw Error('本地编辑尚未保存，已保留冲突副本');
    }
    if(before)await fs.rename(temp,target);
    else{
      try{await fs.link(temp,target);}
      catch(error){
        if(error.code==='EEXIST')await publishCopy(target,bytes);
        throw error;
      }
    }
    if(digest(await fs.readFile(target))!==hash){
      await publishCopy(target,bytes);
      throw Error('笔记写入后内容有变化，已保留副本');
    }
    return true;
  }finally{await fs.unlink(temp).catch(()=>{});}
}

async function copyConflicts(root,db,name,revisions){
  if(!note(name)||name.includes(' (冲突副本 '))return;
  for(const rev of new Set(revisions)){
    const leaf=await db.getConflictedDoc(name,rev);
    if(!leaf||leaf.rev!==rev||leaf.path&&leaf.path!==name)throw Error('冲突版本尚不可用');
    if(!leaf.deleted&&typeof leaf.data==='string')await publishCopy(await resolveNote(root,name),Buffer.from(leaf.data));
  }
}

class NoteGuard extends Plugin {
  async onload(){
    this.root=await fs.realpath(this.app.vault.adapter.getBasePath());
    this.label=this.addStatusBarItem();
    this.label.setText('等待 LiveSync');
    this.app.workspace.onLayoutReady(()=>{
      this.tick();
      this.registerInterval(window.setInterval(()=>this.tick(),3000));
    });
  }
  tick(){
    const plugin=this.app.plugins.plugins['obsidian-livesync'];
    const core=plugin?.core;
    const storage=core?.storageAccess;
    if(!storage||plugin.manifest.version!=='1.0.53'||typeof storage.vaultAccess?._writeOp!=='function'){
      this.detach();
      this.label.setText('笔记保护未启用 · 等待兼容的 LiveSync');
      return;
    }
    if(this.storage!==storage){
      this.detach();
      this.storage=storage;
      const original=this.original=storage.writeFileAuto;
      this.wrapper=storage.writeFileAuto=async(name,text,options)=>{
        if(!note(name)||typeof text!=='string'||!options?.mtime)return original.call(storage,name,text,options);
        return storage.vaultAccess._writeOp(name,async()=>{
          try{
            return await writeNote(this.root,name,text,options.mtime,hash=>
              this.app.workspace.getLeavesOfType('markdown').some(({view})=>
                view.file?.path===name&&view.editor&&digest(view.editor.getValue())!==hash));
          }catch(error){this.failure='笔记写入失败，请查看冲突副本或 LiveSync 日志';throw error;}
        });
      };
    }
    const db=core.localDatabase;
    const local=db?.localDatabase;
    if(local&&local!==this.db&&typeof local.changes==='function'){
      this.feed?.cancel();
      this.db=local;
      this.feed=local.changes({since:'now',live:true,include_docs:true,conflicts:true,style:'all_docs'})
        .on('change',({doc})=>{
          if(!doc?._conflicts?.length||!note(doc.path))return;
          copyConflicts(this.root,db,doc.path,doc._conflicts).catch(()=>{this.failure='冲突副本保存失败，原版本仍由 LiveSync 管理';});
        }).on('error',()=>{this.db=null;this.failure='冲突监测中断';});
    }
    const stats=core.services?.replicator?.replicationStatics?.value;
    const count=(stats?.sent||0)+(stats?.arrived||0);
    if(count>0&&count>this.count)this.last=new Date().toLocaleTimeString();
    this.count=count;
    this.label.setText(this.failure||`LiveSync · ${stats?.syncStatus||'等待连接'}${this.last?' · 最近同步 '+this.last:''}`);
  }
  detach(){
    this.feed?.cancel();
    this.db=this.feed=null;
    if(this.storage&&this.storage.writeFileAuto===this.wrapper)this.storage.writeFileAuto=this.original;
    this.storage=null;
  }
  onunload(){this.detach();}
}
module.exports=NoteGuard;
