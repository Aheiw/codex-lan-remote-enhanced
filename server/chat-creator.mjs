import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {resolveDesktopBinary} from './desktop-binary.mjs';
import {PINNED_SECTION_ID} from './sidebar.mjs';

function validateThreadId(threadId){
  if(typeof threadId!=='string'||!/^[a-zA-Z0-9_-]{1,128}$/.test(threadId))throw Error('会话编号无效');
}

function unconfirmed(message) {
  return Object.assign(Error(message), {reason:'OUTCOME_UNCONFIRMED'});
}

// A separate, narrowly scoped client manages chat lifecycle/metadata only. Existing chats are never resumed here.
export class ChatCreator {
  constructor(binary,{launch=launchDesktopThread}={}){this.binary=binary;this.launch=launch;}
  async runSession(clientName,errorPrefix,handler){
    const binary=await resolveDesktopBinary(this.binary),child=spawn(binary,['app-server','--listen','stdio://'],{windowsHide:true,stdio:['pipe','pipe','pipe']});
    const pending=new Map();let sequence=0;
    const fail=()=>{for(const entry of pending.values()){clearTimeout(entry.timer);entry.reject(Error(errorPrefix+'连接中断'));}pending.clear();};
    child.on('error',fail);child.on('exit',fail);child.stdin.on('error',()=>{});child.stderr.on('data',()=>{});
    const lines=createInterface({input:child.stdout});lines.on('line',line=>{let value;try{value=JSON.parse(line);}catch{return;}if(value.method&&value.id!==undefined){child.stdin.write(JSON.stringify({id:value.id,error:{code:-32601,message:'Chat management only'}})+'\n');return;}const request=pending.get(value.id);if(!request)return;pending.delete(value.id);clearTimeout(request.timer);if(!value.error)return request.resolve(value.result);
      const {code,message}=value.error;
      const reason=/active writer/i.test(message)?'会话由桌面占用，请等待实时连接恢复后重试':
        /not found/i.test(message)?'会话不存在，请重新同步列表':'桌面拒绝操作';
      request.reject(new Error(errorPrefix+'失败（'+code+'）：'+reason,{cause:{code,message}}));});
    const request=(method,params)=>new Promise((resolve,reject)=>{const id=++sequence,timer=setTimeout(()=>{pending.delete(id);reject(Error(errorPrefix+'回执超时，请先检查列表'));},20000);pending.set(id,{resolve,reject,timer});child.stdin.write(JSON.stringify({id,method,params})+'\n',error=>{if(error){pending.delete(id);clearTimeout(timer);reject(Error(errorPrefix+'连接不可用'));}});});
    try{
      await request('initialize',{clientInfo:{name:clientName,version:'0.5.0'},capabilities:{experimentalApi:true}});child.stdin.write('{"method":"initialized"}\n');
      return await handler(request);
    }finally{lines.close();child.stdin.end();const timer=setTimeout(()=>child.kill(),1000);timer.unref();fail();}
  }
  async create({cwd,name,model,projectId}, authorized = () => true){
    return this.runSession('codex_lan_create','新建会话',async request=>{
      if (!authorized()) throw Object.assign(Error('设备授权已撤销'), {status:401});
      const result=await request('thread/start',{cwd,ephemeral:false,...model?{model}:{}}).catch(error=>{
        if (error.cause?.code !== undefined) throw error;
        throw unconfirmed('新建会话回执中断，请先检查列表');
      });
      const startedId=result?.thread?.id;
      if(!/^[a-f0-9-]{36}$/.test(startedId||''))throw unconfirmed('桌面返回的会话编号无效，请先检查列表');
      // An untouched thread/start is not reopenable by the desktop yet. Persist
      // a default title before handing it off, without asking the user to name it.
      const title=name?.trim()||'新聊天';
      try{await request('thread/name/set',{threadId:startedId,name:title});}
      catch{throw unconfirmed('新会话已创建，保存结果待核对，请先同步列表');}
      if(projectId)await request('thread/metadata/update',{threadId:startedId,projectId})
        .catch(()=>{throw unconfirmed('会话已创建，项目归类待核对，请刷新列表查看');});
      return {id:startedId,name:title,cwd};
    });
  }
  async rename({threadId,name}){
    validateThreadId(threadId);
    const title=typeof name==='string'?name.trim().slice(0,80):'';
    if(!title)throw Error('请输入会话名称');
    await this.runSession('codex_lan_manage','重命名会话',request=>request('thread/name/set',{threadId,name:title}));
    return {id:threadId,name:title};
  }
  async pin({threadId,pinned}){
    validateThreadId(threadId);
    const nextPinned=!!pinned;
    await this.runSession('codex_lan_manage',nextPinned?'置顶会话':'取消置顶',request=>request('thread/section/move',{threadId,sectionId:nextPinned?PINNED_SECTION_ID:null}));
    return {id:threadId,pinned:nextPinned};
  }
  async archive({threadId}){
    validateThreadId(threadId);
    await this.runSession('codex_lan_manage','归档会话',request=>request('thread/archive',{threadId}));
    return {id:threadId,archived:true};
  }
  async delete({threadId}){
    validateThreadId(threadId);
    await this.runSession('codex_lan_manage','删除会话',request=>request('thread/delete',{threadId}));
    return {id:threadId,deleted:true};
  }
  async show(id){return this.launch(id);}
}
export function launchDesktopThread(id){
  if(!/^[a-f0-9-]{36}$/.test(id))throw Error('会话编号无效');
  return new Promise((resolve,reject)=>{const child=spawn('explorer.exe',['codex://threads/'+id],{windowsHide:true,stdio:'ignore'});child.once('spawn',resolve);child.once('error',()=>reject(Error('会话已创建，请在电脑 Codex 列表中打开它')));});
}
