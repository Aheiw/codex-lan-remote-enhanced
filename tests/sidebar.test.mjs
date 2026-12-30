import test from 'node:test';
import assert from 'node:assert/strict';
import {groupThreads} from '../server/sidebar.mjs';
import {HistoryReader,modelGroupLabels} from '../server/history-reader.mjs';
test('manual order uses first occurrences, including zero, and remains scoped to each project', () => {
  const state = {
    'local-projects': {a:{id:'a'}, b:{id:'b'}},
    'project-order':['b','a','b'], 'pinned-thread-ids':['y','x','y'],
    'sidebar-project-thread-orders':{a:['2','1','2'],b:['4','3']},
    'electron-persisted-atom-state':{'flat-project-sidebar-preferences-v1':{chatSortMode:'manual'}},
  };
  const threads = ['1','2','3','4','x','y'].map((id,i)=>({id,projectId:i<2?'a':'b'}));
  assert.deepEqual(groupThreads(threads,state).map(t=>t.id), ['y','x','4','3','2','1']);
  state['sidebar-project-thread-orders'].a = ['1','2'];
  assert.deepEqual(groupThreads(threads,state).map(t=>t.id), ['y','x','4','3','1','2']);
});
test('native project and pin pagination retain shared legacy roots in first-match order', async () => {
  const reader = new HistoryReader('unused', {sidebarReader:async()=>({
    'local-projects':{a:{id:'a',rootPaths:['D:/Shared']},b:{id:'b',rootPaths:['d:/shared']}},
    'pinned-thread-ids':['1'],
  })});
  reader.connect=async()=>{};
  reader.request=async(method,params)=>{
    if(method==='project/list')return {data:[{id:params.cursor?'p2':'p1',name:'project',roots:[{path:'D:/SHARED'}]}],nextCursor:params.cursor?null:'second'};
    if(params.sectionId)return {data:[{id:params.cursor?'1':'2'}],nextCursor:params.cursor?null:'second'};
    return {data:[{id:'1',projectId:'p1'},{id:'2',projectId:'p2'}]};
  };
  assert.deepEqual((await reader.list()).map(row=>[row.id,row.workspaceId]),[['2','b'],['1','a']]);
});
test('Codex++ group labels use exact slugs and reject ambiguous routes',()=>{
  const labels=modelGroupLabels({models:[{slug:'[ASP]example',codex_plus_group:'provider'},
    {slug:'auto',codex_plus_group:'自动组'},{slug:'url',codex_plus_group:'https://example.org'},
    {slug:'shared',codex_plus_group:'a'},{slug:'shared',codex_plus_group:'b'}]});
  assert.equal(labels.get('[ASP]example'),'provider');
  assert.ok(!labels.get('auto')&&!labels.get('url')&&!labels.get('shared'));
});
test('desktop sidebar excludes hidden native workspaces',async()=>{
  const reader=new HistoryReader('unused',{sidebarReader:async()=>({_desktopCatalog:true,
    'local-projects':{root:{id:'root',name:'codex',rootPaths:['D:/codex']}},
    'thread-project-assignments':{a:{projectId:'root'}},'projectless-thread-ids':['b']})});
  reader.connect=async()=>{};
  reader.request=async(method,params)=>{
    if(method==='project/list')return {data:[{id:'hidden',name:'extra',roots:[{path:'D:/extra'}]},{id:'native',name:'codex',roots:[{path:'D:/codex'}]}]};
    return {data:params.sectionId?[]:[{id:'a',projectId:'hidden'},{id:'b',cwd:'D:/codex',projectId:'native'},{id:'c',cwd:'D:/extra',projectId:'hidden'},{id:'moved',cwd:'D:/codex/study',projectId:'native'}]};
  };
  const rows=await reader.list();
  assert.deepEqual(rows.map(r=>r.groupId),['project:root','project:root','chats','chats']);
  assert.equal(rows[1].id,'moved');
  assert.deepEqual([...reader.workspaces.keys()],['root']);
  assert.equal(reader.desktopWorkspaceCatalog,true);
  reader.request=async method=>{
    if(method==='project/list')throw Error('unavailable');
    return {data:[]};
  };
  await reader.list();
  assert.equal(reader.desktopWorkspaceCatalog,false);
});

test('native workspace catalog includes empty projects and excludes attached sessions without title filters',async()=>{
  const reader=new HistoryReader('unused',{sidebarReader:async()=>({})});
  reader.connect=async()=>{};
  reader.request=async(method,params)=>{
    if(method==='project/list')return {data:['a','b'].map(id=>({id,name:id,roots:[{path:'D:/'+id}]}))};
    if(params.sectionId)return {data:[{id:'visible'}]};
    return {data:[{id:'visible',name:'进度验收',projectId:'a'},{id:'hidden',attachedToThreadId:'visible'},
      {id:'agent',source:{subAgent:{}}},{id:'archived',archived:true}]};
  };
  const rows=await reader.list();
  assert.deepEqual(rows.map(r=>[r.id,r.workspaceId,r.groupId]),[['visible','a','pinned']]);
  assert.deepEqual([...reader.workspaces.keys()],['a','b']);
  assert.equal(reader.desktopWorkspaceCatalog,false);
  assert.ok(!JSON.stringify(rows).includes('D:/'));
});

test('pinned projects stay above recent projects and retain desktop pin order',()=>{
  const state={'local-projects':{a:{id:'a',name:'A',rootPaths:['C:/a']},b:{id:'b',name:'B',rootPaths:['C:/b']},c:{id:'c',name:'C',rootPaths:['C:/c']}},'pinned-project-ids':['b','a'],'electron-persisted-atom-state':{'flat-project-sidebar-preferences-v1':{projectSortMode:'updated_at'}}};
  const rows=groupThreads([{id:'a',cwd:'C:/a',updatedAt:50},{id:'c',cwd:'C:/c',updatedAt:100},{id:'b',cwd:'C:/b',updatedAt:1}],state);
  assert.deepEqual(rows.map(row=>row.id),['b','a','c']);assert.equal(rows[0].projectPinned,true);assert.equal(rows[2].projectPinned,false);assert.equal(rows[0].groupId,'project:b');
  state['pinned-project-ids']=[];assert.deepEqual(groupThreads([{id:'a',cwd:'C:/a',updatedAt:50},{id:'c',cwd:'C:/c',updatedAt:100},{id:'b',cwd:'C:/b',updatedAt:1}],state).map(row=>row.id),['c','a','b']);
});

test('desktop project assignments, explicit projectless chats and custom sections take precedence over cwd',()=>{
  const state={'local-projects':{p:{id:'p',name:'Research',rootPaths:['C:/work']}},'project-order':['p'],'projectless-thread-ids':['loose'],'thread-project-assignments':{assigned:{projectId:'p'}}};
  const rows=groupThreads([{id:'loose',cwd:'C:/work'},{id:'child',cwd:'C:\\work\\nested'},{id:'assigned',cwd:'D:/elsewhere'},{id:'custom',section:{id:'section',name:'Reading'}}],state);
  assert.equal(rows.find(r=>r.id==='loose').groupId,'chats');assert.equal(rows.find(r=>r.id==='child').groupId,'chats');assert.equal(rows.find(r=>r.id==='assigned').groupId,'project:p');assert.equal(rows[0].groupName,'Reading');
  assert.equal(rows.some(r=>'cwd' in r||'rootPaths' in r),false);
});
test('desktop root matching keeps independent chats and respects migrated project ids',async()=>{
  const {homedir}=await import('node:os');
  const {join}=await import('node:path');
  const host=`local:${process.env.CODEX_HOME || join(homedir(),'.codex')}`;
  const state={
    'local-projects':{p:{id:'p',name:'Project',rootPaths:['D:/work/','D:/second']}},
    'app-server-project-id-by-legacy-project-id-by-host':{[host]:{p:'native'}},
    'thread-project-assignments':{removed:{projectId:null}},
  };
  const rows=groupThreads([
    {id:'root',cwd:'\\\\?\\D:\\WORK'},
    {id:'nested',cwd:'D:/work/sub/.local'},
    {id:'assigned',cwd:'D:/work/sub/.local',projectId:'native'},
    {id:'removed',cwd:'D:/work',projectId:'native'},
    {id:'unknown',cwd:'D:/work',projectId:'other'},
    {id:'second',cwd:'D:/second',name:'验收'},
  ],state);
  assert.deepEqual(rows.filter(r=>r.groupId==='project:p').map(r=>r.id),['root','assigned','second']);
  assert.deepEqual(rows.filter(r=>r.groupId==='chats').map(r=>r.id),['nested','removed','unknown']);
});
test('history catalog follows every page and rejects a repeated cursor',async()=>{
  const reader=new HistoryReader('unused',{sidebarReader:async()=>({})});reader.connect=async()=>{};let calls=0;
  reader.request=async(method,params)=>{assert.equal(method,'thread/list');if(params.sectionId)return {data:[]};calls++;return params.cursor?{data:[{id:'last'}]}:{data:Array.from({length:100},(_,i)=>({id:String(i)})),nextCursor:'next'};};
  assert.equal((await reader.list()).length,101);assert.equal(calls,2);
  reader.request=async()=>({data:[],nextCursor:'again'});await assert.rejects(reader.list(),/游标/);
});

test('desktop pin order wins over recency and project placement',async()=>{
  const reader=new HistoryReader('unused',{sidebarReader:async()=>({'pinned-thread-ids':['old']} )});reader.connect=async()=>{};
  reader.request=async(_method,params)=>params.sectionId?{data:[{id:'b'},{id:'a'}]}:{data:[{id:'a',name:'A',updatedAt:50},{id:'b',name:'B',updatedAt:10},{id:'c',name:'C',updatedAt:100}]};
  const rows=await reader.list();assert.deepEqual(rows.map(r=>r.id),['b','a','c']);assert.equal(rows[0].groupName,'置顶');assert.equal(rows[0].pinned,true);
});
