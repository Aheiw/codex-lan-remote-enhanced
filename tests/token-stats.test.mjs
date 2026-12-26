import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, appendFileSync, rmSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { TokenStatsReader, localDateKey } from '../server/token-stats.mjs';
import { DesktopBridge } from '../server/desktop-bridge.mjs';
import { createGateway } from '../server/gateway.mjs';
import { ProviderBalanceReader } from '../server/provider-balance.mjs';

test('explicit selection wins, automatic and group routes only use successful answers for this chat', async t => {
  const home = makeTempHome();
  t.after(() => rmSync(home, {recursive:true,force:true}));
  const tokenStats = new TokenStatsReader({codexHome:home,requestLogPath:''});
  tokenStats.ingestRequestLogEntries([
    {threadId:'a',success:true,timestampMs:1,relayName:'ignored',route:{steps:[{outcome:'answered',relayName:'matched'}]}},
    {threadId:'a',success:false,timestampMs:2,relayName:'failed'},
    {threadId:'b',success:true,timestampMs:3,relayName:'other'}
  ]);
  const balances = {forProvider:async provider => ({amount:provider === 'matched' ? 3 : 8, currency:'USD'})};
  const bridge = new DesktopBridge([{id:'a'}],{tokenStats,balances});
  t.after(() => bridge.close());
  for (const model of ['gpt-test','group/only/gpt-test','auto/gpt-test','choice/gpt-test']) {
    bridge.entries.get('a').store.state = {latestModel:model};
    const result = await bridge.usage(undefined,'a');
    assert.equal(result.currentProvider, model.startsWith('choice/') ? 'choice' : 'matched');
    assert.equal(result.balance.amount, model.startsWith('choice/') ? 8 : 3);
  }
});

test('synthetic Codex++ route ids do not override the provider that actually answered', async t => {
  const home = makeTempHome();
  t.after(() => rmSync(home, {recursive:true,force:true}));
  const tokenStats = new TokenStatsReader({codexHome:home,requestLogPath:''});
  const queries = [];
  const balances = {forProvider:async provider => {
    queries.push(provider);
    return {amount:19.87, currency:'USD'};
  }};
  const bridge = new DesktopBridge([{id:'a'}],{tokenStats,balances});
  t.after(() => bridge.close());
  const model = 'cpx-route-0123456789abcdef/gpt-6.3-astra';
  bridge.entries.get('a').store.state = {latestThreadSettings:{model}};
  tokenStats.ingestRequestLogEntries([
    {threadId:'b',success:true,timestampMs:1,relayName:'other'},
    {threadId:'a',success:false,timestampMs:2,relayName:'failed'},
  ]);
  const pending = await bridge.usage(undefined,'a');
  assert.equal(pending.currentProvider, '');
  assert.deepEqual(queries, []);
  tokenStats.ingestRequestLogEntries([
    {threadId:'a',success:true,timestampMs:3,route:{steps:[{outcome:'answered',relayName:'test relay'}]}},
  ]);
  const result = await bridge.usage(undefined,'a');
  assert.equal(result.currentProvider, 'test relay');
  assert.equal(result.selectedModel, model);
  assert.equal(result.currentModel, 'gpt-6.3-astra');
  assert.equal(result.balance.amount, 19.87);
  assert.deepEqual(queries, ['test relay']);
});

test('provider balances only query the configured provider and preserve zero, currency and quota units', async t => {
  const home = makeTempHome();
  t.after(() => rmSync(home, {recursive:true,force:true}));
  const configPath = path.join(home, 'gateway.json');
  const providers = ['one','two'].map(name => ({enabled:true,relay:{name,id:name,relayMode:'pureApi',upstreamBaseUrl:`https://${name}.test/v1`,apiKeys:[{id:'demo',apiKey:'demo'}]}}));
  writeFileSync(configPath, JSON.stringify({providers}));
  const calls = [];
  const request = async (url, options) => {
    calls.push(url.hostname);
    assert.equal(options.redirect, 'error');
    if (url.hostname === 'one.test') return Response.json({mode:'unrestricted',balance:0,unit:'USD',secret:'private'});
    if (url.pathname === '/api/usage/token/') return Response.json({data:{object:'token_usage',total_available:500000,unlimited_quota:false}});
    if (url.pathname === '/api/status') return Response.json({data:{quota_per_unit:500000,quota_display_type:'CNY',usd_exchange_rate:7}});
    return Response.json({});
  };
  const reader = new ProviderBalanceReader({configPath, request});
  assert.equal(await reader.forProvider('none'), null);
  const [first, same] = await Promise.all([reader.forProvider('one'),reader.forProvider('one')]);
  assert.equal(first.amount, 0);
  assert.equal(first.currency,'USD');
  assert.equal(first, same);
  assert.deepEqual(calls, ['one.test']);
  assert.ok(!JSON.stringify(first).includes('private'));
  const other = await reader.forProvider('two');
  assert.deepEqual([other.amount,other.currency,other.kind],[7,'CNY','keyQuota']);
});

test('provider balances surface sanitized HTTP errors and percentage-only subscription quotas', async t => {
  const home = makeTempHome();
  t.after(() => rmSync(home, {recursive:true,force:true}));
  const configPath = path.join(home, 'gateway.json');
  const secretKey = 'sk-secret-value-123456';
  const providers = [
    {enabled:true,relay:{name:'bal',id:'bal',relayMode:'pureApi',upstreamBaseUrl:'https://bal.test/v1',apiKeys:[{id:'k1',apiKey:secretKey}]}},
    {enabled:true,relay:{name:'sub',id:'sub',relayMode:'pureApi',upstreamBaseUrl:'https://sub.test/v1',apiKeys:[{id:'k2',apiKey:'demo-sub'}]}},
  ];
  writeFileSync(configPath, JSON.stringify({providers}));
  const request = async url => {
    if (url.hostname === 'bal.test' && url.pathname === '/v1/usage') {
      return Response.json({code:'GROUP_NOT_ALLOWED',message:`API Key ${secretKey} 分组受限`},{status:403});
    }
    if (url.hostname === 'bal.test') return new Response('not found',{status:404});
    if (url.hostname === 'sub.test' && url.pathname === '/v1/usage') {
      return Response.json({
        mode:'unrestricted',
        isValid:true,
        percentage_only:true,
        planName:'GPT + Gemini Plus',
        subscription:{daily_percentage:100.16,weekly_percentage:32.99,expires_at:'2026-12-28T14:27:45+08:00'},
      });
    }
    return new Response('not found',{status:404});
  };
  const reader = new ProviderBalanceReader({configPath, request});
  const err = await reader.forProvider('bal');
  assert.equal(err.kind, 'error');
  assert.equal(err.status, 403);
  assert.equal(err.code, 'GROUP_NOT_ALLOWED');
  assert.ok(err.message.includes('分组受限'));
  assert.ok(!JSON.stringify(err).includes(secretKey));

  const sub = await reader.forProvider('sub');
  assert.equal(sub.kind, 'percentage');
  assert.equal(sub.planName, 'GPT + Gemini Plus');
  assert.equal(sub.dailyUsedPercent, 100.16);
  assert.equal(sub.weeklyUsedPercent, 32.99);
  assert.equal(sub.expiresAt, '2026-12-28T14:27:45+08:00');
});

function makeTempHome() {
  return mkdtempSync(path.join(tmpdir(), 'codex-token-stats-'));
}

test('partial UTF-8 rows survive incremental reads, malformed lines and missing final newline', async t => {
  const home = makeTempHome();
  t.after(()=>rmSync(home,{recursive:true,force:true}));
  const file = path.join(home, 'events.jsonl');
  const reader = new TokenStatsReader({codexHome:home, requestLogPath:file});
  const row = Buffer.from(JSON.stringify({type:'session_meta', payload:{id:'测试'}, finalResponseId:'r', relayName:'测试'}));
  const split = row.indexOf('测') + 1;
  writeFileSync(file, 'bad\r\n');
  appendFileSync(file, row.subarray(0, split));
  const read = async () => {
    await reader.syncRequestLogFile();
    return reader.readFileIncremental(file, statSync(file));
  };
  assert.equal((await read()).threadId, '');
  assert.equal(reader.responseProviders.size, 0);
  appendFileSync(file, row.subarray(split));
  assert.equal((await read()).threadId, '测试');
  assert.equal(reader.responseProviders.get('r').provider, '测试');
  appendFileSync(file, '\r\n{"type":"session_meta","payload":{"id":"next"}}\n');
  assert.equal((await read()).threadId, 'next');
  writeFileSync(file, '{}\n');
  assert.equal((await read()).threadId, '');
});

test('single-thread usage reads only the matching standard rollout; daily totals still visit all', async t => {
  const home = makeTempHome();
  t.after(()=>rmSync(home,{recursive:true,force:true}));
  const day = localDateKey(), dir = path.join(home, 'sessions', ...day.split('-'));
  mkdirSync(dir,{recursive:true});
  const ids = ['11111111-1111-4111-8111-111111111111','22222222-2222-4222-8222-222222222222'];
  for (const id of ids) writeFileSync(path.join(dir,`rollout-${id}.jsonl`), JSON.stringify({
    type:'token_usage_record',payload:{thread_id:id,turn_id:'t',response_id:id,usage:{input_tokens:10}},
  }));
  const reader = new TokenStatsReader({codexHome:home,requestLogPath:''});
  assert.equal((await reader.threadSummary(ids[0],day)).total.totalTokens, 10);
  assert.equal(reader.fileCache.size, 1);
  assert.equal((await reader.dailySummary(day)).totalTokens, 20);
  assert.equal(reader.fileCache.size, 2);
});

test('model switches distinguish provider changes even after failed calls with no usage', async t=>{
  const home=makeTempHome();
  t.after(()=>rmSync(home,{recursive:true,force:true}));
  const day=localDateKey(), dir=path.join(home,'sessions',...day.split('-'));
  mkdirSync(dir,{recursive:true});
  const id='11111111-1111-4111-8111-111111111111';
  const setting=model=>({type:'event_msg',payload:{type:'thread_settings_applied',thread_settings:{model}}});
  const a='cpx-route-aaaa/x',b='cpx-route-bbbb/x';
  const rows=[setting(a),{type:'event_msg',payload:{type:'task_started',turn_id:'failed'}},
    {type:'turn_context',payload:{turn_id:'failed',model:a}},setting(b),setting(b)];
  writeFileSync(path.join(dir,`rollout-${id}.jsonl`),rows.map(r=>JSON.stringify(r)).join('\n')+'\n');
  const bridge=new DesktopBridge([],{tokenStats:new TokenStatsReader({codexHome:home,requestLogPath:''}),
    historyReader:{close(){},models:async()=>[{model:a,displayName:'X（A）'},{model:b,displayName:'X（B）'}]}});
  t.after(()=>bridge.close());
  assert.deepEqual((await bridge.displayMetrics(id)).get('failed').modelChanges,[{from:'X（A）',to:'X（B）'}]);
});

test('TokenStatsReader parses rollout incrementally, deduplicates response_id, and groups provider/auto model', async () => {
  const home = makeTempHome();
  try {
    const today = localDateKey();
    const [y, m, d] = today.split('-');
    const sessionDir = path.join(home, 'sessions', y, m, d);
    mkdirSync(sessionDir, { recursive: true });
    const threadId = '11111111-1111-4111-8111-111111111111';
    const file = path.join(sessionDir, `rollout-${today}T10-00-00-${threadId}.jsonl`);
    const ts = `${today}T10:00:05.000Z`;
    const lines = [
      { timestamp: ts, type: 'session_meta', payload: { id: threadId, model_provider: 'custom' } },
      { timestamp: ts, type: 'event_msg', payload: { type: 'thread_settings_applied', thread_settings: { model: 'k站订阅/gpt-6.1-sol', model_provider_id: 'custom' } } },
      { timestamp: ts, type: 'event_msg', payload: { type: 'task_started', turn_id: 'turn-1', model_context_window: 1000000, started_at: 1796550000 } },
      { timestamp: ts, type: 'token_usage_record', payload: { thread_id: threadId, turn_id: 'turn-1', response_id: 'resp-1', model: 'gpt-6.1-sol', usage: { input_tokens: 1000, cached_input_tokens: 800, output_tokens: 100, reasoning_output_tokens: 40, total_tokens: 1100 }, turn_token_usage: { input_tokens: 1000, cached_input_tokens: 800, output_tokens: 100, reasoning_output_tokens: 40, total_tokens: 1100 } } },
      // Duplicate response_id should not double count daily totals.
      { timestamp: ts, type: 'token_usage_record', payload: { thread_id: threadId, turn_id: 'turn-1', response_id: 'resp-1', model: 'gpt-6.1-sol', usage: { input_tokens: 1000, cached_input_tokens: 800, output_tokens: 100, reasoning_output_tokens: 40, total_tokens: 1100 }, turn_token_usage: { input_tokens: 1000, cached_input_tokens: 800, output_tokens: 100, reasoning_output_tokens: 40, total_tokens: 1100 } } },
      { timestamp: ts, type: 'event_msg', payload: { type: 'task_complete', turn_id: 'turn-1', duration_ms: 5000, time_to_first_token_ms: 1000 } },
    ];
    writeFileSync(file, lines.map(row => JSON.stringify(row)).join('\n') + '\n', 'utf8');

    const reader = new TokenStatsReader({ codexHome: home, requestLogPath: '' });
    const metrics1 = await reader.threadTurnMetrics(threadId);
    const turn1 = metrics1.get('turn-1');
    assert.equal(turn1.total, 1100);
    assert.equal(turn1.input, 1000);
    assert.equal(turn1.cached, 800);
    assert.equal(turn1.output, 100);
    assert.equal(turn1.cacheHitPercent, 80);
    assert.equal(turn1.ttftMs, 1000);
    assert.equal(turn1.tps, 25);
    assert.equal(turn1.contextPercent, 0.1);

    // Append a second turn using "自动" (no provider prefix -> grouped by model name).
    const more = [
      { timestamp: ts, type: 'event_msg', payload: { type: 'thread_settings_applied', thread_settings: { model: 'gemini-4-hydrogen', model_provider_id: 'custom' } } },
      { timestamp: ts, type: 'event_msg', payload: { type: 'task_started', turn_id: 'turn-2', model_context_window: 1000000, started_at: 1796550100 } },
      { timestamp: ts, type: 'token_usage_record', payload: { thread_id: threadId, turn_id: 'turn-2', response_id: 'resp-2', model: 'gemini-4-hydrogen', usage: { input_tokens: 2000, cached_input_tokens: 0, output_tokens: 200, reasoning_output_tokens: 0, total_tokens: 2200 }, turn_token_usage: { input_tokens: 2000, cached_input_tokens: 0, output_tokens: 200, reasoning_output_tokens: 0, total_tokens: 2200 } } },
    ];
    appendFileSync(file, more.map(row => JSON.stringify(row)).join('\n') + '\n', 'utf8');

    const daily = await reader.dailySummary(localDateKey(Date.parse(ts)));
    assert.equal(daily.totalTokens, 3300);
    assert.equal(daily.calls, 2);
    assert.equal(daily.providers.length, 2);
    const autoGroup = daily.providers.find(p => p.provider === 'gemini-4-hydrogen');
    const subGroup = daily.providers.find(p => p.provider === 'k站订阅');
    assert.equal(autoGroup.autoRouted, true);
    assert.equal(autoGroup.totalTokens, 2200);
    assert.equal(subGroup.autoRouted, false);
    assert.equal(subGroup.models[0].model, 'gpt-6.1-sol');
    assert.equal(subGroup.models[0].totalTokens, 1100);
  } finally {
    rmSync(home, { recursive: true, force: true });
  }
});

test('DesktopBridge exposes tokenStats in usage() and attaches turn.usage in snapshot', async () => {
  const home = makeTempHome();
  try {
    const today = localDateKey();
    const [y, m, d] = today.split('-');
    const sessionDir = path.join(home, 'sessions', y, m, d);
    mkdirSync(sessionDir, { recursive: true });
    const threadId = '22222222-2222-4222-8222-222222222222';
    const file = path.join(sessionDir, `rollout-${today}T12-00-00-${threadId}.jsonl`);
    const ts = `${today}T12:00:00.000Z`;
    writeFileSync(file, [
      { timestamp: ts, type: 'session_meta', payload: { id: threadId, model_provider: 'custom' } },
      { timestamp: ts, type: 'token_usage_record', payload: { thread_id: threadId, turn_id: 'turn-a', response_id: 'r1', model: 'k站余额/gpt-6.2-sol', usage: { input_tokens: 500, cached_input_tokens: 250, output_tokens: 50, total_tokens: 550 } } },
    ].map(r => JSON.stringify(r)).join('\n') + '\n', 'utf8');

    const fakeClient = {
      initialized: true,
      on() {},
      connect: async () => {},
      discoverOwner: async () => 'owner',
      followThread: async () => {},
      loadHistory: async () => ({ loaded: true }),
      readModelSettings: async () => ({}),
      enableThreadControl() {},
      close() {},
      recentRequests: () => [{ threadId, success: true, durationMs: 2500, firstTokenMs: 500, outputTokens: 50, timestamp: ts }],
    };
    const tokenStats = new TokenStatsReader({ codexHome: home, requestLogPath: '', requestLogProvider: () => fakeClient.recentRequests() });
    const bridge = new DesktopBridge([{ id: threadId, name: 'Test' }], { clientFactory: () => fakeClient, tokenStats });
    const entry = bridge.entries.get(threadId);
    entry.store.apply({
      type: 'snapshot',
      revision: 1,
      conversationState: { id: threadId, turns: [{ turnId: 'turn-a', status: 'completed', items: [] }] },
    });
    await bridge.refreshTurnMetrics(entry, { force: true });
    const snap = bridge.thread(threadId);
    assert.equal(snap.turns[0].usage.total, 550);
    assert.equal(snap.turns[0].usage.tps, 25);
    assert.equal(snap.turns[0].usage.ttftMs, 500);

    const usage = await bridge.usage(localDateKey(Date.parse(ts)), threadId);
    assert.equal(usage.available, true);
    assert.equal(usage.tokenStats.totalTokens, 550);
    assert.equal(usage.tokenStats.providers[0].provider, 'k站余额');
    assert.equal(usage.tokenStats.currentThread.threadId, threadId);
    assert.equal(usage.tokenStats.currentThread.today.totalTokens, 550);
    assert.equal(usage.tokenStats.currentThread.total.totalTokens, 550);
    assert.equal(usage.currentProvider, 'k站余额');
  } finally {
    rmSync(home, { recursive: true, force: true });
  }
});

test('TokenStatsReader threadSummary separates today and all-time totals for a thread', async () => {
  const home = makeTempHome();
  try {
    const today = localDateKey();
    const yesterday = localDateKey(Date.now() - 86400000);
    const [y, m, d] = today.split('-');
    const sessionDir = path.join(home, 'sessions', y, m, d);
    mkdirSync(sessionDir, { recursive: true });
    const threadId = '33333333-3333-4333-8333-333333333333';
    const file = path.join(sessionDir, `rollout-${today}T09-00-00-${threadId}.jsonl`);
    const tsYesterday = `${yesterday}T10:00:00.000Z`;
    const tsToday = `${today}T10:00:00.000Z`;
    const yesterdayKey = localDateKey(Date.parse(tsYesterday));
    const todayKey = localDateKey(Date.parse(tsToday));
    const lines = [
      { timestamp: tsYesterday, type: 'session_meta', payload: { id: threadId, model_provider: 'custom' } },
      { timestamp: tsYesterday, type: 'token_usage_record', payload: { thread_id: threadId, turn_id: 'turn-old', response_id: 'old-1', model: 'k站订阅/gpt-6.1-sol', usage: { input_tokens: 1000, cached_input_tokens: 500, output_tokens: 100, total_tokens: 1100 } } },
      { timestamp: tsToday, type: 'token_usage_record', payload: { thread_id: threadId, turn_id: 'turn-new', response_id: 'new-1', model: 'gemini-4-hydrogen', usage: { input_tokens: 2000, cached_input_tokens: 1000, output_tokens: 200, total_tokens: 2200 } } },
    ];
    writeFileSync(file, lines.map(row => JSON.stringify(row)).join('\n') + '\n', 'utf8');

    const reader = new TokenStatsReader({ codexHome: home, requestLogPath: '' });
    const summary = await reader.threadSummary(threadId, todayKey);
    assert.equal(summary.threadId, threadId);
    assert.equal(summary.today.totalTokens, todayKey === yesterdayKey ? 3300 : 2200);
    assert.equal(summary.total.totalTokens, 3300);
    assert.equal(summary.total.calls, 2);
    assert.equal(summary.total.providers.length, 2);
  } finally {
    rmSync(home, { recursive: true, force: true });
  }
});

test('TokenStatsReader resolves auto-routed calls from request-log.jsonl, live logs, and persisted provider cache', async () => {
  const home = makeTempHome();
  try {
    const today = localDateKey();
    const [y, m, d] = today.split('-');
    const sessionDir = path.join(home, 'sessions', y, m, d);
    mkdirSync(sessionDir, { recursive: true });
    const threadId = '44444444-4444-4444-8444-444444444444';
    const file = path.join(sessionDir, `rollout-${today}T14-00-00-${threadId}.jsonl`);
    const requestLogPath = path.join(home, 'request-log.jsonl');
    const providerCachePath = path.join(home, 'token-providers.local.json');
    const ts = `${today}T14:00:00.000Z`;
    const dateKey = localDateKey(Date.parse(ts));

    writeFileSync(file, [
      { timestamp: ts, type: 'session_meta', payload: { id: threadId, model_provider: 'custom' } },
      { timestamp: ts, type: 'event_msg', payload: { type: 'thread_settings_applied', thread_settings: { model: 'gemini-4-hydrogen', model_provider_id: 'custom' } } },
      { timestamp: ts, type: 'event_msg', payload: { type: 'task_started', turn_id: 'turn-auto-1', model_context_window: 1000000 } },
      { timestamp: ts, type: 'token_usage_record', payload: { thread_id: threadId, turn_id: 'turn-auto-1', response_id: 'resp-auto-sub', model: 'gemini-4-hydrogen', usage: { input_tokens: 1000, cached_input_tokens: 500, output_tokens: 100, total_tokens: 1100 } } },
      { timestamp: ts, type: 'event_msg', payload: { type: 'task_started', turn_id: 'turn-auto-2', model_context_window: 1000000 } },
      { timestamp: ts, type: 'token_usage_record', payload: { thread_id: threadId, turn_id: 'turn-auto-2', response_id: 'resp-auto-bal', model: 'gemini-4-hydrogen', usage: { input_tokens: 2000, cached_input_tokens: 1500, output_tokens: 200, total_tokens: 2200 } } },
      { timestamp: ts, type: 'event_msg', payload: { type: 'task_started', turn_id: 'turn-auto-3', model_context_window: 1000000 } },
      { timestamp: ts, type: 'token_usage_record', payload: { thread_id: threadId, turn_id: 'turn-auto-3', response_id: 'resp-auto-live', model: 'gemini-4-hydrogen', usage: { input_tokens: 3000, cached_input_tokens: 0, output_tokens: 300, total_tokens: 3300 } } },
    ].map(row => JSON.stringify(row)).join('\n') + '\n', 'utf8');

    // First entry directly has relayName, second entry comes from answered route step.
    writeFileSync(requestLogPath, [
      { finalResponseId: 'resp-auto-sub', relayId: 'k站订阅', relayName: 'k站订阅', model: 'gemini-4-hydrogen', upstreamModel: 'gemini-4-hydrogen' },
      { finalResponseId: 'resp-auto-bal', model: 'gemini-4-hydrogen', route: { steps: [{ relayId: 'k站订阅', relayName: 'k站订阅', outcome: 'failed' }, { relayId: 'k站余额', relayName: 'k站余额', outcome: 'answered' }] } },
    ].map(row => JSON.stringify(row)).join('\n') + '\n', 'utf8');

    let liveLogs = [];
    const reader = new TokenStatsReader({
      codexHome: home,
      requestLogPath,
      providerCachePath,
      requestLogProvider: () => liveLogs,
    });

    const initialDaily = await reader.dailySummary(dateKey);
    assert.equal(initialDaily.totalTokens, 6600);
    assert.equal(initialDaily.providers.find(p => p.provider === 'k站订阅')?.totalTokens, 1100);
    assert.equal(initialDaily.providers.find(p => p.provider === 'k站余额')?.totalTokens, 2200);
    assert.equal(initialDaily.providers.find(p => p.provider === 'gemini-4-hydrogen')?.autoRouted, true);

    // Live /request-log/recent arrives for the third response and invalidates daily cache.
    liveLogs = [
      { threadId, finalResponseId: 'resp-auto-live', relayId: 'k站余额', relayName: 'k站余额', model: 'gemini-4-hydrogen', upstreamModel: 'gemini-4-hydrogen', success: true, durationMs: 2000, firstTokenMs: 400, outputTokens: 300, timestamp: ts },
    ];
    const updatedDaily = await reader.dailySummary(dateKey);
    assert.equal(updatedDaily.providers.length, 2);
    assert.equal(updatedDaily.providers.find(p => p.provider === 'k站余额')?.totalTokens, 5500);
    assert.equal(updatedDaily.providers.find(p => p.provider === 'k站余额')?.autoRouted, false);

    const turnMetrics = await reader.threadTurnMetrics(threadId);
    assert.equal(turnMetrics.get('turn-auto-3')?.provider, 'k站余额');

    await reader.providerCacheSaving;
    // Simulate Codex++ rotating request-log.jsonl: cached mappings still resolve in a fresh reader.
    writeFileSync(requestLogPath, '', 'utf8');
    const readerAfterTrim = new TokenStatsReader({
      codexHome: home,
      requestLogPath,
      providerCachePath,
      requestLogProvider: () => [],
    });
    const threadStats = await readerAfterTrim.threadSummary(threadId, dateKey);
    assert.equal(threadStats.total.providers.length, 2);
    assert.equal(threadStats.total.providers.find(p => p.provider === 'k站余额')?.totalTokens, 5500);
    assert.equal(threadStats.total.providers.find(p => p.provider === 'k站订阅')?.totalTokens, 1100);
    assert.equal(threadStats.latestProvider, 'k站余额');
  } finally {
    rmSync(home, { recursive: true, force: true });
  }
});
