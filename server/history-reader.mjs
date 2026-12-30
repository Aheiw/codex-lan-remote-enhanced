// Separate read-only app-server for persisted metadata/history. Never resumes a thread.
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { readFile, stat } from 'node:fs/promises';
import { join } from 'node:path';
import { resolveCodexHome } from './token-stats.mjs';
import { projectTurnItems, turnStart } from './turn-timeline.mjs';
import { accountUsage } from './account-usage.mjs';
import { desktopSidebar, groupThreads, PINNED_SECTION_ID } from './sidebar.mjs';
import { resolveDesktopBinary } from './desktop-binary.mjs';
import { taskFailure, taskFailureDetail } from './task-failure.mjs';

const modelCatalogPath = () => join(resolveCodexHome(), 'model-catalogs', 'codex-plus-gateway.json');

// The native model/list omits Codex++ group labels for unsuffixed models.
// Only decorate entries the desktop already exposed, never synthesize a route.
export function modelGroupLabels(catalog) {
  const groups = new Map();
  for (const row of catalog?.models || []) {
    const group = String(row.codex_plus_group || '').trim();
    if (!row.slug || !group || group === '自动组' || /[:/@?=\\\r\n]|^(?:sk-|bearer |cpx-route-)/i.test(group) || group.length > 64) continue;
    groups.set(row.slug, groups.has(row.slug) && groups.get(row.slug) !== group ? '' : group);
  }
  return groups;
}
export class HistoryReader {
  constructor(binary, {sidebarReader = desktopSidebar} = {}) { this.binary = binary; this.sidebarReader=sidebarReader;this.pending = new Map(); this.sequence = 0; }
  async connect() {
    if (this.initialized && this.child) return;
    if (this.connecting) return this.connecting;
    this.connecting = this.open();
    try { await this.connecting; } finally { this.connecting = null; }
  }
  async open() {
    const binary = await resolveDesktopBinary(this.binary);
    this.initialCatalogRevision = await this.modelCatalogRevision();
    const child = spawn(binary, ['app-server', '--listen', 'stdio://'], { windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    this.child = child;
    child.stderr.on('data', () => {}); child.stdin.on('error', () => {});
    const failed = () => {
      if (this.child !== child) return;
      this.child = null; this.initialized = false;
      for (const entry of this.pending.values()) { clearTimeout(entry.timer); entry.reject(Error('历史读取连接不可用')); }
      this.pending.clear();
    };
    child.on('error', failed); child.on('exit', failed);
    this.lines = createInterface({ input: child.stdout });
    this.lines.on('line', line => {
      let value; try { value = JSON.parse(line); } catch { return; }
      if (value.method === 'account/updated' || value.method === 'account/rateLimits/updated') this.usageAt = 0;
      if (value.method && value.id !== undefined) {
        child.stdin.write(JSON.stringify({ id: value.id, error: { code: -32601, message: 'Read-only history client' } }) + '\n'); return;
      }
      const entry = this.pending.get(value.id); if (!entry) return;
      this.pending.delete(value.id); clearTimeout(entry.timer);
      if (value.error) entry.reject(Error('历史接口读取失败')); else entry.resolve(value.result);
    });
    await this.request('initialize', { clientInfo: { name: 'codex_lan_history', version: '0.2.0' }, capabilities: { experimentalApi: true } });
    child.stdin.write('{"method":"initialized"}\n');
    this.initialized = true;
  }
  request(method, params) {
    if (!['initialize', 'project/list', 'thread/list', 'thread/turns/list', 'model/list', 'account/rateLimits/read'].includes(method)
        && !(method==='thread/read' && params?.includeTurns===false)) throw Error('历史客户端禁止该操作');
    return new Promise((resolve, reject) => {
      const id = ++this.sequence;
      const timer = setTimeout(() => { this.pending.delete(id); reject(Error('历史读取超时')); }, 15000);
      this.pending.set(id, { resolve, reject, timer });
      this.child.stdin.write(JSON.stringify({ id, method, params }) + '\n', error => {
        if (error) { this.pending.delete(id); clearTimeout(timer); reject(Error('历史读取连接不可用')); }
      });
    });
  }
  async catalogPages(method, params, label) {
    const rows = [], seen = new Set();
    let cursor;
    do {
      const page = await this.request(method, { limit: 100, ...params, ...(cursor ? {cursor} : {}) });
      rows.push(...(page.data || []));
      cursor = page.nextCursor;
      if (cursor && seen.has(cursor)) throw Error(`${label}分页游标重复`);
      if (cursor) seen.add(cursor);
    } while (cursor);
    return rows;
  }
  async projectCatalog() {
    const sidebar=await this.sidebarReader();
    const projects=new Map(Object.values(sidebar['local-projects']||{}).map(p=>[p.id,p]));
    let nativeProjects;
    try{
      const native=await this.catalogPages('project/list', {}, '项目');
      const legacyRoots = new Map();
      for (const project of projects.values()) {
        if (project.nativeId) continue;
        for (const root of project.rootPaths || []) {
          const key = root.toLowerCase();
          if (!legacyRoots.has(key)) legacyRoots.set(key, []);
          legacyRoots.get(key).push(project.id);
        }
      }
      for(const p of native){
        const rootPaths=p.roots?.map(r=>r.path).filter(Boolean);
        if(!p.id||!p.name||!rootPaths?.length)continue;
        const matches=legacyRoots.get(rootPaths[0].toLowerCase());
        const id=matches?.find(key=>!projects.get(key).nativeId)||p.id;
        if(sidebar._desktopCatalog&&!projects.has(id))continue;
        projects.set(id,{...(projects.get(id)||{id,name:p.name,rootPaths}),nativeId:p.id});
      }
      nativeProjects = native;
    }catch{ /* Older app servers expose only legacy projects. */ }
    sidebar['local-projects']=Object.fromEntries(projects);
    const workspaces=new Map([...projects].filter(([id,p])=>typeof id==='string' && id.trim() &&
      typeof p.name==='string' && p.name.trim() && Array.isArray(p.rootPaths) && typeof p.rootPaths[0]==='string' && p.rootPaths[0]));
    return {sidebar,workspaces,nativeProjects};
  }
  async freshWorkspace(id) {
    await this.connect();
    // Use the same visibility and native ID rules as list(), without publishing
    // a partial sidebar or waiting for unrelated thread and pin pages.
    const {sidebar,workspaces,nativeProjects} = await this.projectCatalog();
    if (this.desktopWorkspaceCatalog && (!sidebar._desktopCatalog || !nativeProjects)) return;
    const project = workspaces.get(id);
    if (project?.nativeId) {
      const native = nativeProjects?.find(row=>row.id===project.nativeId);
      if (native?.roots?.[0]?.path?.toLowerCase() !== project.rootPaths[0].toLowerCase()) return;
    }
    return project;
  }
  async list() {
    await this.connect();
    const threads = (await this.catalogPages('thread/list', { sourceKinds: [], sortKey: 'updated_at' }, '会话目录'))
      .filter(row => !row.ephemeral && !row.archived && !row.attachedToThreadId &&
        !row.source?.subAgent && !['subAgent','subagent'].includes(row.source));
    const {sidebar,workspaces,nativeProjects} = await this.projectCatalog();
    try {
      const pinned = await this.catalogPages('thread/list', { sectionId: PINNED_SECTION_ID, sortKey:'section_position' }, '置顶');
      sidebar._desktopPinnedIds = pinned.map(row => row.id);
    } catch { /* Older desktop versions retain legacy pin order. */ }
    const rows = groupThreads([...new Map(threads.map(row=>[row.id,row])).values()], sidebar);
    // Only publish roots after the matching sidebar snapshot is complete.
    this.desktopWorkspaceCatalog = sidebar._desktopCatalog === true && !!nativeProjects;
    this.threadDirectories=new Map(threads.filter(row=>typeof row.cwd==='string'&&row.cwd).map(row=>[row.id,row.cwd]));
    this.workspaces=workspaces;
    return rows;
  }
  async queuedMessages(threadId){
    const sidebar=await this.sidebarReader();const rows=sidebar['queued-follow-ups']?.[threadId];return Array.isArray(rows)?rows:[];
  }
  async modelCatalogRevision() {
    try {
      const info = await stat(modelCatalogPath(), {bigint:true});
      return `${info.ino}:${info.mtimeNs}:${info.size}`;
    } catch { return ''; }
  }
  async models(revision) {
    await this.connect();
    revision ??= await this.modelCatalogRevision();
    // Codex++ can replace its catalog while app-server still has the startup list.
    // Never restart the reader servicing in-flight history and sidebar requests.
    if (this.initialCatalogRevision !== undefined && revision !== this.initialCatalogRevision) {
      const fresh = new HistoryReader(this.binary);
      try {
        await fresh.connect();
        return await fresh.readModels();
      } finally { fresh.close(); }
    }
    return this.readModels();
  }
  async readModels() {
    let groups = new Map();
    try {
      groups = modelGroupLabels(JSON.parse(await readFile(modelCatalogPath(), 'utf8')));
    } catch { /* Native installs have no Codex++ catalog. */ }
    const result=[];let cursor;
    for(let page=0;page<5;page++){
      const value=await this.request('model/list',{limit:100,includeHidden:false,...cursor?{cursor}:{}});
      result.push(...(value.data||[]).filter(model=>!model.hidden).map(model=>({
        model:model.model,displayName:model.displayName||model.model,description:model.description||'',
        defaultEffort:model.defaultReasoningEffort,
        efforts:(model.supportedReasoningEfforts||[]).map(option=>option.reasoningEffort),
        effortOptions:(model.supportedReasoningEfforts||[]).map(option=>({effort:option.reasoningEffort,description:option.description||''})),
        serviceTiers:(model.serviceTiers||[]).map(tier=>({id:tier.id,name:tier.name,description:tier.description||''})),
      })));
      cursor=value.nextCursor;if(!cursor)break;
    }
    for (const row of result) {
      const group = groups.get(row.model);
      if (group && !/[（(][^()（）]+[）)]$/.test(row.displayName)) row.displayName += `（${group}）`;
    }
    return result;
  }
  async usage() {
    if (this.usageCache && Date.now() - this.usageAt < 55000) return this.usageCache;
    if (this.usageLoading) return this.usageLoading;
    this.usageLoading = (async () => {
      try {
        await this.connect();
        this.usageCache = accountUsage(await this.request('account/rateLimits/read', {excludeResetCreditDetails:true}));
      } catch {
        this.usageCache = this.usageCache ? {...this.usageCache,stale:true} : {available:false,primary:null,secondary:null,updatedAt:null,stale:true};
      }
      this.usageAt = Date.now(); return this.usageCache;
    })();
    try { return await this.usageLoading; } finally { this.usageLoading = null; }
  }
  async rawTurns(threadId, limit) {
    await this.connect();
    const value = await this.request('thread/turns/list', { threadId, limit, sortDirection: 'desc', itemsView: 'full' });
    return value.data || [];
  }
  async childSummary(parentId,threadId,restoreResult) {
    await this.connect();
    const {thread}=await this.request('thread/read',{threadId,includeTurns:false});
    const spawn=thread?.source?.subAgent?.thread_spawn;
    if(thread?.id!==threadId||(thread.parentThreadId??spawn?.parent_thread_id)!==parentId)return null;
    const name=String(thread.agentNickname||spawn?.agent_nickname||'').trim().slice(0,128);
    if(!restoreResult)return {name};
    // A spawn can be the last recorded parent event when the phone missed completion.
    const [last]=await this.rawTurns(threadId,1).catch(()=>[]);
    const status=last?.status?.type||last?.status;
    if(!['completed','failed','interrupted'].includes(status))return {name};
    const message=last.items?.findLast(item=>item.type==='agentMessage')?.text;
    return {name,status,message};
  }
  async turns(threadId, {limit=50} = {}) {
    const data = await this.rawTurns(threadId,limit);
    return this.projectTurns(data);
  }
  async page(threadId,{limit,cursor}){
    await this.connect();
    const result=await this.request('thread/turns/list',{threadId,limit,sortDirection:'desc',itemsView:'full',...(cursor?{cursor}:{})});
    return {turns:this.projectTurns(result.data||[]),nextCursor:result.nextCursor||null};
  }
  projectTurns(data){
    return data.slice().reverse().map(turn => ({
      id: turn.id, status: turn.status, startedAtMs: turnStart(turn), failureReason:taskFailure(turn),
      failureDetail: taskFailureDetail(turn),
      ...projectTurnItems(turn),
    }));
  }
  close() {
    const child = this.child; this.child = null; this.initialized = false;
    for (const entry of this.pending.values()) { clearTimeout(entry.timer); entry.reject(Error('历史读取已关闭')); } this.pending.clear();
    this.lines?.close(); child?.stdin.end(); const timer = setTimeout(() => child?.kill(), 500); timer.unref();
  }
}
