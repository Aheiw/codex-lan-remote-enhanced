import { createHash,randomUUID } from 'node:crypto';
import { readFile,writeFile,rename,unlink } from 'node:fs/promises';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const ignore=String.raw`(?:^|/)(?:\.cache|\.trash|node_modules|\.obsidian/cache)(?:/|$)|(?:^|/)\.obsidian/workspace(?:-mobile)?\.json$|(?:\.tmp|\.swp|~)$`;
const digest=bytes=>createHash('sha256').update(bytes).digest('hex');

// Keep LiveSync as the only writer of vault documents and the owner of replication.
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
if(process.argv[1]&&import.meta.url===pathToFileURL(process.argv[1]).href){
  if(!process.argv[2])throw Error('请提供已启用 LiveSync 的笔记库路径');
  console.log(await configureVault(process.argv[2])?'LiveSync 设置已更新，重新加载插件后生效':'LiveSync 设置已是目标值');
}
