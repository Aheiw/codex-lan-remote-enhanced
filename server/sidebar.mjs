import { readFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import path from 'node:path';
import { existsSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';
export const PINNED_SECTION_ID='01984de2-8f74-7c91-a3b2-5c5e937cf318';

// Read only selected desktop sidebar fields; never forward the persisted state.
export async function desktopSidebar(root = process.env.CODEX_HOME || path.join(homedir(), '.codex')) {
  const file=path.join(root,'.codex-global-state.sqlite');
  if(existsSync(file)){
    const db=new DatabaseSync(file,{readOnly:true});
    try{
      // Only read sidebar keys. Never mix preferences belonging to different accounts.
      const rows=db.prepare(`SELECT scope,key,value FROM settings WHERE
        (scope='global' AND key IN ('local-projects','project-order','thread-project-assignments',
        'projectless-thread-ids','sidebar-project-thread-orders','pinned-thread-ids','pinned-project-ids',
        'app-server-project-id-by-legacy-project-id-by-host')) OR
        (scope LIKE 'electron-owner-atoms:%' AND key IN ('flat-project-sidebar-preferences-v1','unified-sidebar-project-order-v1'))`).all();
      const owners=new Set(rows.filter(r=>r.scope!=='global').map(r=>r.scope));
      const state={},atoms={};
      for(const {scope,key,value} of rows){
        if(scope==='global')state[key]=JSON.parse(value);
        else if(owners.size===1)atoms[key]=JSON.parse(value);
      }
      if(state['local-projects'])return {...state,_desktopCatalog:true,'electron-persisted-atom-state':atoms};
    }finally{db.close();}
  }
  try { return JSON.parse(await readFile(path.join(root, '.codex-global-state.json'), 'utf8')); } catch { return {}; }
}
// Like indexOf, repeated IDs use their first position.
function positions(ids) {
  const result = new Map();
  for (let i = 0; i < ids.length; i++) if (!result.has(ids[i])) result.set(ids[i], i);
  return result;
}

export function groupThreads(threads, state = {}) {
  const projects = Object.values(state['local-projects'] || {});
  const assignments = state['thread-project-assignments'] || {};
  const projectless = new Set(state['projectless-thread-ids'] || []);
  const order = state['project-order'] || [];
  const manual = state['sidebar-project-thread-orders'] || {};
  const prefs = state['electron-persisted-atom-state']?.['flat-project-sidebar-preferences-v1'] || {};
  const pinned=positions(state._desktopPinnedIds??state['pinned-thread-ids']??[]);
  const pinnedProjects=positions(state['pinned-project-ids']||[]);
  const unified=state['electron-persisted-atom-state']?.['unified-sidebar-project-order-v1'];
  const projectOrder=Array.isArray(unified)?unified.filter(id=>typeof id==='string'&&id.startsWith('codex:project:')).map(id=>id.slice(14)):order;
  const projectPositions = positions(projectOrder);
  const manualPositions = new Map();
  const normalized = value => String(value || '').replaceAll('\\', '/').replace(/^\/\/\?\//, '').replace(/\/+$/, '').toLowerCase();
  const byId = new Map(projects.map(project => [project.id, project]));
  const byRoot = new Map();
  for (const project of projects) {
    if(project.nativeId)byId.set(project.nativeId,project);
    for (const root of project.rootPaths || []) {
      const key = normalized(root);
      if (key && !byRoot.has(key)) byRoot.set(key, project);
    }
  }
  const host = `local:${process.env.CODEX_HOME || path.join(homedir(), '.codex')}`;
  const migrated = state['app-server-project-id-by-legacy-project-id-by-host']?.[host];
  for (const [legacy, current] of Object.entries(migrated || {})) {
    if (current && byId.has(legacy) && !byId.has(current)) byId.set(current, byId.get(legacy));
  }
  const result = threads.map((thread, index) => {
    const assigned = assignments[thread.id];
    // Desktop only infers membership at the project root. A nested cwd can be an independent chat.
    // A native move can precede the legacy sidebar assignment. Only honor a
    // native ID matched to a visible project, never an unregistered workspace.
    const projectId = assigned ? assigned.projectId : thread.projectId;
    const project = projectless.has(thread.id) ? undefined
      : assigned || projectId ? byId.get(projectId) : byRoot.get(normalized(thread.cwd));
    const section = thread.section;
    const pinIndex=pinned.get(thread.id),isPinned=pinIndex!==undefined||section?.id===PINNED_SECTION_ID;
    const projectPinIndex=project?pinnedProjects.get(project.id)??-1:-1;
    const groupId = section?.id || (project ? 'project:' + project.id : 'chats');
    const ids = manual[project?.id];
    let sortIndex = index;
    if (isPinned) sortIndex = pinIndex ?? index;
    else if (prefs.chatSortMode === 'manual' && Array.isArray(ids)) {
      if (!manualPositions.has(ids)) manualPositions.set(ids, positions(ids));
      sortIndex = manualPositions.get(ids).get(thread.id) ?? index;
    }
    return { id:thread.id, name:thread.name || thread.preview?.slice(0,70) || '未命名聊天', updatedAt:thread.updatedAt,
      ...(project?{workspaceId:project.id}:{}),
      groupId:isPinned?'pinned':groupId, groupName:isPinned?'置顶':section?.name || project?.name || '其他会话',pinned:isPinned,projectPinned:!isPinned&&!section&&projectPinIndex>=0,
      groupOrder:isPinned?-20000:section ? -1 : projectPinIndex>=0?-10000+projectPinIndex:project ? (projectPositions.get(project.id) ?? projectOrder.length) : projectOrder.length + 1,
      order:sortIndex };
  });
  if(prefs.projectSortMode==='updated_at'){
    const newest=new Map();for(const row of result)if(row.groupId.startsWith('project:')&&!row.projectPinned)newest.set(row.groupId,Math.max(newest.get(row.groupId)||0,Number(row.updatedAt)||0));
    const recent=positions([...newest.keys()].sort((a,b)=>newest.get(b)-newest.get(a)));
    for(const row of result)if(!row.projectPinned&&recent.has(row.groupId))row.groupOrder=recent.get(row.groupId);
  }
  if(prefs.mode==='list'||prefs.mode==='connection')for(const row of result)if(row.groupId==='chats'||row.groupId.startsWith('project:')){row.groupId='chats';row.groupName=prefs.mode==='connection'?'这台电脑':'全部会话';row.groupOrder=order.length+1;}
  return result.sort((a,b) => a.groupOrder-b.groupOrder || a.groupId.localeCompare(b.groupId) || a.order-b.order);
}
