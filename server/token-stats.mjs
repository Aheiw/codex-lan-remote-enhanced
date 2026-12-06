import { open, readdir, stat } from 'node:fs/promises';
import { homedir } from 'node:os';
import path from 'node:path';

const MAX_CACHE_FILES = 128;
const MAX_READ_BYTES = 8 * 1024 * 1024;
const MAX_PLAUSIBLE_TPS = 5000;
const MIN_DECODE_WINDOW_MS = 50;

export function resolveCodexHome(override) {
  return override || process.env.CODEX_HOME || path.join(homedir(), '.codex');
}

export function localDateKey(ms = Date.now()) {
  const d = new Date(ms);
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return `${y}-${m}-${day}`;
}

function parseModelSetting(raw) {
  const value = String(raw || '').trim();
  if (!value) return { provider: '', model: '' };
  const slash = value.indexOf('/');
  if (slash > 0 && slash < value.length - 1) {
    return { provider: value.slice(0, slash).trim(), model: value.slice(slash + 1).trim() };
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
  constructor({ codexHome, requestLogProvider } = {}) {
    this.codexHome = codexHome;
    this.requestLogProvider = requestLogProvider || (() => []);
    this.fileCache = new Map();
    this.threadFileMap = new Map();
    this.indexScannedAt = 0;
    this.dailyCache = new Map();
  }

  home() {
    return resolveCodexHome(this.codexHome);
  }

  async readFileIncremental(filePath, info) {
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
    const filePath = await this.findThreadFile(threadId);
    if (!filePath) return new Map();
    let info;
    try { info = await stat(filePath); } catch { return new Map(); }
    const state = await this.readFileIncremental(filePath, info);
    const recentLogs = (this.requestLogProvider() || []).filter(entry => String(entry?.threadId || '') === threadId);
    const result = new Map();
    const turns = [...state.turns.values()];
    const lastTurnId = turns.at(-1)?.turnId;
    for (const turn of turns) {
      const samples = turn.turnId === lastTurnId
        ? recentLogs.filter(entry => {
            if (!turn.startedAtMs) return true;
            const entryMs = Date.parse(entry.timestamp || '') || Number(entry.startedAtMs) || 0;
            return !entryMs || entryMs >= turn.startedAtMs - 2000;
          })
        : null;
      const formatted = formatTurnMetrics(turn, samples);
      if (formatted) result.set(turn.turnId, formatted);
    }
    return result;
  }

  async dailySummary(dateStr = localDateKey()) {
    const targetDate = /^\d{4}-\d{2}-\d{2}$/.test(String(dateStr || '')) ? dateStr : localDateKey();
    const cached = this.dailyCache.get(targetDate);
    if (cached && Date.now() - cached.at < 15000) return cached.value;

    const states = await this.scanRecentSessionFiles(targetDate);
    const summary = {
      date: targetDate,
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
      for (const rec of state.records) {
        if (rec.dateKey !== targetDate) continue;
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

    const value = { ...finalizeBucket(summary), providers };
    this.dailyCache.set(targetDate, { at: Date.now(), value });
    return value;
  }
}
