import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, appendFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { TokenStatsReader, localDateKey } from '../server/token-stats.mjs';
import { DesktopBridge } from '../server/desktop-bridge.mjs';
import { createGateway } from '../server/gateway.mjs';

function makeTempHome() {
  return mkdtempSync(path.join(tmpdir(), 'codex-token-stats-'));
}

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

    const reader = new TokenStatsReader({ codexHome: home });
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
    const tokenStats = new TokenStatsReader({ codexHome: home, requestLogProvider: () => fakeClient.recentRequests() });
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

    const usage = await bridge.usage(localDateKey(Date.parse(ts)));
    assert.equal(usage.available, true);
    assert.equal(usage.tokenStats.totalTokens, 550);
    assert.equal(usage.tokenStats.providers[0].provider, 'k站余额');
  } finally {
    rmSync(home, { recursive: true, force: true });
  }
});
