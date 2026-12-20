const {Plugin}=require('obsidian');
const {createHash,randomUUID}=require('crypto');
const fs=require('fs').promises;
const path=require('path');
const {isIPv4}=require('net');

const digest=bytes=>createHash('sha256').update(bytes).digest('hex');
const note=name=>typeof name==='string'&&/\.md$/i.test(name)&&!/[\\:\x00-\x1f]/.test(name)
  &&!name.split('/').some(part=>!part||part.startsWith('.')||part==='node_modules');

// This opt-in belongs to the Windows host. Never copy it with the synced vault.
async function localRoute(root){
  if(!process.env.LOCALAPPDATA)return;
  const file=path.join(process.env.LOCALAPPDATA,'CodexLAN','obsidian-'+digest(root.toLowerCase())+'.local.json');
  const {address}=JSON.parse(await fs.readFile(file,'utf8'));
  if(!isIPv4(address)||!/^(?:10\.|172\.(?:1[6-9]|2\d|3[01])\.|192\.168\.)/.test(address))return;
  return {origin:`http://${address}:5984/`,statusPath:file+'.status'};
}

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

async function copyConflict(root,db,local,id,name,rev){
  if(!note(name)||name.includes(' (冲突副本 '))return;
  const leaf=await db.getConflictedDoc(name,rev);
  if(!leaf||leaf.rev!==rev||leaf.path&&leaf.path!==name)throw Error('冲突版本尚不可用');
  if(leaf.deleted)return;
  let text=leaf.data;
  // LiveSync 1.0.53 can interpret legacy inline notes as zero-chunk files.
  if(text===''){
    const raw=await local.get(id,{rev});
    if(raw._id!==id||raw._rev!==rev||raw.path&&raw.path!==name||raw.deleted||raw._deleted)throw Error('冲突版本不匹配');
    if((!raw.type||raw.type==='notes')&&typeof raw.data==='string')text=raw.data;
    if(!text&&(raw.size>0||raw.children?.length||raw.data?.length))throw Error('冲突内容尚未就绪');
  }
  if(typeof text!=='string')throw Error('冲突内容格式不支持');
  await publishCopy(await resolveNote(root,name),Buffer.from(text));
}

class NoteGuard extends Plugin {
  async onload(){
    this.root=await fs.realpath(this.app.vault.adapter.getBasePath());
    const route=await localRoute(this.root).catch(()=>undefined);
    this.origin=route?.origin;
    this.statusPath=route?.statusPath;
    this.label=this.addStatusBarItem();
    this.label.setText('等待 LiveSync');
    this.tick();
    this.app.workspace.onLayoutReady(()=>{
      if(this.unloaded)return;
      this.registerInterval(window.setInterval(()=>this.tick(),3000));
      this.tick();
    });
  }
  tick(){
    if(this.unloaded)return;
    // LiveSync getters throw until services and the local database are ready.
    try{this.refresh();}
    catch{
      this.detach();
      this.label.setText('等待 LiveSync 初始化，稍后重试');
    }
    this.report();
  }
  report(){
    if(!this.statusPath||this.reporting)return;
    const summary=JSON.stringify({version:this.manifest.version,processId:process.pid,
      watching:!!this.db,localRoute:!!this.localUsed,writeError:!!this.failure,
      lastTransfer:this.lastTransfer??null});
    if(summary===this.reported&&Date.now()-this.reportedAt<45000)return;
    this.reporting=true;
    const tmp=this.statusPath+'.'+randomUUID()+'.tmp';
    fs.writeFile(tmp,summary,{flag:'wx',mode:0o600})
      .then(()=>fs.rename(tmp,this.statusPath)).then(()=>{this.reported=summary;this.reportedAt=Date.now();})
      .catch(()=>fs.unlink(tmp).catch(()=>{})).finally(()=>{this.reporting=false;});
  }
  refresh(){
    const plugin=this.app.plugins.plugins['obsidian-livesync'];
    const core=plugin?.core;
    this.attachRoute(this.origin&&plugin?.manifest.version==='1.0.53'?core?.services?.remote:null);
    const storage=core?.storageAccess;
    if(!storage||plugin.manifest.version!=='1.0.53'||typeof storage.vaultAccess?._writeOp!=='function'
       ||typeof storage.writeFileAuto!=='function'){
      this.detach();
      this.label.setText('笔记保护未启用 · 等待兼容的 LiveSync');
      return;
    }
    const db=core.localDatabase;
    const local=db?.localDatabase;
    if(typeof local?.changes!=='function'||typeof db.getConflictedDoc!=='function'){
      this.detach();
      this.label.setText('等待 LiveSync 数据库');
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
    if(local!==this.db){
      this.stopFeed();
      this.db=local;
      const pending=new Map();
      const feed=this.feed=local.changes({since:'now',live:true,include_docs:true,conflicts:true,style:'all_docs'});
      feed.on('change',({doc})=>{
        if(this.feed!==feed||!doc?._conflicts?.length||!note(doc.path))return;
        const name=doc.path;
        for(const revision of doc._conflicts){
          const key=JSON.stringify([name,revision]);
          if(pending.has(key))continue;
          const job=copyConflict(this.root,db,local,doc._id,name,revision).catch(()=>{
            if(this.feed===feed)this.failure='冲突副本保存失败，原版本仍由 LiveSync 管理';
          }).finally(()=>pending.delete(key));
          pending.set(key,job);
        }
      });
      const interrupted=()=>{
        if(this.feed!==feed)return;
        this.stopFeed();
        this.label.setText('冲突监测中断，正在重连');
      };
      feed.on('error',interrupted).on('complete',interrupted);
    }
    const stats=core.services?.replicator?.replicationStatics?.value;
    const count=(stats?.sent||0)+(stats?.arrived||0);
    if(count>0&&count>(this.count??0)){
      this.lastTransfer=new Date().toISOString();
      this.last=new Date(this.lastTransfer).toLocaleTimeString();
    }
    this.count=count;
    this.label.setText(this.failure||`LiveSync${this.localUsed?' · 本机数据库':''} · ${stats?.syncStatus||'等待连接'}${this.last?' · 最近同步 '+this.last:''}`);
  }
  attachRoute(remote){
    if(this.remote===remote)return;
    this.detachRoute();
    if(typeof remote?.openCouchDBConnection!=='function')return;
    const open=remote.openCouchDBConnection;
    const guard=this;
    // Preserve LiveSync's authentication, database path and replication identity.
    const routed=function(url,...args){
      if(typeof url==='string'&&url.startsWith(guard.origin)){
        url='http://127.0.0.1:5984/'+url.slice(guard.origin.length);
        guard.localUsed=true;
      }else guard.localUsed=false;
      return open.call(this,url,...args);
    };
    remote.openCouchDBConnection=routed;
    this.remote=remote;
    this.restoreRoute=()=>{
      if(remote.openCouchDBConnection===routed)remote.openCouchDBConnection=open;
    };
  }
  detachRoute(){
    this.restoreRoute?.();
    this.remote=this.restoreRoute=null;
    this.localUsed=false;
  }
  stopFeed(){
    const feed=this.feed;
    this.db=this.feed=null;
    feed?.cancel();
  }
  detach(){
    if(this.storage&&this.storage.writeFileAuto===this.wrapper)this.storage.writeFileAuto=this.original;
    this.storage=null;
    this.stopFeed();
  }
  onunload(){this.unloaded=true;this.detachRoute();this.detach();}
}
module.exports=NoteGuard;
