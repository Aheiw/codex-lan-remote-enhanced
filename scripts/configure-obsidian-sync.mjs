import { createHash,randomUUID } from 'node:crypto';
import { readFile,writeFile,rename,unlink,mkdir,realpath } from 'node:fs/promises';
import { networkInterfaces } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const ignore=String.raw`(?:^|/)(?:\.cache|\.trash|node_modules|\.obsidian/cache)(?:/|$)|(?:^|/)\.obsidian/workspace(?:-mobile)?\.json$|(?:\.tmp|\.swp|~)$`;
const digest=bytes=>createHash('sha256').update(bytes).digest('hex');

export async function configureLocalRoute(vault,address){
  if(!process.env.LOCALAPPDATA)throw Error('需要 Windows 用户目录');
  const root=await realpath(vault);
  const directory=join(process.env.LOCALAPPDATA,'CodexLAN');
  const file=join(directory,'obsidian-'+digest(root.toLowerCase())+'.local.json');
  if(address==='off'){
    for(const target of [file,file+'.status'])await unlink(target).catch(error=>{if(error.code!=='ENOENT')throw error;});
    return;
  }
  if(!/^(?:10\.|172\.(?:1[6-9]|2\d|3[01])\.|192\.168\.)/.test(address)||
      !Object.values(networkInterfaces()).flat().some(item=>item.family==='IPv4'&&item.address===address)){
    throw Error('请输入这台电脑网卡上的内网 IPv4 地址');
  }
  for(const host of ['127.0.0.1',address]){
    const response=await fetch(`http://${host}:5984/`,{method:'HEAD',redirect:'error',signal:AbortSignal.timeout(3000)});
    if(![200,401].includes(response.status)||!/^CouchDB\//i.test(response.headers.get('server')))throw Error('本机 CouchDB 未就绪');
  }
  await mkdir(directory,{recursive:true});
  const tmp=file+'.'+randomUUID()+'.tmp';
  try{
    await writeFile(tmp,JSON.stringify({address}),{flag:'wx',mode:0o600});
    await rename(tmp,file);
  }finally{await unlink(tmp).catch(()=>{});}
}

// LiveSync retains ownership of replication, batching and pending writes.
export function liveSyncOptions(config){
  if(config.liveSync!==true)throw Error('LiveSync 未启用，已保留原配置');
  const filters=new Set((config.syncIgnoreRegEx||'').split('|[]|').filter(Boolean));
  filters.add(ignore);
  return {...config,syncIgnoreRegEx:[...filters].join('|[]|'),syncInternalFiles:false,
    batchSaveInLiveSync:true,batchSaveMinimumDelay:2,batchSaveMaximumDelay:10,
    resolveConflictsByNewerFile:false,writeDocumentsIfConflicted:false,
    checkConflictOnlyOnOpen:false,checkIntegrityOnSave:true,syncOnStart:true};
}

export async function configureVault(vault){
  const config=join(vault,'.obsidian','plugins','obsidian-livesync','data.json');
  const original=await readFile(config);
  const previous=JSON.parse(original);
  const next=liveSyncOptions(previous);
  if(JSON.stringify(previous)===JSON.stringify(next))return false;
  const tmp=config+'.'+randomUUID()+'.tmp';
  const bytes=Buffer.from(JSON.stringify(next,null,2));
  // Only save the changed non-secret preferences for rollback.
  const backup=Object.fromEntries(Object.keys(next).filter(key=>next[key]!==previous[key]).map(key=>[key,previous[key]]));
  await writeFile(config+'.settings-'+Date.now()+'.bak',JSON.stringify(backup),{flag:'wx',mode:0o600});
  try{
    await writeFile(tmp,bytes,{flag:'wx',mode:0o600,flush:true});
    if(digest(await readFile(tmp))!==digest(bytes))throw Error('临时文件校验失败');
    if(digest(await readFile(config))!==digest(original))throw Error('配置已被修改，已保留现有版本');
    await rename(tmp,config);
    if(digest(await readFile(config))!==digest(bytes))throw Error('配置写入后校验失败');
  }finally{await unlink(tmp).catch(()=>{});}
  return true;
}
export async function stageNoteGuard(vault){
  const plugins=join(vault,'.obsidian','plugins');
  const live=JSON.parse(await readFile(join(plugins,'obsidian-livesync','manifest.json'),'utf8'));
  if(live.version!=='1.0.53')throw Error('此版本笔记保护插件仅适配 LiveSync 1.0.53');
  const target=join(plugins,'codex-lan-note-guard');
  const files=await Promise.all(['main.js','manifest.json'].map(async name=>({
    name,bytes:await readFile(new URL('../integrations/obsidian-note-guard/'+name,import.meta.url))
  })));
  await mkdir(target,{recursive:true});
  for(const {name,bytes} of files){
    const dest=join(target,name);
    const existing=await readFile(dest).catch(error=>{if(error.code!=='ENOENT')throw error;});
    if(existing&&!existing.equals(bytes))throw Error('已有本地版本，请先备份笔记保护插件');
    if(!existing)await writeFile(dest,bytes,{flag:'wx',flush:true});
    if(!(await readFile(dest)).equals(bytes))throw Error('笔记保护插件校验失败');
  }
}
if(process.argv[1]&&import.meta.url===pathToFileURL(process.argv[1]).href){
  if(!process.argv[2])throw Error('请提供已启用 LiveSync 的笔记库路径');
  if(process.argv[3]==='--stage-guard'){
    await stageNoteGuard(process.argv[2]);
    console.log('笔记保护插件文件已校验。可在 Obsidian 第三方插件中启用 Codex LAN Note Guard。');
  }else if(process.argv[3]==='--local-couchdb'){
    await configureLocalRoute(process.argv[2],process.argv[4]);
    console.log('本机转发设置已更新，重新加载笔记保护插件后对新连接生效');
  }else if(process.argv[3])throw Error('未知的笔记库配置选项');
  else console.log(await configureVault(process.argv[2])?'LiveSync 设置已更新，重新加载插件后生效':'LiveSync 设置已是目标值');
}
