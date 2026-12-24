import { mkdir, open, readFile, readdir, rename, stat, writeFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import path from 'node:path';

const MAX_CACHE_FILES = 128;
const MAX_PROVIDER_CACHE = 20000;
const MAX_READ_BYTES = 8 * 1024 * 1024;
const MAX_PLAUSIBLE_TPS = 5000;
const MIN_DECODE_WINDOW_MS = 50;

export function resolveCodexHome(override) {
  return override || process.env.CODEX_HOME || path.join(homedir(), '.codex');
}

export function resolveCodexPlusRequestLogPath(override) {
  if (override === null || override === '') return '';
  if (override) return override;
  const stateDir = process.env.CODEX_PLUS_STATE_DIR || path.join(homedir(), '.codex-session-delete');
  return path.join(stateDir, 'request-log.jsonl');
}

function extractEntryProvider(entry) {
  if (entry?.success === false || Number(entry?.statusCode) >= 400) return '';
  const steps = Array.isArray(entry?.route?.steps) ? entry.route.steps : [];
  for (let i = steps.length - 1; i >= 0; i--) {
    const step = steps[i];
    if (step?.outcome === 'answered') {
      const candidate = String(step?.relayName || step?.relayId || '').trim();
      if (candidate) return candidate;
    }
  }
  if (steps.length && entry?.success !== true) return '';
  return String(entry?.relayName || entry?.relayId || '').trim();
}

export function localDateKey(ms = Date.now()) {
  const d = new Date(ms);
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return `${y}-${m}-${day}`;
}

export function isRouteId(provider) {
  return /^cpx-route-[a-z0-9-]+$/i.test(provider);
}

export function parseModelSetting(raw) {
  const value = String(raw || '').trim();
  if (!value) return { provider: '', model: '' };
  const slash = value.indexOf('/');
  if (slash > 0 && slash < value.length - 1) {
    if (/^(?:group|auto|自动)\//i.test(value)) return { provider: '', model: value.split('/').at(-1).trim() };
    const provider = value.slice(0, slash).trim();
    return { provider: isRouteId(provider) ? '' : provider, model: value.slice(slash + 1).trim() };
  }
  return { provider: '', model: value };
}

function normalizeUsageNumbers(raw = {}) {
  const num = value => {
    const n = Number(value);
    return Number.isFinite(n) && n >= 0 ? Math.round(n) : 0;
  };
  const input = num(raw.input_tokens ?? raw.inputTokens);
  const cached = num(raw.cached_input_tokens ?? raw.cachedInputTokens ?? raw.cached_tokens);
  const cacheWrite = num(raw.cache_write_input_tokens ?? raw.cacheWriteInputTokens);
  const output = num(raw.output_tokens ?? raw.outputTokens);
  const reasoning = num(raw.reasoning_output_tokens ?? raw.reasoningOutputTokens);
  const total = num(raw.total_tokens ?? raw.totalTokens) || (input + output);
  return { input, cached, cacheWrite, output, reasoning, total };
}

function addBucket(target, delta) {
  target.inputTokens += delta.input;
  target.cachedInputTokens += Math.min(delta.cached, delta.input);
  target.cacheWriteInputTokens += delta.cacheWrite;
  target.outputTokens += delta.output;
  target.reasoningOutputTokens += delta.reasoning;
  target.totalTokens += delta.total;
  target.calls += 1;
}

function finalizeBucket(bucket) {
  const cacheHitPercent = bucket.inputTokens > 0
    ? Math.round(Math.min(100, (bucket.cachedInputTokens / bucket.inputTokens) * 100) * 10) / 10
    : 0;
  return { ...bucket, cacheHitPercent };
}

function createEmptyFileState() {
  return {
    offset: 0,
    remainder: '',
    threadId: '',
    sessionProvider: '',
    activeProviderPrefix: '',
    activeBaseModel: '',
    seenResponses: new Set(),
    records: [],
    turns: new Map(),
    contextLimit: 0,
  };
}

function getOrCreateTurn(state, turnId) {
  let turn = state.turns.get(turnId);
  if (!turn) {
    turn = {
      turnId,
      calls: 0,
      seenResponses: new Set(),
      input: 0,
      cached: 0,
      cacheWrite: 0,
      output: 0,
      reasoning: 0,
      total: 0,
      turnTotals: null,
      lastCallTotal: 0,
      contextLimit: state.contextLimit || 0,
      model: '',
      provider: '',
      durationMs: null,
      ttftMs: null,
      completed: false,
      startedAtMs: null,
      completedAtMs: null,
    };
    state.turns.set(turnId, turn);
  }
  return turn;
}

function resolveProviderAndModel(state, rawModel, explicitProvider) {
  const parsed = parseModelSetting(rawModel);
  const model = parsed.model || String(rawModel || '').trim() || state.activeBaseModel || 'unknown';
  if (explicitProvider && explicitProvider !== 'custom') {
    return { provider: explicitProvider, model, autoRouted: false };
  }
  if (parsed.provider) {
    return { provider: parsed.provider, model, autoRouted: false };
  }
  if (state.activeProviderPrefix && (!state.activeBaseModel || state.activeBaseModel === model)) {
    return { provider: state.activeProviderPrefix, model, autoRouted: false };
  }
  if (state.sessionProvider && state.sessionProvider !== 'custom') {
    return { provider: state.sessionProvider, model, autoRouted: false };
  }
  // Auto-routed custom relay calls without a prefix fall back to model name grouping.
  return { provider: model, model, autoRouted: true };
}

// Keep selection changes distinct from the upstream that answered an auto-routed call.
function selectModel(state, model, anchor) {
  if (state.selection && model !== state.selection && anchor) {
    (anchor.modelChanges ??= []).push({from:state.selection, to:model});
  }
  state.selection = model;
}

function processRolloutLine(state, line) {
  let row;
  try { row = JSON.parse(line); } catch { return; }
  if (!row || typeof row !== 'object') return;
  const tsMs = Date.parse(row.timestamp) || Date.now();
  const payload = row.payload || {};

  if (row.type === 'session_meta') {
    if (payload.id || payload.session_id) state.threadId = String(payload.id || payload.session_id);
    if (typeof payload.model_provider === 'string') state.sessionProvider = payload.model_provider;
    return;
  }

  if (row.type === 'turn_context') {
    if (typeof payload.model === 'string' && payload.model) {
      if (!state.currentTurn || state.currentTurn.turnId === payload.turn_id) {
        selectModel(state, payload.model, state.previousTurn);
      }
      const parsed = parseModelSetting(payload.model);
      state.activeProviderPrefix = parsed.provider;
      state.activeBaseModel = parsed.model;
    }
    return;
  }

  if (row.type === 'event_msg') {
    const kind = payload.type;
    if (kind === 'thread_settings_applied') {
      const settings = payload.thread_settings || {};
      if (typeof settings.model === 'string' && settings.model) {
        selectModel(state, settings.model, state.currentTurn);
        const parsed = parseModelSetting(settings.model);
        state.activeProviderPrefix = parsed.provider;
        state.activeBaseModel = parsed.model;
      }
      if (typeof settings.model_provider_id === 'string' && settings.model_provider_id) {
        state.sessionProvider = settings.model_provider_id;
      }
      return;
    }
    if (kind === 'task_started') {
      const turnId = String(payload.turn_id || '');
      if (Number.isFinite(payload.model_context_window) && payload.model_context_window > 0) {
        state.contextLimit = payload.model_context_window;
      }
      if (turnId) {
        const turn = getOrCreateTurn(state, turnId);
        if (state.currentTurn !== turn) {
          state.previousTurn = state.currentTurn;
          state.currentTurn = turn;
        }
        if (state.contextLimit > 0) turn.contextLimit = state.contextLimit;
        turn.startedAtMs = Number.isFinite(payload.started_at) ? payload.started_at * 1000 : tsMs;
      }
      return;
    }
    if (kind === 'token_count') {
      const info = payload.info || {};
      const limit = Number(info.model_context_window);
      if (Number.isFinite(limit) && limit > 0) state.contextLimit = limit;
      const lastTurn = [...state.turns.values()].at(-1);
      if (lastTurn) {
        if (Number.isFinite(limit) && limit > 0) lastTurn.contextLimit = limit;
        const lastUsage = info.last_token_usage;
        if (lastUsage && typeof lastUsage === 'object') {
          const lastNumbers = normalizeUsageNumbers(lastUsage);
          if (lastNumbers.total > 0) lastTurn.lastCallTotal = lastNumbers.total;
        }
      }
      return;
    }
    if (kind === 'task_complete') {
      const turnId = String(payload.turn_id || '');
      if (!turnId) return;
      const turn = getOrCreateTurn(state, turnId);
      turn.completed = true;
      turn.completedAtMs = Number.isFinite(payload.completed_at) ? payload.completed_at * 1000 : tsMs;
      if (Number.isFinite(payload.duration_ms) && payload.duration_ms >= 0) turn.durationMs = payload.duration_ms;
      if (Number.isFinite(payload.time_to_first_token_ms) && payload.time_to_first_token_ms >= 0) {
        turn.ttftMs = payload.time_to_first_token_ms;
      }
      return;
    }
    return;
  }

  if (row.type === 'token_usage_record') {
    if (payload.thread_id && !state.threadId) state.threadId = String(payload.thread_id);
    const responseId = String(payload.response_id || '');
    const turnId = String(payload.turn_id || '');
    const callUsage = normalizeUsageNumbers(payload.usage);
    const { provider, model, autoRouted } = resolveProviderAndModel(state, payload.model, payload.model_provider);
    const dedupKey = responseId || `${turnId}:${tsMs}:${callUsage.total}:${callUsage.input}:${callUsage.output}`;
    if (!state.seenResponses.has(dedupKey)) {
      state.seenResponses.add(dedupKey);
      state.records.push({
        responseId,
        tsMs,
        dateKey: localDateKey(tsMs),
        turnId,
        provider,
        model,
        autoRouted,
        ...callUsage,
      });
    }
    if (turnId) {
      const turn = getOrCreateTurn(state, turnId);
      turn.model = model;
      turn.provider = provider;
      turn.autoRouted = autoRouted;
      if (responseId) turn.lastResponseId = responseId;
      if (!turn.seenResponses.has(dedupKey)) {
        turn.seenResponses.add(dedupKey);
        turn.calls += 1;
        turn.input += callUsage.input;
        turn.cached += callUsage.cached;
        turn.cacheWrite += callUsage.cacheWrite;
        turn.output += callUsage.output;
        turn.reasoning += callUsage.reasoning;
        turn.total += callUsage.total;
      }
      if (payload.turn_token_usage && typeof payload.turn_token_usage === 'object') {
        turn.turnTotals = normalizeUsageNumbers(payload.turn_token_usage);
      }
      if (callUsage.total > 0) turn.lastCallTotal = callUsage.total;
    }
  }
}

export function formatTurnMetrics(turn, requestSamples = null) {
  if (!turn) return null;
  const totals = turn.turnTotals || {
    input: turn.input,
    cached: turn.cached,
    cacheWrite: turn.cacheWrite,
    output: turn.output,
    reasoning: turn.reasoning,
    total: turn.total,
  };
  if (totals.total <= 0 && totals.input <= 0 && totals.output <= 0) return null;
  const cacheHitPercent = totals.input > 0
    ? Math.round(Math.min(100, (totals.cached / totals.input) * 100) * 10) / 10
    : 0;
  const contextUsed = turn.lastCallTotal || 0;
  const contextLimit = turn.contextLimit || 0;
  const contextPercent = contextLimit > 0 && contextUsed > 0
    ? Math.round(Math.min(100, (contextUsed / contextLimit) * 100) * 10) / 10
    : null;

  let ttftMs = turn.ttftMs;
  let tps = null;
  if (Array.isArray(requestSamples) && requestSamples.length) {
    let weightedTtft = 0, ttftTokens = 0;
    let decodeTokens = 0, decodeSeconds = 0;
    for (const sample of requestSamples) {
      if (sample?.success !== true) continue;
      const out = Number(sample.outputTokens) || 0;
      const dur = Number(sample.durationMs) || 0;
      const first = sample.firstTokenMs == null ? Number.NaN : Number(sample.firstTokenMs);
      if (out > 0 && Number.isFinite(first) && first >= 0) {
        weightedTtft += first * out;
        ttftTokens += out;
        const decodeWindow = dur - first;
        if (decodeWindow >= MIN_DECODE_WINDOW_MS && out / (decodeWindow / 1000) <= MAX_PLAUSIBLE_TPS) {
          decodeTokens += out;
          decodeSeconds += decodeWindow / 1000;
        }
      }
    }
    if (ttftTokens > 0) ttftMs = Math.round(weightedTtft / ttftTokens);
    if (decodeSeconds > 0) tps = Math.round(decodeTokens / decodeSeconds);
  }
  if (tps == null && turn.durationMs && totals.output > 0) {
    const decodeWindow = turn.calls === 1 && ttftMs != null && ttftMs >= 0
      ? turn.durationMs - ttftMs
      : turn.durationMs;
    if (decodeWindow >= MIN_DECODE_WINDOW_MS) {
      const rate = totals.output / (decodeWindow / 1000);
      if (rate <= MAX_PLAUSIBLE_TPS) tps = Math.round(rate);
    }
  }

  return {
    total: totals.total,
    input: totals.input,
    cached: totals.cached,
    output: totals.output,
    reasoning: totals.reasoning,
    cacheHitPercent,
    contextUsed,
    contextLimit,
    contextPercent,
    calls: turn.calls,
    durationMs: turn.durationMs,
    ttftMs,
    tps,
    model: turn.model || '',
    provider: turn.provider || '',
  };
}

export class TokenStatsReader {
  constructor({ codexHome, requestLogProvider, requestLogPath, providerCachePath } = {}) {
    this.codexHome = codexHome;
    this.requestLogProvider = requestLogProvider || (() => []);
    this.requestLogPath = requestLogPath === undefined ? resolveCodexPlusRequestLogPath() : requestLogPath;
    this.providerCachePath = providerCachePath || '';
    this.fileCache = new Map();
    this.threadFileMap = new Map();
    this.indexScannedAt = 0;
    this.dailyCache = new Map();
    this.responseProviders = new Map();
    this.lastRoutes = new Map();
    this.reads = new Map();
    this.requestLogState = { size: 0, mtimeMs: 0, remainder: '' };
    this.providerCacheLoaded = false;
    this.providerCacheDirty = false;
    this.providerCacheSaving = Promise.resolve();
  }

  home() {
    return resolveCodexHome(this.codexHome);
  }

  async ensureProviderCacheLoaded() {
    if (this.providerCacheLoaded) return;
    this.providerCacheLoaded = true;
    if (!this.providerCachePath) return;
    try {
      const parsed = JSON.parse((await readFile(this.providerCachePath, 'utf8')).replace(/^\uFEFF/, ''));
      const entries = Array.isArray(parsed?.entries) ? parsed.entries : [];
      for (const item of entries) {
        if (!Array.isArray(item) || typeof item[0] !== 'string' || !item[1] || typeof item[1] !== 'object') continue;
        const id = item[0].trim();
        const provider = String(item[1].provider || '').trim();
        const model = String(item[1].model || '').trim();
        if (id && provider) {
          this.responseProviders.set(id, { provider, model, threadId: String(item[1].threadId || '') });
        }
      }
      while (this.responseProviders.size > MAX_PROVIDER_CACHE) {
        const oldest = this.responseProviders.keys().next().value;
        this.responseProviders.delete(oldest);
      }
    } catch { /* Missing or unreadable cache starts empty. */ }
  }

  scheduleProviderCacheSave() {
    if (!this.providerCachePath || !this.providerCacheDirty) return;
    this.providerCacheDirty = false;
    const snapshot = JSON.stringify({
      version: 1,
      entries: [...this.responseProviders.entries()],
    });
    const target = this.providerCachePath;
    this.providerCacheSaving = this.providerCacheSaving.catch(() => {}).then(async () => {
      try {
        await mkdir(path.dirname(target), { recursive: true, mode: 0o700 });
        const temp = `${target}.tmp`;
        await writeFile(temp, snapshot, { mode: 0o600 });
        await rename(temp, target);
      } catch { /* Non-fatal; in-memory map remains intact. */ }
    });
  }

  ingestRequestLogEntries(entries) {
    if (!Array.isArray(entries) || !entries.length) return false;
    let updated = false;
    for (const entry of entries) {
      if (!entry || typeof entry !== 'object') continue;
      const responseId = String(entry.finalResponseId || entry.responseId || '').trim();
      const provider = extractEntryProvider(entry);
      if (!provider) continue;
      const model = parseModelSetting(entry.upstreamModel || entry.model).model;
      const threadId = String(entry.threadId || '').trim();
      const at = Number(entry.timestampMs || entry.startedAtMs) || Date.parse(entry.timestamp || '') || 0;
      if (threadId && entry.success === true && at > (this.lastRoutes.get(threadId)?.at || 0)) {
        this.lastRoutes.set(threadId, { provider, model, at });
      }
      if (!responseId) continue;
      const prev = this.responseProviders.get(responseId);
      if (prev?.threadId && threadId && prev.threadId !== threadId) continue;
      if (!prev || prev.provider !== provider || (model && prev.model !== model)) {
        updated = true;
      }
      this.responseProviders.delete(responseId);
      this.responseProviders.set(responseId, { provider, model: model || prev?.model || '', threadId: threadId || prev?.threadId || '' });
      while (this.responseProviders.size > MAX_PROVIDER_CACHE) {
        const oldest = this.responseProviders.keys().next().value;
        this.responseProviders.delete(oldest);
      }
    }
    if (updated) {
      this.providerCacheDirty = true;
      this.dailyCache.clear();
    }
    return updated;
  }

  async syncRequestLogFile() {
    if (!this.requestLogPath) return;
    let info;
    try { info = await stat(this.requestLogPath); } catch { return; }
    if (info.size === this.requestLogState.size && info.mtimeMs === this.requestLogState.mtimeMs) {
      return;
    }
    if (info.size < this.requestLogState.size) {
      this.requestLogState = { size: 0, mtimeMs: 0, remainder: '' };
    }
    const handle = await open(this.requestLogPath, 'r');
    const parsedEntries = [];
    try {
      let offset = this.requestLogState.size;
      while (offset < info.size) {
        const chunkSize = Math.min(MAX_READ_BYTES, info.size - offset);
        const buffer = Buffer.allocUnsafe(chunkSize);
        const { bytesRead } = await handle.read(buffer, 0, chunkSize, offset);
        if (bytesRead <= 0) break;
        offset += bytesRead;
        const text = this.requestLogState.remainder + buffer.subarray(0, bytesRead).toString('utf8');
        const lines = text.split(/\r?\n/);
        this.requestLogState.remainder = lines.pop() ?? '';
        for (const line of lines) {
          if (!line) continue;
          try {
            const row = JSON.parse(line);
            if (row && typeof row === 'object') parsedEntries.push(row);
          } catch { /* Ignore partial or malformed line. */ }
        }
      }
      if (this.requestLogState.remainder) {
        const trimmed = this.requestLogState.remainder.trim();
        if (trimmed.endsWith('}')) {
          try {
            const row = JSON.parse(trimmed);
            if (row && typeof row === 'object') parsedEntries.push(row);
            this.requestLogState.remainder = '';
          } catch { /* Wait for complete line. */ }
        }
      }
    } finally {
      await handle.close();
    }
    this.requestLogState.size = info.size;
    this.requestLogState.mtimeMs = info.mtimeMs;
    this.ingestRequestLogEntries(parsedEntries);
  }

  async syncRequestLogSources() {
    if (this.logRead) return this.logRead;
    this.logRead = this.readRequestLogSources().finally(() => { this.logRead = null; });
    return this.logRead;
  }

  async readRequestLogSources() {
    await this.ensureProviderCacheLoaded();
    await this.syncRequestLogFile();
    const liveLogs = this.requestLogProvider() || [];
    this.ingestRequestLogEntries(liveLogs);
    this.scheduleProviderCacheSave();
    return liveLogs;
  }

  resolveRecord(rec) {
    if (!rec.autoRouted || !rec.responseId) return rec;
    const hit = this.responseProviders.get(rec.responseId);
    if (!hit?.provider) return rec;
    return {
      ...rec,
      provider: hit.provider,
      model: hit.model || rec.model,
      autoRouted: false,
    };
  }

  async readFileIncremental(filePath, info) {
    if (this.reads.has(filePath)) return this.reads.get(filePath);
    const pending = this.readFileContents(filePath, info).finally(() => this.reads.delete(filePath));
    this.reads.set(filePath, pending);
    return pending;
  }

  async readFileContents(filePath, info) {
    let cached = this.fileCache.get(filePath);
    if (cached && cached.size === info.size && cached.mtimeMs === info.mtimeMs) {
      return cached.state;
    }
    if (!cached || info.size < cached.size) {
      cached = { size: 0, mtimeMs: 0, state: createEmptyFileState() };
    }
    const state = cached.state;
    const handle = await open(filePath, 'r');
    try {
      let offset = cached.size;
      while (offset < info.size) {
        const chunkSize = Math.min(MAX_READ_BYTES, info.size - offset);
        const buffer = Buffer.allocUnsafe(chunkSize);
        const { bytesRead } = await handle.read(buffer, 0, chunkSize, offset);
        if (bytesRead <= 0) break;
        offset += bytesRead;
        const text = state.remainder + buffer.subarray(0, bytesRead).toString('utf8');
        const lines = text.split(/\r?\n/);
        state.remainder = lines.pop() ?? '';
        for (const line of lines) {
          if (line) processRolloutLine(state, line);
        }
      }
      if (state.remainder) {
        const trimmed = state.remainder.trim();
        if (trimmed.endsWith('}')) {
          try {
            JSON.parse(trimmed);
            processRolloutLine(state, trimmed);
            state.remainder = '';
          } catch { /* Wait for full line on next write. */ }
        }
      }
    } finally {
      await handle.close();
    }
    cached.size = info.size;
    cached.mtimeMs = info.mtimeMs;
    this.fileCache.delete(filePath);
    this.fileCache.set(filePath, cached);
    if (state.threadId) this.threadFileMap.set(state.threadId, filePath);
    while (this.fileCache.size > MAX_CACHE_FILES) {
      const oldest = this.fileCache.keys().next().value;
      this.fileCache.delete(oldest);
    }
    return state;
  }

  async scanRecentSessionFiles(targetDate = localDateKey(), force = false) {
    const sessionsRoot = path.join(this.home(), 'sessions');
    const [year, month, day] = targetDate.split('-');
    const targetDayMs = new Date(`${targetDate}T00:00:00`).getTime();
    const candidates = new Set();

    // Check target day and previous day folders plus recent folders within 7 days
    // so threads started on earlier days with messages today are included.
    const checkDates = new Set([targetDate]);
    for (let offset = -1; offset >= -7; offset--) {
      checkDates.add(localDateKey(targetDayMs + offset * 86400000));
    }
    if (force || Date.now() - this.indexScannedAt > 15000) {
      this.indexScannedAt = Date.now();
    }
    for (const dateKey of checkDates) {
      const [y, m, d] = dateKey.split('-');
      const dayDir = path.join(sessionsRoot, y, m, d);
      let names;
      try { names = await readdir(dayDir); } catch { continue; }
      for (const name of names) {
        if (!name.endsWith('.jsonl')) continue;
        const full = path.join(dayDir, name);
        candidates.add(full);
        const idMatch = /([a-f0-9-]{36})\.jsonl$/i.exec(name);
        if (idMatch && !this.threadFileMap.has(idMatch[1])) {
          this.threadFileMap.set(idMatch[1], full);
        }
      }
    }
    const states = [];
    for (const full of candidates) {
      let info;
      try { info = await stat(full); } catch { continue; }
      // Skip older-day files not modified since targetDate midnight unless already cached.
      if (!full.includes(path.join(year, month, day)) && info.mtimeMs < targetDayMs && !this.fileCache.has(full)) {
        continue;
      }
      try {
        states.push(await this.readFileIncremental(full, info));
      } catch { /* Ignore unreadable concurrent file. */ }
    }
    return states;
  }

  async findThreadFile(threadId) {
    if (!threadId) return null;
    const known = this.threadFileMap.get(threadId);
    if (known) return known;
    await this.scanRecentSessionFiles(localDateKey(), true);
    if (this.threadFileMap.has(threadId)) return this.threadFileMap.get(threadId);
    const sessionsRoot = path.join(this.home(), 'sessions');
    let years;
    try { years = await readdir(sessionsRoot); } catch { return null; }
    for (const y of years.sort().reverse()) {
      let months;
      try { months = await readdir(path.join(sessionsRoot, y)); } catch { continue; }
      for (const m of months.sort().reverse()) {
        let days;
        try { days = await readdir(path.join(sessionsRoot, y, m)); } catch { continue; }
        for (const d of days.sort().reverse()) {
          const dayDir = path.join(sessionsRoot, y, m, d);
          let names;
          try { names = await readdir(dayDir); } catch { continue; }
          for (const name of names) {
            if (name.endsWith('.jsonl') && name.includes(threadId)) {
              const full = path.join(dayDir, name);
              this.threadFileMap.set(threadId, full);
              return full;
            }
          }
        }
      }
    }
    return null;
  }

  async threadTurnMetrics(threadId) {
    const recentLogsAll = await this.syncRequestLogSources();
    const filePath = await this.findThreadFile(threadId);
    if (!filePath) return new Map();
    let info;
    try { info = await stat(filePath); } catch { return new Map(); }
    const state = await this.readFileIncremental(filePath, info);
    const recentLogs = recentLogsAll.filter(entry => String(entry?.threadId || '') === threadId);
    const result = new Map();
    const turns = [...state.turns.values()];
    const lastTurnId = turns.at(-1)?.turnId;
    for (const turn of turns) {
      let resolvedTurn = turn;
      if (turn.autoRouted && turn.lastResponseId) {
        const hit = this.responseProviders.get(turn.lastResponseId);
        if (hit?.provider) {
          resolvedTurn = { ...turn, provider: hit.provider, model: hit.model || turn.model };
        }
      }
      const samples = turn.turnId === lastTurnId
        ? recentLogs.filter(entry => {
            if (!turn.startedAtMs) return true;
            const entryMs = Date.parse(entry.timestamp || '') || Number(entry.startedAtMs) || 0;
            return !entryMs || entryMs >= turn.startedAtMs - 2000;
          })
        : null;
      const formatted = formatTurnMetrics(resolvedTurn, samples);
      if (turn.modelChanges) result.set(turn.turnId, {...formatted, modelChanges:turn.modelChanges.slice()});
      else if (formatted) result.set(turn.turnId, formatted);
    }
    return result;
  }

  summarizeStates(states, targetDate = null) {
    const summary = {
      ...(targetDate ? { date: targetDate } : {}),
      totalTokens: 0,
      inputTokens: 0,
      cachedInputTokens: 0,
      cacheWriteInputTokens: 0,
      outputTokens: 0,
      reasoningOutputTokens: 0,
      calls: 0,
    };
    const providerMap = new Map();

    for (const state of states) {
      if (!state?.records) continue;
      for (const rawRec of state.records) {
        const rec = this.resolveRecord(rawRec);
        if (targetDate && rec.dateKey !== targetDate) continue;
        addBucket(summary, rec);
        let pGroup = providerMap.get(rec.provider);
        if (!pGroup) {
          pGroup = {
            provider: rec.provider,
            autoRouted: rec.autoRouted,
            totalTokens: 0,
            inputTokens: 0,
            cachedInputTokens: 0,
            cacheWriteInputTokens: 0,
            outputTokens: 0,
            reasoningOutputTokens: 0,
            calls: 0,
            models: new Map(),
          };
          providerMap.set(rec.provider, pGroup);
        } else if (!rec.autoRouted) {
          pGroup.autoRouted = false;
        }
        addBucket(pGroup, rec);
        let mGroup = pGroup.models.get(rec.model);
        if (!mGroup) {
          mGroup = {
            model: rec.model,
            totalTokens: 0,
            inputTokens: 0,
            cachedInputTokens: 0,
            cacheWriteInputTokens: 0,
            outputTokens: 0,
            reasoningOutputTokens: 0,
            calls: 0,
          };
          pGroup.models.set(rec.model, mGroup);
        }
        addBucket(mGroup, rec);
      }
    }

    const providers = [...providerMap.values()]
      .map(p => ({
        ...finalizeBucket({
          provider: p.provider,
          autoRouted: p.autoRouted,
          totalTokens: p.totalTokens,
          inputTokens: p.inputTokens,
          cachedInputTokens: p.cachedInputTokens,
          cacheWriteInputTokens: p.cacheWriteInputTokens,
          outputTokens: p.outputTokens,
          reasoningOutputTokens: p.reasoningOutputTokens,
          calls: p.calls,
        }),
        models: [...p.models.values()]
          .map(finalizeBucket)
          .sort((a, b) => b.totalTokens - a.totalTokens),
      }))
      .sort((a, b) => b.totalTokens - a.totalTokens);

    return { ...finalizeBucket(summary), providers };
  }

  async threadSummary(threadId, dateStr = localDateKey()) {
    await this.syncRequestLogSources();
    const targetDate = /^\d{4}-\d{2}-\d{2}$/.test(String(dateStr || '')) ? dateStr : localDateKey();
    if (!threadId) {
      return {
        threadId: '',
        date: targetDate,
        today: this.summarizeStates([], targetDate),
        total: this.summarizeStates([], null),
      };
    }
    const filePath = await this.findThreadFile(threadId);
    if (!filePath) {
      return {
        threadId,
        date: targetDate,
        today: this.summarizeStates([], targetDate),
        total: this.summarizeStates([], null),
      };
    }
    let info;
    try { info = await stat(filePath); } catch {
      return {
        threadId,
        date: targetDate,
        today: this.summarizeStates([], targetDate),
        total: this.summarizeStates([], null),
      };
    }
    const state = await this.readFileIncremental(filePath, info);
    const last = state.records.at(-1);
    const matched = this.responseProviders.get(last?.responseId);
    const byResponse = !matched?.threadId || matched.threadId === threadId ? matched : null;
    const recent = this.lastRoutes.get(threadId);
    const route = recent && recent.at > (last?.tsMs || 0) ? recent : byResponse || recent;
    return {
      threadId,
      date: targetDate,
      today: this.summarizeStates([state], targetDate),
      total: this.summarizeStates([state], null),
      latestProvider: state.activeProviderPrefix || route?.provider || (last?.autoRouted ? '' : last?.provider || ''),
      latestModel: state.activeBaseModel || route?.model || last?.model || '',
      routedProvider: route?.provider || '',
    };
  }

  async dailySummary(dateStr = localDateKey()) {
    await this.syncRequestLogSources();
    const targetDate = /^\d{4}-\d{2}-\d{2}$/.test(String(dateStr || '')) ? dateStr : localDateKey();
    const cached = this.dailyCache.get(targetDate);
    if (cached && Date.now() - cached.at < 15000) return cached.value;

    const states = await this.scanRecentSessionFiles(targetDate);
    const value = this.summarizeStates(states, targetDate);
    this.dailyCache.set(targetDate, { at: Date.now(), value });
    return value;
  }
}
