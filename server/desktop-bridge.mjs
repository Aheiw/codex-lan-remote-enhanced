import { EventEmitter } from 'node:events';
import { createDesktopClient } from './modern-desktop.mjs';
import { attachmentText } from './attachment-input.mjs';
import { messageFiles, uploadRevision } from './chat-files.mjs';
import { turnTimeline } from './turn-timeline.mjs';
import { ThreadState, getTurns, summarizeThread, activeTurn } from './thread-state.mjs';
import { pendingQuestions, validateAnswers } from './user-questions.mjs';
import { TokenStatsReader, parseModelSetting, isRouteId } from './token-stats.mjs';
import { ProviderBalanceReader } from './provider-balance.mjs';
import { CodexXPromptStore } from './codexx-prompts.mjs';
import { randomUUID } from 'node:crypto';
import { projectTasks } from './thread-tasks.mjs';

function sameProxyStatus(left, right) {
  if (left === right) return true;
  if (left == null || right == null) return left == null && right == null;
  return left.phase === right.phase
    && left.model === right.model
    && left.relayName === right.relayName
    && left.firstTokenMs === right.firstTokenMs
    && left.startedAtMs === right.startedAtMs
    && left.autoRetries === right.autoRetries
    && left.attempts === right.attempts
    && left.estimatedOutputTokens === right.estimatedOutputTokens
    && left.additional === right.additional
    && left.lastError === right.lastError;
}

export class DesktopBridge extends EventEmitter {
  constructor(threads, { clientFactory = options => createDesktopClient(options), historyReader,backgroundHistoryReader=historyReader, allowSelectedChats = false,chatCreator, tokenStats, promptStore, providerCachePath, balances } = {}) {
    super();
    this.entries = new Map(threads.map(thread => [thread.id, { ...thread, writable: true, history: [], store: new ThreadState(), ready: false, consumed: new Set() }]));
    this.historyReader = historyReader;
    this.backgroundHistoryReader=backgroundHistoryReader;
    this.allowSelectedChats = allowSelectedChats;
    this.chatCreator=chatCreator;
    this.tokenStats = tokenStats || new TokenStatsReader({ requestLogProvider: () => this.client?.recentRequests?.() || [], providerCachePath });
    this.balances = balances || new ProviderBalanceReader();
    this.promptStore = promptStore || new CodexXPromptStore();
    this.catalogRows = threads;
    this.catalogSynced = false;
    this.clientFactory = clientFactory;
    this.generation = 0;
    this.modelSettingsSequence = 0;
    this.connectAttempts = 0;
    this.closed = false;
    this.refreshTimer = setInterval(() => {
      if (!this.closed && this.client?.initialized) for (const entry of this.entries.values()) {
        if (!entry.ready && !entry.retryTimer && !entry.repairTimer) void this.hydrate(entry, this.generation);
      }
    }, 10000);
    this.refreshTimer.unref();
  }
  async connect() {
    if (this.closed) return;
    clearTimeout(this.reconnectTimer);
    this.reconnectTimer = null;
    const generation = ++this.generation;
    this.client?.close();
    let readinessChanged = false;
    for (const entry of this.entries.values()) {
      const status = this.connectAttempts ? 'retrying' : 'connecting';
      if (entry.ready || entry.liveSyncStatus !== status || entry.liveSyncStage !== 'bridge' || entry.liveSyncAttempts !== this.connectAttempts) readinessChanged = true;
      this.clearLiveSyncWait(entry);
      entry.ready = false;
      entry.liveSyncStatus = status;
      this.setLiveSyncStage(entry, 'bridge');
      entry.liveSyncAttempts = this.connectAttempts;
      clearTimeout(entry.retryTimer);
      entry.retryTimer = null;
      clearTimeout(entry.proxyTimeout);
      delete entry.requestStatus;
    }
    if (readinessChanged) this.emit('changed');
    const client = this.clientFactory({
      historyReader: this.historyReader,
      controlThreadIds: [...this.entries.values()].filter(entry => entry.writable).map(entry => entry.id),
      timeoutMs: 30000,
    });
    this.client = client;
    client.on('queuedMessages',({conversationId,messages})=>{if(generation!==this.generation)return;const entry=this.entries.get(conversationId);if(!entry)return;entry.nativeQueue=messages;entry.queueEpoch=(entry.queueEpoch||0)+1;this.emit('changed');});
    client.on('proxyStatus', ({ conversationId, status, observedAtMs }) => {
      const entry = this.entries.get(conversationId);
      if (generation !== this.generation || !entry) return;
      clearTimeout(entry.proxyTimeout);
      const changed = !sameProxyStatus(entry.requestStatus, status);
      if (changed) entry.requestStatus = status || null;
      if (status) {
        entry.proxyTimeout = setTimeout(() => {
          if (this.closed || generation !== this.generation || this.entries.get(conversationId) !== entry) return;
          entry.requestStatus = null;
          this.emit('changed', true);
        }, Math.max(0, observedAtMs + 10000 - Date.now()));
        entry.proxyTimeout.unref();
      }
      if (changed) this.emit('changed', true);
    });
    client.on('historyReplacing', ({ conversationId, editEpoch }) => {
      const entry = this.entries.get(conversationId);
      if (generation !== this.generation || !entry) return;
      // A repair or a disconnect can discard the client before the new
      // window arrives. Never seed that watch with the pre-edit timeline.
      entry.pendingReplacement = {id:conversationId, editEpoch, replacementPending:true, turns:[]};
      entry.ready = false;
      entry.liveSyncStatus = 'connecting';
      this.setLiveSyncStage(entry, 'snapshot');
      this.emit('changed');
    });
    client.on('threadState', ({ conversationId, change, urgent }) => {
      if (generation !== this.generation) return;
      const entry = this.entries.get(conversationId);
      if (!entry) return;
      try {
        entry.store.apply(change);
        delete entry.pendingReplacement;
        if (entry.repairPending || entry.store.state.resuming) {
          if (entry.store.state.resuming) {
            if (entry.ready) {
              entry.ready = false;
              entry.liveSyncStatus = 'connecting';
            }
            this.setLiveSyncStage(entry, 'snapshot');
          }
          this.emit('changed', urgent);
          return;
        }
        entry.ready = true;
        entry.liveSyncAttempts = 0;
        entry.liveSyncStatus = 'ready';
        this.clearLiveSyncWait(entry);
        this.setLiveSyncStage(entry, '');
        clearTimeout(entry.retryTimer);
        entry.retryTimer = null;
        const latest = getTurns(entry.store.state).at(-1);
        const status = latest?.status || '';
        const replying = status === 'inProgress' && latest.items?.at(-1)?.type === 'agentMessage';
        this.emit('changed', urgent, replying ? conversationId : undefined);
        const completedTransition = entry.lastMetricsTurnId !== latest?.turnId || entry.lastMetricsStatus !== status;
        const selection = entry.store.state?.latestThreadSettings?.model;
        const switched = !!selection && !!entry.lastSelection && entry.lastSelection !== selection;
        if (selection) entry.lastSelection = selection;
        if (switched || (status && status !== 'inProgress' && completedTransition) || Date.now() - (entry.metricsAt || 0) > 2500) {
          entry.lastMetricsTurnId = latest?.turnId;
          entry.lastMetricsStatus = status;
          void this.refreshTurnMetrics(entry, { force: switched || status !== 'inProgress' });
        }
      }
      catch { this.repairEntry(entry, generation); }
    });
    client.on('disconnected', () => {
      if (generation !== this.generation || this.closed) return;
      // Invalidate queued snapshots immediately, including the reconnect delay.
      ++this.generation;
      for (const entry of this.entries.values()) {
        entry.ready = false;
        entry.liveSyncStatus = 'disconnected';
        this.clearLiveSyncWait(entry);
        clearTimeout(entry.repairTimer);
        entry.repairTimer = null;
        clearTimeout(entry.retryTimer);
        entry.retryTimer = null;
      }
      this.emit('changed'); this.scheduleReconnect();
    });
    client.on('protocolMismatch', ({ conversationId } = {}) => {
      if(generation!==this.generation||this.closed)return;
      const entry=this.entries.get(conversationId);
      if(entry)this.repairEntry(entry,generation);
    });
    try {
      await client.connect();
      if (generation !== this.generation || this.closed) return;
      this.connectAttempts = 0;
      for (const entry of this.entries.values()) {
        if (!entry.ready) entry.liveSyncAttempts = 0;
      }
      await Promise.allSettled([...this.entries.values()].map(entry => this.hydrate(entry, generation)));
    } catch {
      if (generation !== this.generation || this.closed) return;
      this.connectAttempts++;
      for (const entry of this.entries.values()) {
        if (entry.ready) continue;
        entry.liveSyncStatus = 'retrying';
        this.setLiveSyncStage(entry, 'bridge');
        entry.liveSyncAttempts = this.connectAttempts;
      }
      this.emit('changed');
      this.scheduleReconnect();
    }
  }
  async refreshCatalog({ force = false } = {}) {
    if (!this.historyReader || (!force && this.catalogAt && Date.now() - this.catalogAt <= 15000)) return;
    // Selecting a chat and refreshing the sidebar can arrive together after a reconnect.
    if (this.catalogRead) {
      if (!force) return this.catalogRead;
      await this.catalogRead;
      return this.refreshCatalog({ force: true });
    }
    this.catalogRead = this.readCatalog().finally(() => { this.catalogRead = null; });
    return this.catalogRead;
  }
  async readCatalog() {
    try {
      const listed = await this.historyReader.list();
      const previousRows = new Map(this.catalogRows.map(row => [row.id, row]));
      const nextRows = [...listed];
      this.catalogAt = Date.now();
      this.catalogSynced = true;
      const activeById = new Map(listed.map(row => [row.id, row]));
      let changed = false;
      for (const [id, entry] of [...this.entries.entries()]) {
        const nextRow = activeById.get(id);
        if (!nextRow) {
          if (entry.createdAt && !entry.seenInCatalog && Date.now() - entry.createdAt < 30 * 60 * 1000) {
            nextRows.push(previousRows.get(id) || { id: entry.id, name: entry.name, groupId: entry.groupId, groupName: entry.groupName, groupOrder: entry.groupOrder, updatedAt: entry.updatedAt });
            continue;
          }
          this.client?.unfollowThread?.(id);
          clearTimeout(entry.repairTimer);
          clearTimeout(entry.retryTimer);
          clearTimeout(entry.proxyTimeout);
          this.stopLiveSyncWaitTimer(entry);
          this.entries.delete(id);
          changed = true;
        } else {
          entry.seenInCatalog = true;
          if (nextRow.name && entry.name !== nextRow.name) {
            entry.name = nextRow.name;
            entry.autoName = false;
            changed = true;
          }
        }
      }
      if(!changed)changed=nextRows.length!==this.catalogRows.length||nextRows.some((row,index)=>{
        const previous=this.catalogRows[index];
        return ['id','groupId','groupName','groupOrder','order','name','pinned','workspaceId'].some(k=>previous?.[k]!==row[k]);
      });
      this.catalogRows = nextRows;
      if (changed) this.emit('changed');
      return true;
    } catch { return false; } // Cached rows are still readable, but not a fresh project authorization.
  }
  async catalog() {
    await this.refreshCatalog();
    const rows = new Map(this.catalogRows.map(row => [row.id, row]));
    for (const entry of this.entries.values()) {
      // Once the desktop catalog has synced, never resurrect archived or deleted entries into ungrouped chats.
      const unmaterializedNew = entry.createdAt && !entry.seenInCatalog && Date.now() - entry.createdAt < 30 * 60 * 1000;
      if (this.historyReader && this.catalogSynced && !rows.has(entry.id) && !unmaterializedNew) continue;
      const base = rows.get(entry.id);
      if (base?.name) entry.name = base.name;
      rows.set(entry.id, { ...(base || { groupId: entry.groupId, groupName: entry.groupName, groupOrder: entry.groupOrder, updatedAt: entry.updatedAt }), id: entry.id, name: base?.name || entry.name });
    }
    return [...rows.values()];
  }
  async reloadThreads(threadId, authorized) {
    if (this.reloading) throw Object.assign(Error('正在重新加载会话'), {status:429});
    this.reloading = true;
    try {
      const generation = this.generation;
      const check = () => {
        if (!authorized()) throw Object.assign(Error('设备授权已撤销'), {status:401});
        if (this.closed || this.generation !== generation)
          throw Object.assign(Error('桌面连接已变化，请重试'), {status:409});
      };
      check();
      if (this.historyReader && !await this.refreshCatalog({force:true}))
        throw Object.assign(Error('无法重新读取电脑会话列表'), {status:503});
      check();
      if (threadId && !this.catalogRows.some(row => row.id === threadId))
        throw Object.assign(Error('会话不在当前列表中'), {status:403});
      // Unopened chats use the phone's normal read-only history path. Never
      // select, resume or evict a conversation to populate a sidebar preview.
      const pending = [...this.entries.values()].filter(entry => !threadId || entry.id === threadId);
      const failed = [];
      const read = async () => {
        while (pending.length && authorized() && !this.closed && generation === this.generation) {
          const entry = pending.shift();
          if (this.entries.get(entry.id) !== entry) continue;
          try {
            await this.reloadEntry(entry, generation, authorized);
          } catch {
            if (this.entries.get(entry.id) === entry) failed.push(entry.id);
          }
        }
      };
      await Promise.all([read(), read()]);
      check();
      return {failed};
    } finally {
      this.reloading = false;
    }
  }
  async reloadEntry(entry, generation, authorized) {
    const client = this.client;
    if (!client?.initialized) throw Error('实时连接未就绪');
    if (!entry.ready) {
      await this.hydrate(entry, generation, {forceHistory:true});
      await entry.liveExtrasLoad;
    }
    const owner = entry.owner;
    const current = () => authorized() && entry.ready && this.isCurrentOwner(entry, client, generation, owner);
    // Drain a pre-click read before replacing its cache. A normal follow
    // would reset pending requests on a healthy native watch.
    await entry.persistedLoad;
    if (!current()) throw Error('会话已变化');
    const live = client.refreshAfterEdit
      ? client.refreshAfterEdit(entry.id, false)
      : client.loadHistory(entry.id, owner);
    const [snapshot, history] = await Promise.allSettled([live, this.historyReader?.turns(entry.id)]);
    if (!current()) throw Error('会话已变化');
    if (history.status === 'fulfilled' && history.value) {
      entry.history = history.value;
      entry.historyError = false;
    }
    if (snapshot.status === 'fulfilled' && snapshot.value !== false) entry.historyReady = true;
    this.emit('changed', true);
    if (snapshot.status === 'rejected' || snapshot.value === false || history.status === 'rejected')
      throw Error('会话未完整加载');
  }
  async sidebarStatus(ids) {
    const client = this.client;
    if (!client?.initialized || this.closed) return {};
    const known = new Set(this.catalogRows.map(row => row.id));
    const pending = ids.filter(id => this.entries.has(id) || (this.allowSelectedChats && known.has(id)));
    const working = Object.create(null);
    const deadline = Date.now() + 3500;
    const read = async () => {
      while (pending.length && Date.now() < deadline && client === this.client && client.initialized && !this.closed) {
        const id = pending.shift();
        const entry = this.entries.get(id);
        try {
          if (client.threadStatus) {
            const active = await client.threadStatus(id);
            if (typeof active === 'boolean') working[id] = active;
          } else if (entry?.ready) {
            working[id] = !!activeTurn(entry.store.state);
          }
        } catch { /* A missing or inaccessible chat has no confirmed status. */ }
      }
    };
    await Promise.all(Array.from({length:Math.min(4,pending.length)}, read));
    return client === this.client && client.initialized && !this.closed ? working : {};
  }
  async toolDetail(threadId, turnId, itemId) {
    const entry = this.entries.get(threadId);
    const live = getTurns(entry?.store.state).find(turn => turn.turnId === turnId);
    let item = live?.items?.find(row => row.id === itemId);
    if (!item && this.backgroundHistoryReader?.rawTurns) {
      const history = await this.backgroundHistoryReader.rawTurns(threadId, 50);
      item = history.find(turn => turn.id === turnId)?.items?.find(row => row.id === itemId);
    }
    const [row] = turnTimeline([item], { detail: true });
    return row?.type === 'tool' ? row : null;
  }
  async usage(date, threadId) {
    const [quota, tokenStats, currentThread] = await Promise.all([
      this.historyReader?.usage ? this.historyReader.usage() : Promise.resolve({available:false,primary:null,secondary:null,updatedAt:null,stale:true}),
      this.tokenStats ? this.tokenStats.dailySummary(date).catch(() => null) : Promise.resolve(null),
      this.tokenStats && threadId ? this.tokenStats.threadSummary(threadId, date).catch(() => null) : Promise.resolve(null),
    ]);
    const combinedStats = tokenStats
      ? { ...tokenStats, ...(currentThread ? { currentThread } : {}) }
      : (currentThread ? { currentThread } : null);
    const entry = this.entries.get(threadId);
    const state = entry?.store.state;
    const selectedModel = state?.latestThreadSettings?.model || state?.latestModel || entry?.modelSettings?.model || '';
    const selected = parseModelSetting(selectedModel);
    const currentProvider = [
      selected.provider, currentThread?.routedProvider, this.tokenStats?.lastRoutes?.get(threadId)?.provider,
      !selectedModel || currentThread?.latestProvider === 'openai' ? currentThread?.latestProvider : '',
    ].find(provider => provider && !isRouteId(provider)) || '';
    const balance = currentProvider ? await this.balances.forProvider(currentProvider).catch(() => null) : null;
    return {
      ...quota,
      available: !!(quota?.available || combinedStats || balance),
      updatedAt: Date.now(),
      ...(balance ? { balance, stale: false } : {}),
      currentProvider, selectedModel,
      currentModel: selected.model || currentThread?.latestModel || '',
      ...(combinedStats ? { tokenStats: combinedStats } : {}),
    };
  }
  async availableModels(checkCatalog = false) {
    if (!this.historyReader?.models) throw Error('当前桌面版本不支持模型列表');
    const cached = this.modelCatalog && Date.now()-this.modelCatalogAt < 60000;
    if (cached && !checkCatalog) return this.modelCatalog;
    const revision = await this.historyReader.modelCatalogRevision?.();
    if (cached && revision === this.modelCatalogRevision) return this.modelCatalog;
    if (this.loadingModels) {
      await this.loadingModels;
      if (revision !== this.modelCatalogRevision) return this.availableModels(true);
      return this.modelCatalog;
    }
    this.loadingModels = this.historyReader.models(revision).then(models => {
      this.modelCatalogRevision = revision;
      this.modelCatalogAt = Date.now();
      return this.modelCatalog = models;
    }).finally(() => { this.loadingModels = null; });
    return this.loadingModels;
  }
  isCurrentOwner(entry, client, generation, owner) {
    return !this.closed && this.generation === generation && this.client === client
      && this.entries.get(entry.id) === entry && entry.owner === owner;
  }
  rememberModelSettings(entry, settings, version = ++this.modelSettingsSequence) {
    // Order reads by when they started and writes by when they were verified.
    if (version <= (entry.modelSettingsVersion ?? 0)) return;
    entry.modelSettings = settings;
    entry.modelSettingsVersion = version;
  }
  async displayMetrics(threadId) {
    const metrics = await this.tokenStats.threadTurnMetrics(threadId);
    if (![...metrics.values()].some(m=>m.modelChanges?.length)) return metrics;
    const models = await this.availableModels().catch(()=>this.modelCatalog || []);
    const names = new Map(models.map(row=>[row.model, row.displayName]));
    const label = id => (names.get(id) || parseModelSetting(id).model).replace(/-(Sol|Astra|Luna|Terra)(?=（|$)/ig,' $1');
    const result = new Map(metrics);
    for (const [id, m] of metrics) if (m.modelChanges) {
      const modelChanges = m.modelChanges.map(c=>({from:label(c.from),to:label(c.to)}))
        .filter(c=>c.from && c.to && c.from!==c.to);
      result.set(id,{...m, modelChanges});
    }
    return result;
  }
  async refreshTurnMetrics(entry, { force = false } = {}) {
    if (!this.tokenStats || !entry || this.closed) return;
    if (entry.metricsLoading) { if (force) entry.metricsPending = true; return; }
    if (!force && entry.metricsAt && Date.now() - entry.metricsAt < 1500) return;
    entry.metricsLoading = true;
    try {
      const next = await this.displayMetrics(entry.id);
      entry.metricsAt = Date.now();
      const prevSig = entry.metricsSig || '';
      const nextSig = JSON.stringify([...next.entries()]);
      if (prevSig !== nextSig) {
        entry.turnMetrics = next;
        entry.metricsSig = nextSig;
        entry.metricsEpoch = (entry.metricsEpoch || 0) + 1;
        this.emit('changed');
      }
    } catch { /* Metrics stay optional if rollout file is absent. */ }
    finally {
      entry.metricsLoading = false;
      if (entry.metricsPending && this.entries.get(entry.id) === entry) {
        entry.metricsPending = false;
        void this.refreshTurnMetrics(entry,{force:true});
      }
    }
  }
  async requireManagedThread(threadId) {
    if (!this.allowSelectedChats || !this.chatCreator) throw Error('请先在电脑允许手机控制和新建会话');
    const row = (await this.catalog()).find(item => item.id === threadId);
    if (!row) {
      const error = Error('聊天已不存在于本机列表中');
      error.code = 'THREAD_NOT_FOUND';
      throw error;
    }
    return row;
  }
  dropEntry(threadId) {
    const entry = this.entries.get(threadId);
    if (entry) {
      this.client?.unfollowThread?.(threadId);
      clearTimeout(entry.repairTimer);
      clearTimeout(entry.retryTimer);
      clearTimeout(entry.proxyTimeout);
      this.stopLiveSyncWaitTimer(entry);
      this.entries.delete(threadId);
    }
    this.catalogRows = this.catalogRows.filter(row => row.id !== threadId);
    this.catalogAt = Date.now();
    this.emit('changed');
  }
  async renameThread(threadId, name) {
    await this.requireManagedThread(threadId);
    if (typeof this.chatCreator.rename !== 'function') throw Error('当前桌面版本不支持重命名会话');
    const result = await this.chatCreator.rename({ threadId, name });
    const entry = this.entries.get(threadId);
    if (entry) {
      entry.name = result.name;
      entry.autoName = false;
    }
    this.catalogRows = this.catalogRows.map(row => row.id === threadId ? { ...row, name: result.name } : row);
    this.catalogAt = Date.now();
    this.emit('changed');
    return result;
  }
  async pinThread(threadId, pinned) {
    await this.requireManagedThread(threadId);
    if (typeof this.chatCreator.pin !== 'function') throw Error('当前桌面版本不支持置顶会话');
    const result = await this.chatCreator.pin({ threadId, pinned: !!pinned });
    this.catalogAt = 0;
    await this.refreshCatalog({ force: true });
    this.emit('changed');
    return result;
  }
  async archiveThread(threadId) {
    await this.requireManagedThread(threadId);
    const client = this.client;
    let result;
    if (client?.initialized && client.archiveAvailable) {
      client.enableThreadControl(threadId);
      result = await client.archiveThread(threadId);
    } else {
      if (typeof this.chatCreator.archive !== 'function') throw Error('当前桌面版本不支持归档会话');
      result = await this.chatCreator.archive({ threadId });
    }
    this.dropEntry(threadId);
    return result;
  }
  async deleteThread(threadId) {
    await this.requireManagedThread(threadId);
    if (typeof this.chatCreator.delete !== 'function') throw Error('当前桌面版本不支持删除会话');
    const result = await this.chatCreator.delete({ threadId });
    this.dropEntry(threadId);
    return result;
  }
  async createThread({baseThreadId,workspaceId,name}, authorized = () => true){
    if(!this.allowSelectedChats||!this.chatCreator)throw Error('请先在电脑允许手机选择和新建会话');
    let project, base;
    if (workspaceId !== undefined) {
      const selected = this.historyReader?.workspaces?.get(workspaceId);
      if (baseThreadId !== undefined || !selected)
        throw Error('项目工作区不可用，请刷新会话列表后重试');
      if (this.historyReader.freshWorkspace) {
        project = await this.historyReader.freshWorkspace(workspaceId).catch(()=>undefined);
      } else if (await this.refreshCatalog({force:true})) {
        project = this.historyReader.workspaces.get(workspaceId);
      }
      if (!project?.rootPaths?.[0] || project.id !== workspaceId ||
          project.rootPaths[0] !== selected.rootPaths[0] || project.nativeId !== selected.nativeId)
        throw Error('项目工作区已变化，请刷新会话列表后重试');
      const groupId = 'project:' + project.id;
      base = {groupId, groupName:project.name, groupOrder:this.catalogRows.find(r=>r.groupId===groupId)?.groupOrder??0};
    } else {
      base = (await this.catalog()).find(row=>row.id===baseThreadId);
    }
    if(!base)throw Error('项目工作区不可用，请刷新会话列表后重试');
    const creator = this.chatCreator;
    const permitted = () => authorized() && !this.closed && this.allowSelectedChats && creator && creator === this.chatCreator;
    const canStart = () => {
      if (!permitted()) return false;
      if (!project) return true;
      const current = this.historyReader.workspaces.get(workspaceId);
      if (current?.rootPaths?.[0] !== project.rootPaths[0] || current.nativeId !== project.nativeId)
        throw Error('项目工作区已变化，请刷新会话列表后重试');
      return true;
    };
    if (!canStart()) throw Object.assign(Error('设备授权已撤销'), {status:401});
    const cwd=project?.rootPaths[0]||this.entries.get(baseThreadId)?.store.state?.cwd||this.historyReader?.threadDirectories?.get(baseThreadId);if(!cwd)throw Error('当前会话工作目录未就绪，请选择其他项目');
    const title=typeof name==='string'?name.trim().slice(0,80):'';
    const created=await creator.create({cwd,name:title,model:this.entries.get(baseThreadId)?.store.state?.latestModel,...(project?.nativeId?{projectId:project.nativeId}:{})}, canStart);
    if (!permitted()) throw Object.assign(Error('设备授权已撤销，请在电脑检查创建结果'), {status:401,reason:'OUTCOME_UNCONFIRMED'});
    const row={id:created.id,name:created.name,groupId:base.groupId==='pinned'?'chats':base.groupId,groupName:base.groupId==='pinned'?'其他会话':base.groupName,groupOrder:base.groupOrder,updatedAt:Date.now()/1000};
    if(project)row.workspaceId=project.id;
    this.catalogRows = this.catalogRows.filter(item=>item.id!==created.id);
    this.catalogRows.push(row);
    const entry={...row,createdAt:Date.now(),seenInCatalog:false,autoName:!title,writable:true,history:[],store:new ThreadState(),ready:false,consumed:new Set()};
    this.entries.set(created.id,entry);
    this.client?.enableThreadControl(created.id);
    this.emit('changed');
    // The chat is persisted. Neither window activation nor live hydration is part of the receipt.
    void Promise.resolve().then(()=>creator.show(created.id)).catch(()=>{});
    void this.hydrate(entry,this.generation,{forceHistory:true});
    return {id:created.id,name:created.name};
  }
  async history(threadId, { limit = 10, paged=false, cursor } = {}) {
    if(paged){
      const entry=this.entries.get(threadId);
      if(!entry||!this.historyReader?.page)throw Error('请先打开聊天并更新电脑插件');
      const page=await this.historyReader.page(threadId,{limit:Math.max(1,Math.min(20,limit)),cursor});
      if(this.entries.get(threadId)!==entry)throw Error('聊天已变化，请重新打开');
      return {id:threadId,...page,turns:page.turns.map(turn=>{
        const usage=entry.turnMetrics?.get(turn.id);
        return usage ? {...turn,usage} : turn;
      })};
    }
    const row=(await this.catalog()).find(row=>row.id===threadId);
    if(!row || !this.historyReader)throw Error('聊天不在可同步列表中');
    const bounded = Math.max(1, Math.min(50, Number(limit) || 10));
    // Background history reads never acquire desktop writer ownership or load media.
    const [historyTurns, metricsMap] = await Promise.all([
      this.backgroundHistoryReader.turns(threadId,{limit:bounded}),
      this.tokenStats ? this.displayMetrics(threadId).catch(() => new Map()) : Promise.resolve(new Map()),
    ]);
    return {...row,ready:false,writable:false,historyReady:true,historyUpdatedAt:row.updatedAt??0,
      turns:historyTurns.map(turn => { const usage = metricsMap.get(turn.id); return usage ? { ...turn, usage } : turn; }),questions:[],approvals:[],activeTurnId:''};
  }
  async openThread(id) {
    if (this.entries.has(id)) {
      if (this.historyReader && (!this.catalogAt || Date.now() - this.catalogAt > 15000)) {
        await this.catalog();
      }
      if (this.entries.has(id)) {
        const entry = this.entries.get(id);
        this.entries.delete(id);this.entries.set(id,entry);
        void this.hydrate(entry, this.generation, { forceHistory: true }); return;
      }
    }
    const row = (await this.catalog()).find(row => row.id === id);
    if (!row) {const error=Error('聊天已不存在于本机列表中');error.code='THREAD_NOT_FOUND';throw error;}
    if (this.entries.size >= 24) {
      const idle=[...this.entries.values()].find(entry=>!activeTurn(entry.store.state)&&!entry.loadingGeneration);
      if(!idle)throw Error('多个聊天正在加载，请稍后再切换');
      this.client?.unfollowThread?.(idle.id);this.entries.delete(idle.id);clearTimeout(idle.repairTimer);clearTimeout(idle.retryTimer);clearTimeout(idle.proxyTimeout);this.stopLiveSyncWaitTimer(idle);
    }
    const entry = { ...row, writable: this.allowSelectedChats, history: [], store: new ThreadState(), ready: false, consumed: new Set() };
    this.entries.set(id, entry);
    if (entry.writable) this.client?.enableThreadControl(id);
    this.emit('changed');
    void this.hydrate(entry, this.generation);
  }
  async hydrate(entry, generation, { forceHistory = false } = {}) {
    if (this.closed || entry.loadingGeneration === generation) return;
    clearTimeout(entry.retryTimer);
    entry.retryTimer = null;
    entry.loadingGeneration = generation;
    entry.repairPending = false;
    if (!entry.ready) {
      const wasSyncStatus = entry.liveSyncStatus;
      const stageChanged = this.setLiveSyncStage(entry, 'owner');
      entry.liveSyncStatus = 'connecting';
      if (wasSyncStatus !== entry.liveSyncStatus || stageChanged) this.emit('changed');
    }
    const persisted = async () => {
      if (!this.historyReader || (entry.historyReady && !forceHistory)) return;
      if (entry.persistedLoad && entry.persistedLoadGeneration === generation) return entry.persistedLoad;
      let persistedLoad;
      persistedLoad = (async () => {
        try {
          const history = await this.historyReader.turns(entry.id);
          if (generation !== this.generation) return;
          entry.history = history; entry.historyReady = true; this.emit('changed');
        } catch { entry.historyError = true; }
        finally {
          if (entry.persistedLoad === persistedLoad) {
            entry.persistedLoad = null;
            entry.persistedLoadGeneration = null;
          }
        }
      })();
      entry.persistedLoad = persistedLoad;
      entry.persistedLoadGeneration = generation;
      return persistedLoad;
    };
    const live = async () => {
      let stage = 'owner';
      const client = this.client;
      try {
        const owner = await client.discoverOwner(entry.id);
        if (this.closed || generation !== this.generation || this.client !== client || this.entries.get(entry.id) !== entry) return;
        entry.owner = owner;
        if(entry.resubscribe){client.unfollowThread?.(entry.id);entry.resubscribe=false;}
        stage = 'follow';
        if (!entry.ready && this.setLiveSyncStage(entry, stage)) {
          this.emit('changed');
        }
        await client.followThread(entry.id, owner, entry.pendingReplacement ?? entry.store.state);
        if (!this.isCurrentOwner(entry, client, generation, owner)) return;
        stage = 'snapshot';
        if (!entry.ready && this.setLiveSyncStage(entry, stage)) {
          this.emit('changed');
        }
        if ((entry.liveExtrasGeneration !== generation || forceHistory)
          && (!entry.liveExtrasLoad || entry.liveExtrasLoadGeneration !== generation)) {
          entry.liveExtrasGeneration = generation;
          entry.liveExtrasLoadGeneration = generation;
          const queueEpoch = entry.queueEpoch || 0;
          const settingsVersion = ++this.modelSettingsSequence;
          const extras = [
            client.loadHistory(entry.id, owner),
            client.readModelSettings ? client.readModelSettings(entry.id,owner) : Promise.resolve(undefined),
            entry.nativeQueue===undefined&&this.historyReader?.queuedMessages
              ? this.historyReader.queuedMessages(entry.id).then(queue=>({queue,queueEpoch}))
              : Promise.resolve(undefined),
          ];
          let extrasLoad;
          extrasLoad = Promise.allSettled(extras).then(([history,settings,queue]) => {
              if (!this.isCurrentOwner(entry, client, generation, owner)) return;
              if (history.status === 'fulfilled') entry.historyReady = true;
              if (settings.status === 'fulfilled' && settings.value !== undefined)
                this.rememberModelSettings(entry, settings.value, settingsVersion);
              if (queue.status === 'fulfilled' && queue.value && (entry.queueEpoch || 0) === queue.value.queueEpoch) entry.nativeQueue = queue.value.queue;
              this.emit('changed');
            }).finally(() => {
              if (entry.liveExtrasLoad === extrasLoad) {
                entry.liveExtrasLoad = null;
                entry.liveExtrasLoadGeneration = null;
              }
            });
          entry.liveExtrasLoad = extrasLoad;
        }
      } catch {
        if (!this.closed && generation === this.generation && this.client === client
          && this.entries.get(entry.id) === entry && client?.initialized && !entry.ready) {
          entry.liveSyncStatus = 'retrying';
          this.setLiveSyncStage(entry, stage);
          this.emit('changed');
        }
      }
    };
    void persisted();
    void this.refreshTurnMetrics(entry, { force: true });
    try { await live(); }
    finally {
      if(entry.loadingGeneration===generation)entry.loadingGeneration=null;
      if(entry.repairPending&&!this.closed&&generation===this.generation&&this.entries.get(entry.id)===entry){entry.repairTimer=setTimeout(()=>{entry.repairTimer=null;void this.hydrate(entry,generation);},250);entry.repairTimer.unref();}
      else if(!entry.ready&&!this.closed&&generation===this.generation&&this.entries.get(entry.id)===entry&&this.client?.initialized)this.scheduleHydrationRetry(entry,generation);
    }
  }
  scheduleHydrationRetry(entry,generation) {
    if (entry.retryTimer || entry.ready || this.closed || generation !== this.generation || !this.client?.initialized) return;
    const attempts = entry.liveSyncAttempts || 0;
    const delay = Math.min(8000, 500 * (2 ** Math.min(attempts, 4)));
    entry.liveSyncAttempts = attempts + 1;
    entry.liveSyncStatus = 'retrying';
    this.emit('changed');
    entry.retryTimer = setTimeout(() => {
      entry.retryTimer = null;
      if (!this.closed && generation === this.generation && this.entries.get(entry.id) === entry && !entry.ready) {
        void this.hydrate(entry, generation);
      }
    }, delay);
    entry.retryTimer.unref();
  }
  repairEntry(entry,generation){
    clearTimeout(entry.retryTimer);
    entry.retryTimer=null;
    entry.ready=false;entry.liveSyncStatus='connecting';this.setLiveSyncStage(entry,'snapshot');entry.resubscribe=true;entry.repairPending=true;this.emit('changed');
    if(entry.loadingGeneration!==generation)void this.hydrate(entry,generation);
  }
  scheduleReconnect() {
    if (this.closed || this.reconnectTimer) return;
    this.reconnectTimer = setTimeout(() => { this.reconnectTimer = null; void this.connect(); }, 3000);
    this.reconnectTimer.unref();
  }
  fileRoot(threadId) { return this.entries.get(threadId)?.store.state?.cwd || this.historyReader?.threadDirectories?.get(threadId); }
  historyFileScope(threadId) {
    const entry = this.entries.get(threadId);
    // An evicted or archived chat can reopen under the same ID.
    return entry && (entry.historyFileScope ??= Symbol());
  }
  hasThread(threadId) { return this.entries.has(threadId); }
  thread(threadId) {
    const entry = this.entries.get(threadId);
    return entry ? this.snapshotEntry(entry) : undefined;
  }
  setLiveSyncStage(entry, stage) {
    const changed = entry.liveSyncStage !== stage;
    entry.liveSyncStage = stage;
    if (stage === 'snapshot' && !entry.ready) this.startLiveSyncWait(entry);
    else this.stopLiveSyncWaitTimer(entry);
    return changed;
  }
  startLiveSyncWait(entry) {
    if (!Number.isFinite(entry.liveSyncWaitStartedAt)) entry.liveSyncWaitStartedAt = performance.now();
    if (entry.liveSyncWaitTimer || this.closed || entry.liveSyncStatus === 'disconnected') return;
    const now = performance.now();
    const elapsed = Math.max(0, now - entry.liveSyncWaitStartedAt);
    const deadline = entry.liveSyncWaitStartedAt + (Math.floor(elapsed / 5000) + 1) * 5000;
    const notify = () => {
      entry.liveSyncWaitTimer = null;
      if (this.closed || this.entries.get(entry.id) !== entry || entry.ready || entry.liveSyncStage !== 'snapshot' || entry.liveSyncStatus === 'disconnected') return;
      // A timer can wake just before the boundary. Retry that same deadline
      // instead of publishing the old value and scheduling the following bucket.
      const remaining = deadline - performance.now();
      if (remaining > 0) {
        entry.liveSyncWaitTimer = setTimeout(notify, Math.ceil(remaining)).unref();
        return;
      }
      this.startLiveSyncWait(entry);
      this.emit('changed');
    };
    entry.liveSyncWaitTimer = setTimeout(notify, Math.max(1, Math.ceil(deadline - now))).unref();
  }
  stopLiveSyncWaitTimer(entry) {
    clearTimeout(entry.liveSyncWaitTimer);
    entry.liveSyncWaitTimer = null;
  }
  clearLiveSyncWait(entry) {
    this.stopLiveSyncWaitTimer(entry);
    delete entry.liveSyncWaitStartedAt;
  }
  snapshotEntry(entry) {
    const state = entry.store.state;
    const writable = !!entry.writable && !state?.unconfirmedTail;
    const queueSupported = !!this.client?.refreshQueue || !!this.historyReader?.queuedMessages;
    const queueResumeSupported = typeof this.client?.resumeQueue === 'function' && this.client.queueResumeAvailable !== false;
    const historyEditSupported = this.client?.historyEditAvailable === true;
    const continueSupported = typeof this.client?.continueTurn === 'function';
    const tasksSupported = !!(this.client?.tasksAvailable && state);
    const name = entry.name || '桌面聊天';
    const liveSyncStatus = entry.liveSyncStatus || (entry.ready ? 'ready' : 'connecting');
    const requestStatus = entry.ready ? entry.requestStatus : undefined;
    const revision = entry.store.revision;
    const historyLength = entry.history ? entry.history.length : 0;
    const consumedEpoch = entry.consumedEpoch || 0;
    const liveSyncWaitMs = !entry.ready && entry.liveSyncStage === 'snapshot' && Number.isFinite(entry.liveSyncWaitStartedAt)
      ? Math.floor(Math.max(0, performance.now() - entry.liveSyncWaitStartedAt))
      : undefined;
    const liveSyncWaitBucket = liveSyncWaitMs === undefined ? -1 : Math.floor(liveSyncWaitMs / 5000);
    const cached = entry._snapshotCache;
    const last = cached?.value;
    if (cached
      && last.revision === revision
      && cached.state === state
      && cached.uploadRevision === uploadRevision
      && cached.history === entry.history
      && cached.historyLength === historyLength
      && last.ready === entry.ready
      && last.name === name
      && last.writable === writable
      && last.historyReady === !!entry.historyReady
      && cached.queueEpoch === (entry.queueEpoch || 0)
      && cached.nativeQueue === entry.nativeQueue
      && cached.modelSettings === entry.modelSettings
      && last.liveSyncStatus === liveSyncStatus
      && last.liveSyncStage === (entry.liveSyncStage || '')
      && last.liveSyncAttempts === (entry.liveSyncAttempts || 0)
      && cached.liveSyncWaitBucket === liveSyncWaitBucket
      && last.requestStatus === requestStatus
      && cached.consumedEpoch === consumedEpoch
      && cached.metricsEpoch === (entry.metricsEpoch || 0)
      && last.queueSupported === queueSupported
      && last.historyEditSupported === historyEditSupported
      && last.continueSupported === continueSupported
      && !!last.tasksSupported === tasksSupported
      && last.queueResumeSupported === queueResumeSupported) {
      return last;
    }
    const stateTurns = getTurns(state);
    const latestStateTurn = stateTurns.at(-1);
    const liveTurn = entry.ready && !state?.unconfirmedTail && latestStateTurn?.status === 'inProgress' ? latestStateTurn : null;
    if (!entry._turnSummaryCache || cached?.uploadRevision !== uploadRevision) entry._turnSummaryCache = new WeakMap();
    entry._mergedTurns ??= new WeakMap();
    const summary = summarizeThread(state, entry._turnSummaryCache, stateTurns);
    // After a replacement even matching IDs can refer to pre-edit bodies.
    const turns = new Map();
    if (!state?.historyReplaced && historyLength) {
      for (const turn of entry.history) turns.set(turn.id, turn);
    }
    const mayIncludeHistoryOnly = turns.size > 0 && !state?.canonicalWindow;
    // A complete owner window can shrink after a desktop edit. Keep cached
    // bodies for matching IDs only, even if a slow history read finishes later.
    if (turns.size && state?.canonicalWindow) {
      const liveIds = new Set(summary.turns.map(turn => turn.id));
      for (const id of turns.keys()) if (!liveIds.has(id)) turns.delete(id);
    }
    for (const turn of summary.turns) {
      const cachedTurn = turns.get(turn.id);
      const previous = cachedTurn?.startedAtMs && turn.startedAtMs && !turn.startEstimated &&
        !cachedTurn.startEstimated && turn.startedAtMs !== cachedTurn.startedAtMs ? undefined : cachedTurn;
      const usage = entry.turnMetrics?.get(turn.id) || previous?.usage;
      // Replacing a Map value preserves its old insertion position. Reinsert
      // live turns in canonical order so late history hydration cannot leave
      // an ancient turn at the tail and trim a recent one from the window.
      turns.delete(turn.id);
      // Preserve frozen turn identity so the per-device delta digest remains reusable.
      const prior = entry._mergedTurns.get(turn);
      if (prior && prior.history === previous && prior.usage === usage) {
        turns.set(turn.id, prior.value);
        continue;
      }
      // A pending body may have just failed the owner's local-history checks.
      const sameFailure = !turn.replyPending && turn.status === 'failed' && previous?.status === 'failed'
        && (turn.failureReason === previous.failureReason || turn.failureReason === 'failed');
      const merged = Object.freeze({
        ...turn,
        failureDetail: turn.failureDetail || (sameFailure ? previous.failureDetail : '') || '',
        input: turn.input || previous?.input,
        agentMessages: turn.agentMessages?.length ? turn.agentMessages : previous?.agentMessages || [],
        timeline: turn.timeline?.length ? turn.timeline : previous?.timeline || [],
        toolResults: turn.toolResults?.length ? turn.toolResults : previous?.toolResults || [],
        ...(usage ? { usage } : {}),
      });
      entry._mergedTurns.set(turn, { history: previous, usage, value: merged });
      turns.set(turn.id, merged);
    }
    // Live turns already carry usage and are frozen. Only a partial window
    // can retain rows that came solely from history.
    let recentTurns = [...turns.values()];
    if (recentTurns.length > 50) recentTurns = recentTurns.slice(-50);
    if (mayIncludeHistoryOnly) {
      for (let i = 0; i < recentTurns.length; i++) {
        const turn = recentTurns[i];
        const usage = entry.turnMetrics?.get(turn.id);
        if (Object.isFrozen(turn) && (!usage || usage === turn.usage)) continue;
        recentTurns[i] = Object.freeze(usage ? { ...turn, usage } : { ...turn });
      }
    }
    const value = {
      id: entry.id,
      name,
      ready: entry.ready,
      accessMode: state?.latestThreadSettings?.sandboxPolicy?.type??state?.accessMode,
      queueSupported,
      historyEditSupported,
      ...(tasksSupported ? {tasksSupported,tasks:projectTasks(state, entry._reports ??= new WeakMap()).tasks} : {}),
      queueResumeSupported,
      continueSupported,
      ownerPending: !!(state?.ownerPending || state?.unconfirmedTail),
      ...(state?.editEpoch ? {historyRevision:state.editEpoch} : {}),
      ownerWorking: entry.ready && summary.runtimeStatus === 'active' && !latestStateTurn?.ownerEnded,
      queuedMessages: (entry.nativeQueue || []).slice(0, 100).map(message => {
        // The phone also uses this value for editing and restoring a queued draft.
        const text = String(message.prompt || message.context?.prompt || '');
        return { id: message.id, text, files: messageFiles(text), status: message.submission?.status || 'queued' };
      }),
      model: state?.latestThreadSettings?.model || state?.latestModel || entry.modelSettings?.model || '',
      reasoningEffort: state?.latestReasoningEffort || state?.latestThreadSettings?.reasoningEffort || state?.latestThreadSettings?.effort || entry.modelSettings?.reasoningEffort || '',
      requestStatus,
      serviceTier: state?.latestThreadSettings?.serviceTier ?? 'default',
      activity: entry.ready ? summary.activity : undefined,
      writable,
      historyReady: !!entry.historyReady,
      liveSyncStatus,
      liveSyncStage: entry.liveSyncStage || '',
      liveSyncAttempts: entry.liveSyncAttempts || 0,
      ...(liveSyncWaitMs !== undefined ? { liveSyncWaitMs } : {}),
      // Only the live owner can identify the current turn; cached history may
      // still contain an inProgress status captured before a disconnection.
      // Use an empty string on the wire: Android JSONObject.optString coerces
      // JSON null into the nonempty string "null" (unlike JSON-java on the JVM).
      activeTurnId: liveTurn?.turnId ?? '',
      revision,
      runtimeStatus: summary.runtimeStatus || 'unavailable',
      turns: recentTurns,
      questions: entry.ready ? pendingQuestions(state).map(q => ({ ...q, submitting: entry.consumed.has(JSON.stringify(['question', q.turnId, q.id])) })) : [],
      approvals: (() => {
        if (!liveTurn) return [];
        const requests = state?.requests;
        if (!requests?.length) return [];
        const lastTurnId = latestStateTurn?.turnId;
        let itemsById = null;
        return requests.flatMap(request => {
          const type = String(request.type || request.method || '');
          const kind = /command/i.test(type) ? 'command' : /file/i.test(type) ? 'file' : null;
          if (!kind) return [];
          const id = request.id ?? request.requestId;
          const params = request.params || {};
          if (params.turnId && params.turnId !== liveTurn.turnId) return [];
          if (params.itemId && !(liveTurn.items || []).some(item => item.id === params.itemId)) return [];
          let item;
          if (params.itemId !== undefined) {
            if (!itemsById) {
              itemsById = new Map();
              for (const turn of stateTurns) {
                for (const entryItem of turn.items || []) itemsById.set(entryItem.id, entryItem);
              }
            }
            item = itemsById.get(params.itemId);
          }
          return [{
            id,
            kind,
            turnId: lastTurnId,
            decisions: (params.availableDecisions || ['accept', 'cancel']).filter(value => ['accept', 'decline', 'cancel'].includes(value)),
            command: params.command ?? item?.command ?? null,
            cwd: params.cwd ?? null,
            reason: params.reason ?? null,
            changes: kind === 'file' ? (item?.changes || []) : [],
            submitting: entry.consumed.has(JSON.stringify([lastTurnId, id])),
          }];
        });
      })(),
    };
    entry._snapshotCache = {
      state,
      uploadRevision,
      history: entry.history,
      historyLength,
      queueEpoch: entry.queueEpoch || 0,
      nativeQueue: entry.nativeQueue,
      modelSettings: entry.modelSettings,
      liveSyncWaitBucket,
      consumedEpoch,
      metricsEpoch: entry.metricsEpoch || 0,
      value,
    };
    return value;
  }
  snapshot() {
    return [...this.entries.values()].map(entry => this.snapshotEntry(entry));
  }
  async reloadDesktop(){
    if(!this.client?.reloadDesktop)throw Error('请升级电脑插件与 Codex++ 兼容桥');
    await this.client.reloadDesktop();
    if(!this.closed)void this.connect();
    return {reloaded:true};
  }
  async command(threadId, command, {serialized = false, authorized = () => true} = {}) {
    if(!serialized&&['queue','queue-remove','queue-resume','queue-send-now','queue-edit','plan-apply'].includes(command.op)){
      const entry=this.entries.get(threadId);if(!entry)throw Error('聊天尚未就绪，请等待重新连接');
      const operation=(entry.queueOperation||Promise.resolve()).catch(()=>{}).then(()=>this.command(threadId,command,{serialized:true,authorized}));entry.queueOperation=operation;
      try{return await operation;}finally{if(entry.queueOperation===operation)delete entry.queueOperation;}
    }
    const entry = this.entries.get(threadId);
    if (!entry || !entry.ready || entry.store.state?.unconfirmedTail || !this.client.initialized) throw new Error('聊天尚未就绪，请等待重新连接');
    if (!entry.writable) throw new Error('此聊天仅允许读取，请在电脑授权后操作');
    const state = entry.store.state;
    const active = activeTurn(state);
    if(command.op==='access'){
      if(!this.client.updateAccess)throw Error('请更新电脑端插件');
      if(active)throw Error('请等待当前任务完成再更改权限');
      const previous=state.latestThreadSettings?.sandboxPolicy?.type??state.accessMode;
      if(!previous||previous!==command.previousMode)throw Error('电脑权限已变化，请重新选择');
      await this.client.updateAccess(threadId,command.accessMode);
      return {accepted:true};
    }
    if(['goal-set','goal-clear','fork','compact','agent-records','plan-apply'].includes(command.op)||command.mode){
      if(!this.client.tasksAvailable)throw Error('请升级电脑端插件和实时兼容桥');
      const {tasks,agents}=projectTasks(state);
      if(command.op==='agent-records'){
        const agent=agents.get(command.agentId);
        if(!agent)throw Error('子代理不属于当前聊天');
        const history=await this.historyReader?.rawTurns(agent.id,20).catch(()=>[]);
        const records=(history||[]).reverse().flatMap(turn=>turnTimeline(turn.items||[]))
          .map(item=>({type:item.type,text:String(item.text||item.title||item.command||item.summary||'').slice(0,3000)}))
          .filter(row=>row.text).slice(-80);
        return {records,calls:agent.records};
      }
      if(command.op.startsWith('goal-')){
        if(!tasks.goalReady)throw Error('目标尚未同步，请稍后重试');
        if(command.version!==tasks.goalVersion)throw Error('电脑目标已变化，请重新打开');
        await this.client.readGoal(threadId,command);
        return {accepted:true};
      }
      if(command.op==='plan-apply'){
        if(tasks.plan.version!==command.version||tasks.plan.streaming)throw Error('计划有更新，请核对后再提交');
        if((active?.turnId||'')!==command.turnId)throw Error('任务状态已变化，请重新确认');
        const key=JSON.stringify([tasks.plan.version,active?.turnId||'']);
        if(entry.appliedPlan===key)throw Error('这份计划已提交，请等待电脑更新');
        if(!active&&tasks.plan.body&&!tasks.plan.awaitingApproval)throw Error('计划已过期，请核对最新会话');
        const native=!active&&command.confirmOriginal===true;
        if(native&&!tasks.plan.awaitingApproval)throw Error('没有待确认的计划');
        const text=native?'Please implement the plan.':command.editedPlan===true&&!active
          ?`PLEASE IMPLEMENT THIS PLAN:\n${command.text.trim()}`:command.text.trim();
        if(active)await this.client.steerTurn(threadId,text,{ownerId:entry.owner});
        else await this.client.startTurn(threadId,text,{mode:'default',expectedPlanTurn:tasks.plan.turnId});
        entry.appliedPlan=key;
        return {accepted:true,steered:!!active};
      }
      if(command.op==='compact'){
        if(active||state.threadRuntimeStatus?.type==='active')throw Error('电脑正在处理任务，完成后再压缩');
        await this.client.compact(threadId);
        return {accepted:true};
      }
      if(command.op==='fork'){
        if(!this.allowSelectedChats)throw Error('请先允许手机新建会话');
        if(this.entries.size>=24&&!Array.from(this.entries.values()).some(row=>!activeTurn(row.store.state)&&!row.loadingGeneration))throw Error('当前跟随的聊天过多，请稍后重试');
        const fork=await this.client.fork(threadId);
        const name=fork.name||`${entry.name||'聊天'} · 分支`;
        const row={id:fork.id,name,groupId:entry.groupId,groupName:entry.groupName,groupOrder:entry.groupOrder,updatedAt:Date.now()/1000};
        if(!this.catalogRows.some(r=>r.id===row.id))this.catalogRows.push(row);
        this.catalogAt=Date.now();
        await this.openThread(row.id).catch(()=>{});
        const created=this.entries.get(row.id);
        if(created)Object.assign(created,{createdAt:Date.now(),seenInCatalog:false});
        this.emit('changed',true);
        return {accepted:true,id:row.id,name};
      }
    }
    if (command.op === 'history-edit') {
      if (!this.client.historyEditAvailable) throw Error('电脑端需要更新手机实时聊天兼容桥');
      if (active || state?.threadRuntimeStatus?.type === 'active') throw Error('模型正在工作，请等待本轮完成');
      const turns = getTurns(state);
      const turn = turns.find(row => row.turnId === command.turnId);
      const target = turn?.items?.find(item => item.type === 'userMessage' && item.id === command.messageId);
      if (command.confirmReplace !== true || !target || !turnTimeline([target])[0]?.editable || turns.at(-1)?.turnId !== command.latestTurnId) {
        throw Error('历史消息已变化，请重新选择要编辑的消息');
      }
      await this.client.editHistory(threadId, command);
      return { accepted:true };
    } else if (command.op === 'model') {
      const client=this.client, owner=entry.owner, generation=this.generation;
      const models=await this.availableModels(true);
      const model=models.find(row=>row.model===command.model);
      if(!model || !model.efforts.includes(command.effort))throw Error('模型或思考强度不在电脑可用列表中，请刷新后选择');
      if(command.serviceTier!==undefined && command.serviceTier!=='default' && !(model.serviceTiers||[]).some(tier=>tier.id===command.serviceTier&&tier.id==='priority'))throw Error('此模型未提供所选速度');
      const current=()=>this.isCurrentOwner(entry, client, generation, owner) && client.initialized &&
        entry.ready && entry.writable && !entry.store.state?.unconfirmedTail;
      if(!authorized())throw Object.assign(Error('设备授权已撤销'),{status:401});
      if(!current())throw Error('聊天或授权已变化，请刷新后选择');
      const unconfirmed=()=>Object.assign(Error('模型设置回执尚未确认，请刷新后核对'),{reason:'OUTCOME_UNCONFIRMED'});
      let result;
      try {
        result=await client.updateModelSettings(threadId,command.model,command.effort,{ownerId:owner,serviceTier:command.serviceTier});
      } catch(error) {
        if(error.reason!=='OUTCOME_UNCONFIRMED' && (error.reason || error.stage==='bridge-http' || error.status===403))throw error;
        throw unconfirmed();
      }
      if(!current() || !result?.applied)throw unconfirmed();
      // The modern adapter already verified a fresh observation. IPC still needs an owner read.
      const settings=result.verifiedSettings ?? await client.readModelSettings(threadId,owner).catch(()=>null);
      if(!current() || settings?.model!==command.model || settings?.reasoningEffort!==command.effort)throw unconfirmed();
      if(command.serviceTier!==undefined){
        for(let i=0;i<20&&(entry.store.state?.latestThreadSettings?.serviceTier??'default')!==command.serviceTier;i++)await new Promise(resolve=>setTimeout(resolve,50));
        if(!current() || (entry.store.state?.latestThreadSettings?.serviceTier??'default')!==command.serviceTier)throw unconfirmed();
      }
      this.rememberModelSettings(entry, settings);
      this.emit('changed');
    } else if(command.op==='queue'){
      if(!this.client.refreshQueue&&!this.historyReader?.queuedMessages)throw Error('桌面排队状态暂不可读，请更新电脑插件');
      const epoch=entry.queueEpoch||0,stored=this.client.refreshQueue?await this.client.refreshQueue(threadId):await this.historyReader.queuedMessages(threadId);if((entry.queueEpoch||0)===epoch)entry.nativeQueue=stored;
      if((entry.nativeQueue||[]).length>=100)throw Error('此会话已有 100 条排队消息');
      const id=randomUUID(),message={id,prompt:attachmentText(command.text,command.attachments),attachments:command.attachments||[],createdAt:Date.now(),cwd:state.cwd,submissionIntent:'queue',
        context:{prompt:command.text,addedFiles:[],fileAttachments:[],imageAttachments:[],commentAttachments:[],ideContext:null,messageThreadId:randomUUID()},
        submission:{hostId:'local',status:'queued',queueModeOverride:'queue'}};
      const outcome=await this.client.setQueuedFollowUps(threadId,[...(entry.nativeQueue||[]),message],{ownerId:entry.owner});
      this.emit('changed');
      return {accepted:true,queued:true,messageId:id,...(outcome?.queueRefreshPending?{queueRefreshPending:true}:{})};
    } else if(command.op==='continue'){
      const last=getTurns(state).at(-1);
      if(active || entry.requestStatus || state.threadRuntimeStatus?.type==='active' || entry.nativeQueue?.length ||
          !last || last.turnId!==command.turnId || !['interrupted','cancelled','failed'].includes(last.status))
        throw Error('任务已变化，请刷新后重试');
      if(!this.client.continueTurn)throw Error('请更新电脑插件');
      if(entry.continuing===last.turnId)throw Error('已提交继续请求，请等待电脑确认');
      entry.continuing=last.turnId;
      try { await this.client.continueTurn(threadId,last.turnId); }
      catch(error){ if(entry.continuing===last.turnId)delete entry.continuing; throw error; }
    } else if(command.op==='queue-resume'){
      if(active||entry.requestStatus||state.threadRuntimeStatus?.type==='active')throw Error('当前任务仍在执行，请等待停止完成');
      if(typeof this.client.resumeQueue!=='function')throw Error('请更新电脑实时聊天兼容桥以继续队列');
      if(!(entry.nativeQueue||[]).length||entry.nativeQueue[0].id!==command.messageId)throw Error('队列首条已变化，请刷新');
      await this.client.resumeQueue(threadId,command.messageId);this.emit('changed');
    } else if(command.op==='queue-remove'){
      if(!(entry.nativeQueue||[]).some(row=>row.id===command.messageId))throw Error('排队消息已变化，请刷新');
      await this.client.removeQueuedMessage(threadId,command.messageId,entry.owner);this.emit('changed');
    } else if(command.op==='queue-send-now'){
      if(!this.client.refreshQueue&&!this.historyReader?.queuedMessages)throw Error('桌面排队状态暂不可读，请更新电脑插件');
      if(this.client.refreshQueue){
        const epoch=entry.queueEpoch||0,stored=await this.client.refreshQueue(threadId);
        if((entry.queueEpoch||0)===epoch)entry.nativeQueue=stored;
      }
      const queued=(entry.nativeQueue||[]).find(row=>row.id===command.messageId);
      if(!queued)throw Error('排队消息已变化，请刷新');
      const text=queued.context?.prompt??queued.prompt??'';
      if(active){
        await this.client.steerTurn(threadId,text,{ownerId:entry.owner,cwd:state.cwd,attachments:queued.attachments||[],input:queued.input});
        await this.client.removeQueuedMessage(threadId,command.messageId,entry.owner);
      } else if(entry.nativeQueue?.[0]?.id===command.messageId&&typeof this.client.resumeQueue==='function'&&this.client.queueResumeAvailable!==false){
        await this.client.resumeQueue(threadId,command.messageId);
      } else {
        await this.client.startTurn(threadId,text,{ownerId:entry.owner,attachments:queued.attachments||[],input:queued.input});
        await this.client.removeQueuedMessage(threadId,command.messageId,entry.owner);
      }
      this.emit('changed');
    } else if(command.op==='queue-edit'){
      if(!this.client.refreshQueue&&!this.historyReader?.queuedMessages)throw Error('桌面排队状态暂不可读，请更新电脑插件');
      if(this.client.refreshQueue){
        const epoch=entry.queueEpoch||0,stored=await this.client.refreshQueue(threadId);
        if((entry.queueEpoch||0)===epoch)entry.nativeQueue=stored;
      }
      const queue=entry.nativeQueue||[];
      const index=queue.findIndex(row=>row.id===command.messageId);
      if(index<0)throw Error('排队消息已变化，请刷新');
      const nextText=command.text;
      if(typeof this.client.editQueuedMessage==='function'){
        const outcome=await this.client.editQueuedMessage(threadId,command.messageId,nextText,entry.owner);
        if(outcome?.queueRefreshPending){
          this.emit('changed');
          return {accepted:true,queueRefreshPending:true};
        }
      } else {
        const updated=queue.map((row,i)=>i===index?{...row,prompt:nextText,context:{...(row.context||{}),prompt:nextText}}:row);
        await this.client.setQueuedFollowUps(threadId,updated,{ownerId:entry.owner});
      }
      this.emit('changed');
    } else if (command.op === 'start') {
      if (active) throw new Error('聊天正在执行，请等待完成或使用追加指令');
      await this.client.startTurn(threadId, command.text, { ownerId: entry.owner, attachments:command.attachments||[],...(command.mode?{mode:command.mode}:{}) });
    } else if (command.op === 'steer') {
      if (!active) throw new Error('没有正在执行的任务');
      await this.client.steerTurn(threadId, command.text, { ownerId: entry.owner, cwd: state.cwd, attachments:command.attachments||[] });
    } else if (command.op === 'interrupt') {
      if (!active || command.turnId !== active.turnId) throw new Error('任务已变化，请刷新后重试');
      await this.client.interruptTurn(threadId, active.turnId, entry.owner);
    } else if (command.op === 'answer') {
      const request = pendingQuestions(state).find(q => q.id === command.requestId && q.turnId === command.turnId);
      if (!request) throw Error('问题已处理或任务已变化，请刷新');
      const answers = validateAnswers(request, command.answers);
      const key = JSON.stringify(['question', request.turnId, request.id]);
      if (entry.consumed.has(key)) throw Error('回答已提交，请等待电脑确认');
      entry.consumed.add(key);
      if (entry.consumed.size > 1000) entry.consumed.delete(entry.consumed.values().next().value);
      entry.consumedEpoch = (entry.consumedEpoch || 0) + 1;
      if (request.kind === 'native') {
        try { await this.client.replyUserInput(threadId, request.id, answers, entry.owner); }
        catch(error){entry.consumed.delete(key);entry.consumedEpoch++;this.emit('changed');throw error;}
      }
      else {
        const replies = request.questions.map(q => ({ questionItemId: q.id, question: q.title, answer: answers[q.id].answers[0] }));
        await this.client.steerTurn(threadId, '<send_user_message_question_reply>\n' + JSON.stringify(replies) + '\n</send_user_message_question_reply>', { ownerId: entry.owner, cwd: state.cwd });
      }
      this.emit('changed');
    } else if (command.op === 'approve') {
      if (command.turnId && command.turnId !== active?.turnId) throw new Error('审批轮次已变化，请刷新后操作');
      const request = state.requests?.find(value => (value.id ?? value.requestId) === command.requestId);
      if (!request) throw new Error('审批已失效');
      const key = JSON.stringify([getTurns(state).at(-1)?.turnId, command.requestId]);
      if (entry.consumed.has(key)) throw new Error('审批已提交，请等待桌面确认');
      const available = request.params?.availableDecisions || ['accept', 'cancel'];
      if (!['accept', 'decline', 'cancel'].includes(command.decision) || !available.includes(command.decision)) throw new Error('不支持该审批选项');
      const type = String(request.type || request.method || '');
      const method = /command/i.test(type) ? 'replyCommandApproval' : /file/i.test(type) ? 'replyFileApproval' : null;
      if (!method) throw new Error('此请求需在桌面处理');
      // A timeout is uncertain: never automatically replay an approval with a new ID.
      entry.consumed.add(key);
      if (entry.consumed.size > 1000) entry.consumed.delete(entry.consumed.values().next().value);
      await this.client[method](threadId, command.requestId, command.decision, entry.owner);
    } else throw new Error('不支持的操作');
    return { accepted: true };
  }
  async modelOptions(threadId) {
    const entry = this.entries.get(threadId);
    if (!entry?.ready || !this.client?.initialized) throw Error('桌面聊天尚未就绪');
    const client = this.client, generation = this.generation, owner = entry.owner;
    const checkOwner = () => {
      if (!this.isCurrentOwner(entry, client, generation, owner) || !client.initialized || !entry.ready)
        throw Error('聊天或连接已变化，请刷新后选择');
    };
    const models = await this.availableModels(true);
    checkOwner();
    const version = ++this.modelSettingsSequence;
    const settings = await client.readModelSettings(threadId, owner);
    checkOwner();
    this.rememberModelSettings(entry, settings, version);
    return {models, current: {
      model: entry.modelSettings?.model || '',
      effort: entry.modelSettings?.reasoningEffort || '',
      serviceTier: entry.store.state?.latestThreadSettings?.serviceTier ?? 'default',
    }};
  }
  async listPrompts() {
    if (!this.promptStore) throw Error('当前版本不支持提示词管理');
    return this.promptStore.list();
  }
  async activatePrompt(input) {
    if (!this.promptStore) throw Error('当前版本不支持提示词管理');
    return this.promptStore.activate(input);
  }
  async disablePrompt() {
    if (!this.promptStore) throw Error('当前版本不支持提示词管理');
    return this.promptStore.disable();
  }
  async savePrompt(input) {
    if (!this.promptStore) throw Error('当前版本不支持提示词管理');
    return this.promptStore.save(input);
  }
  async deletePrompt(input) {
    if (!this.promptStore) throw Error('当前版本不支持提示词管理');
    return this.promptStore.remove(input);
  }
  async saveBuiltinPromptOverride(input) {
    if (!this.promptStore) throw Error('当前版本不支持提示词管理');
    return this.promptStore.saveBuiltinOverride(input);
  }
  async resetBuiltinPromptOverride(input) {
    if (!this.promptStore) throw Error('当前版本不支持提示词管理');
    return this.promptStore.resetBuiltinOverride(input);
  }
  close() {
    this.closed = true;
    ++this.generation;
    clearTimeout(this.reconnectTimer);
    clearInterval(this.refreshTimer);
    for(const entry of this.entries.values()) {
      clearTimeout(entry.repairTimer);
      clearTimeout(entry.retryTimer);
      clearTimeout(entry.proxyTimeout);
      this.stopLiveSyncWaitTimer(entry);
    }
    this.client?.close();
    this.historyReader?.close();
    if(this.backgroundHistoryReader!==this.historyReader)this.backgroundHistoryReader?.close();
  }
}
