import { hash } from 'node:crypto';
import { open, realpath } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const image = /\.(png|jpe?g|webp|gif|bmp)$/i;
const text = /\.(txt|md|markdown|mmd|mermaid|csv|tsv|json|jsonl|log|xml|ya?ml|toml|ini|tex|bib|py|js|mjs|cjs|ts|tsx|jsx|java|kt|kts|gradle|m|r|c|h|cpp|hpp|rs|go|css|html?|svg|sh|ps1|bat|sql|diff|patch)$/i;
const document = /\.(pdf|docx?|xlsx?|pptx?|odt|ods|odp|rtf|zip|apk|mp4|mp3|wav)$/i;
const uploaded=new Map();
export let uploadRevision = 0;
const normalized=value=>path.resolve(value).toLowerCase();
export function registerUploadedFile(file){uploaded.set(normalized(file.path),{...file});uploadRevision++;}
export function unregisterUploadedFile(file){if(uploaded.delete(normalized(file.path)))uploadRevision++;}
const forbidden = /(?:^|[\\/])(?:\.env(?:\.[^\\/]*)?|\.git|\.ssh|\.aws|\.codex(?![\\/](?:attachments|visualizations)(?:[\\/]|$))|secrets?|credentials?|[^\\/]*\.local\.(?:json|toml)|[^\\/]*\.(?:pem|key|p12|pfx|keystore))(?=[\\/]|$)/i;
export function allowedChatPath(target, directory = false) {
  return !forbidden.test(target) && (directory || image.test(target) || text.test(target) || document.test(target));
}
export function fileReference(value, label) {
  if (typeof value !== 'string' || value.length > 4096) return null;
  let target=value.trim().replace(/^<|>$/g,'');
  try {
    target=/^file:\/\//i.test(target)?fileURLToPath(target):decodeURIComponent(target);
  } catch { return null; }
  // Codex renders absolute Windows paths with an optional leading slash.
  target=target.replace(/^\/(?=[a-z]:[\\/])/i,'');
  if(/^[\\/]{2}/.test(target))return null;
  target=target.replace(/:(?:\d+)(?::\d+)?$/,'');
  const registered=uploaded.get(normalized(target));
  if(registered)return{id:hash('sha256',registered.path.toLowerCase(),'hex'),path:registered.path,name:registered.name,label:registered.name,kind:registered.kind,uploadId:registered.id};
  if(target.replace(/^[a-z]:/i,'').includes(':'))return null;
  if(!target || /[\x00-\x1f]/.test(target) || /^(?:[a-z]+:)?\/\//i.test(target) || /^\\\\/.test(target) || /^[a-z]+:/i.test(target)&&! /^[a-z]:[\\/]/i.test(target))return null;
  if(!allowedChatPath(target))return null;
  const windows=/^[a-z]:[\\/]/i.test(target)||path.sep==='\\';
  target=windows?path.win32.normalize(target):path.posix.normalize(target);
  const name=target.split(/[\\/]/).at(-1);
  return {id:hash('sha256',windows?target.toLowerCase():target,'hex'),path:target,name,label:String(label||name).slice(0,200),kind:image.test(target)?'image':text.test(target)?'text':'document'};
}
export function messageFiles(value='', content=[]) {
  const found=new Map();
  const add=ref=>{if(ref&&!found.has(ref.id))found.set(ref.id,ref);return ref&&found.get(ref.id);};
  for(const part of Array.isArray(content)?content:[])if(part?.type==='localImage')add(fileReference(part.path));
  // Only explicit message links/attachments grant file access, never tool output.
  // Labels can contain nested brackets, for example a closed math interval.
  const labels = [];
  const destination = /\((<[^>\n]+>|[^)\n]+)\)/y;
  // Skip all leading lines without a possible label, common in long replies.
  const firstBracket = value.indexOf('[');
  const tokens = /\\[\[\]\\]|[\[\]\n]/g;
  tokens.lastIndex = Math.max(0, value.lastIndexOf('\n', firstBracket) + 1);
  if (firstBracket >= 0 && value.includes('](', firstBracket)) for (const token of value.matchAll(tokens)) {
    if (token[0] === '\n') labels.length = 0;
    if (token[0] === '[') labels.push(token.index + 1);
    if (token[0] !== ']' || !labels.length) continue;
    const start = labels.pop();
    destination.lastIndex = token.index + 1;
    const match = destination.exec(value);
    if (match) add(fileReference(match[1], value.slice(start, token.index)));
  }
  if (/# Files (?:mentioned|pasted) by the user:/.test(value)) {
    for (const match of value.matchAll(/^## ([^\r\n]+?): ([^\r\n]+)(\r?\nDirectory attachment: true)?$/gm)) {
      const [, label, target, directory] = match;
      if (!directory) { add(fileReference(target)); continue; }
      const name = label.replace(/^文件夹 · /, '');
      const id = hash('sha256','directory\0' + target,'hex');
      found.set(id, { id, path: target, name, label: name, kind: 'directory' });
    }
  }
  for(const match of value.matchAll(/<image\s+[^>]*path="([^"]+)"[^>]*>/g))add(fileReference(match[1]));
  for(const match of value.matchAll(/:{1,2}codex-file-citation\{((?:[^}"'\r\n]|"[^"\r\n]*"|'[^'\r\n]*')*)\}/g)){
    const attribute=/(?:^|\s)path=(?:"([^"\r\n]+)"|'([^'\r\n]+)')/.exec(match[1]);
    if(attribute)add(fileReference(attribute[1]||attribute[2]));
  }
  for(const match of value.matchAll(/\uE200visualize\uE202([^\uE201]+)\uE201/g)){
    try{
      const spec=JSON.parse(match[1]);
      if(!spec||typeof spec.path!=='string')continue;
      const title=typeof spec.title==='string'?spec.title.trim().slice(0,200):'';
      const mode=typeof spec.mode==='string'?spec.mode.trim().slice(0,40):'';
      const ref=fileReference(spec.path,title||undefined);
      if(!ref||!/\.html?$/i.test(ref.name))continue;
      const entry=add(ref);
      if(entry&&!entry.visual)entry.visual={...(title?{title}:{}),...(mode?{mode}:{})};
    }catch{}
  }
  return [...found.values()];
}
export function* chatFiles(thread) {
  for (const turn of thread?.turns || []) {
    for (const row of turn.timeline || []) {
      for (const file of row.files || []) yield {turnId:turn.id, file};
    }
  }
}
export function findChatFile(thread, id, turnId) {
  for (const entry of chatFiles(thread)) {
    if (entry.file.id === id && (turnId === undefined || entry.turnId === turnId)) return entry.file;
  }
}
export async function htmlAsset(reference,cwd,asset){
  const reject=()=>{throw Object.assign(Error('预览资源不在页面目录中'),{status:403});};
  if(!reference||!/^.+\.html?$/i.test(reference.name)||reference.uploadId||
      !/\.(?:css|js|mjs|png|jpg|jpeg|webp|gif|svg|ico|woff2?|ttf|avif)$/i.test(asset)||
      /[\\:\x00-\x1f]/.test(asset)||asset.split('/').some(part=>!part||part.startsWith('.')))reject();
  const target=path.isAbsolute(reference.path)?reference.path:cwd?path.resolve(cwd,reference.path):null;
  if(!target||forbidden.test(target))reject();
  const root=path.dirname(await realpath(target));
  const resolved=await realpath(path.join(root,asset)).catch(()=>null);
  if(!resolved||forbidden.test(resolved)||!resolved.startsWith(root+path.sep)||
      path.relative(root,resolved).replaceAll('\\','/').toLowerCase()!==asset.toLowerCase())reject();
  return {path:resolved,name:path.basename(resolved)};
}
export async function openChatFile(reference,cwd) {
  if(!reference)throw Object.assign(Error('文件不在此聊天的可查看范围内'),{status:403});
  if(reference.kind==='directory')throw Object.assign(Error('电脑文件夹仅提供路径引用'),{status:403});
  const target=path.isAbsolute(reference.path)?reference.path:cwd?path.resolve(cwd,reference.path):null;
  if(!target)throw Object.assign(Error('聊天工作目录尚未就绪'),{status:409});
  const resolved=await realpath(target).catch(()=>{throw Object.assign(Error('文件不存在或已移动'),{status:404});});
  const registered=uploaded.get(normalized(resolved));
  if((forbidden.test(resolved)&&(!registered||reference.uploadId!==registered.id))||resolved.startsWith('\\\\'))throw Object.assign(Error('此文件不允许通过手机读取'),{status:403});
  const handle=await open(resolved,'r');
  try{
    const stat=await handle.stat();if(!stat.isFile())throw Object.assign(Error('仅支持普通文件'),{status:400});
    return {handle,size:stat.size};
  }catch(error){await handle.close();throw error;}
}
// Convenience reader for small internal fixtures. Production downloads use the handle stream.
export async function readChatFile(reference,cwd) {
  const {handle}=await openChatFile(reference,cwd);
  try{return await handle.readFile();}finally{await handle.close();}
}
