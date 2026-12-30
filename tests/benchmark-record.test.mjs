import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { recordRounds, resolveBaseline, summarize, tailEvidence } from '../scripts/benchmark-record.mjs';
import { contentDigest, gatewayPlan, livePlan, percentile, publishWrites } from '../scripts/benchmark-stats.mjs';
import { comparisonPlan, summarizeComparison, validateRun } from '../scripts/benchmark-compare.mjs';

function fixture() {
  return ['B', 'A', 'A', 'B', 'B', 'A'].flatMap((group, i) => ['short', 'long'].map(name => {
    const p50 = name === 'long' ? 100 : [10, 4, 40, 11, 9, 5][i];
    const p95 = name === 'long' ? 110 : group === 'B' ? 50 : 55;
    return { name, group, round: i + 1, warmups: 1, firstFrameMs: 2, initialBytes: 800,
      first: 1, p50, p95, frames: 20, wire: 5000, cpuMs: 4, maxRssKiB: 42000, heapUsedBytes: 9000,
      frameBytes: Array(20).fill(250), injectedMs: Array.from({ length: 32 }, (_, i) => i * 60),
      timerStartedMs: Array.from({ length: 31 }, (_, i) => i * 60 + 20),
      timerResumedMs: Array.from({ length: 31 }, (_, i) => (i + 1) * 60),
      waitsMs: [1, ...Array(29).fill(p50), p95, p95] };
  }));
}

test('fixed frame replay uses both live inputs and reconciles every encoding stage', () => {
  const output = execFileSync(process.execPath, ['scripts/benchmark-live.mjs', '.', '--frames'], {
    cwd: join(import.meta.dirname, '..'), encoding: 'utf8', windowsHide: true, timeout: 30000,
  });
  const rows = output.trim().split(/\r?\n/).map(line => JSON.parse(line));
  assert.deepEqual(rows.map(r => r.name), livePlan.names);
  assert.deepEqual(rows.map(r => [r.windowBits, r.chunkSize]), [[11, 2048], [15, 16384]]);
  for (const row of rows) {
    assert.equal(row.warmups, 100);
    assert.equal(row.samples.length, 400);
    assert.match(row.rawSha256, /^[a-f0-9]{64}$/);
    assert.match(row.frameSha256, /^[a-f0-9]{64}$/);
    assert.ok(row.bytes > 4 && row.rawBytes > 0 && row.cpuMs >= 0 && row.maxRssKiB > 0 && row.heapUsedBytes > 0);
    for (const { prepareMs, gzipMs, packMs, totalMs } of row.samples) {
      assert.ok([prepareMs, gzipMs, packMs, totalMs].every(v => Number.isFinite(v) && v >= 0));
      assert.ok(Math.abs(prepareMs + gzipMs + packMs - totalMs) < 1e-6);
    }
  }
  assert.ok(rows[1].rawBytes > rows[0].rawBytes);
});

test('metadata cost benchmark separates provider, construction and semantic comparison', () => {
  const dir = mkdtempSync(join(tmpdir(), 'gateway-metadata-bench-'));
  try {
    const output = execFileSync(process.execPath, ['scripts/benchmark-gateway-metadata.mjs', dir], {
      cwd: join(import.meta.dirname, '..'), encoding: 'utf8', windowsHide: true, timeout: 30000,
      env: { ...process.env, METADATA_BENCH_ITERATIONS: '20000', METADATA_BENCH_ROUNDS: '3' },
    });
    const result = JSON.parse(output.trim());
    assert.equal(result.statusCalls.legacy, 160000);
    assert.equal(result.statusCalls.optimized, 80000);
    assert.equal(result.statusCalls.cached, 1);
    assert.equal(result.statusCalls.fast, 0);
    assert.equal(result.statusCalls.construction, 0);
    assert.deepEqual(Object.keys(result.mediansMs).sort(),
      ['addressCompare', 'cached', 'construction', 'fast', 'legacy', 'networkCompare', 'optimized', 'sharedCompare', 'sharedRowsCompare']);
    assert.ok(Object.values(result.mediansMs).every(value => Number.isFinite(value) && value > 0));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('live report groups process medians by scenario and exposes both noisy and slower results', () => {
  const { summary, alerts, losses } = summarize(fixture());
  assert.deepEqual(summary.short.p50, { B: 10, A: 5, speedup: 2 });
  assert.deepEqual(summary.long.p50, { B: 100, A: 100, speedup: 1 });
  assert.deepEqual(alerts, [
    { name: 'short', metric: 'p50', group: 'A', reason: 'spread-over-20pct', rounds: [2, 3, 6], values: [4, 40, 5] },
    { name: 'short', metric: 'p95', baseline: 'B', before: 50, after: 55, lossPct: 10, reason: 'regression-at-least-10pct' },
  ]);
  assert.equal(losses.length, 1);
  assert.ok(summary.short.p95.speedup < 1);
});

test('incomplete, misordered or nonnumeric live samples cannot become a baseline', () => {
  const samples = fixture();
  assert.throws(() => summarize(samples.slice(1)), /Incomplete benchmark/);
  assert.throws(() => summarize([...samples].reverse()), /Unexpected order/);
  samples[0].waitsMs.pop();
  assert.throws(() => summarize(samples), /Incomplete waits/);
  samples[0].waitsMs.push(null);
  assert.throws(() => summarize(samples), /Invalid live metric/);
});

test('live baseline rejects command options and Git revision expressions before resolving', () => {
  for (const ref of [undefined, '', '--all', 'HEAD', 'head', 'ORIG_HEAD', 'refs/heads/main',
    'refs/remotes/origin/HEAD', 'HEAD:server', 'a..b', 'HEAD^', 'a;echo', 'x\n--help']) {
    assert.throws(() => resolveBaseline(ref), /trusted local Git/);
  }
});

test('content identity binds sorted filenames and bytes, including untracked modules', () => {
  const original = contentDigest({ a: '1', b: '2' });
  assert.equal(original, contentDigest({ b: '2', a: '1' }));
  for (const changed of [{ b: '2' }, { a: '1', b: '3' }, { c: '1', b: '2' }, { a: '1', b: '2', c: '1' }]) {
    assert.notEqual(original, contentDigest(changed));
  }
  assert.throws(() => contentDigest({}));
});

test('nearest rank keeps injection order and rejects invented statistics or timing conditions', () => {
  const raw = Array.from({ length: 32 }, (_, i) => 32 - i);
  assert.equal(percentile(raw, .5), 16);
  assert.equal(percentile(raw, .95), 31);
  assert.equal(raw[0], 32);
  for (const patch of [{ first: 2 }, { p50: 20 }, { p95: 3 }, { wire: 0 }, { frames: 19 },
    { frameBytes: Array(20).fill(0) }, { cpuMs: Infinity }, { maxRssKiB: -1 }, { heapUsedBytes: null },
    { firstFrameMs: undefined }, { initialBytes: 0 }, { warmups: 0 }, { injectedMs: [] }, { round: 2 }]) {
    const rows = fixture();
    Object.assign(rows[0], patch);
    assert.throws(() => summarize(rows));
  }
  const swapped = fixture();
  [swapped[0], swapped[1]] = [swapped[1], swapped[0]];
  assert.throws(() => summarize(swapped), /Unexpected order/);
});

test('small losses, zero baselines, injection drift and process resource regressions stay visible', () => {
  const rows = fixture();
  for (const row of rows) {
    row.cpuMs = row.group === 'B' ? 0 : 1;
    row.firstFrameMs = row.group === 'B' ? 100 : 105;
    row.maxRssKiB = row.group === 'B' ? 1000 : 1100;
  }
  rows[2].injectedMs[4] += 13;
  const { alerts, losses } = summarize(rows);
  assert.ok(alerts.some(a => a.reason === 'injection-drift' && a.round === 2));
  assert.ok(alerts.some(a => a.metric === 'maxRssKiB' && a.lossPct === 10));
  assert.ok(losses.some(a => a.metric === 'firstFrameMs' && a.lossPct === 5));
  assert.ok(!alerts.some(a => a.metric === 'firstFrameMs'));
  assert.ok(losses.some(a => a.metric === 'cpuMs' && a.lossPct === null));
});

test('live timer evidence must span each wait in order and exclude the unscheduled first segment', () => {
  for (const mutate of [
    row => { delete row.timerStartedMs; },
    row => row.timerStartedMs.push(0),
    row => row.timerResumedMs.pop(),
    row => { row.timerResumedMs[1] = null; },
    row => { row.timerStartedMs[1] = 59; },
    row => { row.timerResumedMs[1] = 79; },
    row => { row.timerResumedMs[1] = 121; },
  ]) {
    const rows = fixture();
    mutate(rows[0]);
    assert.throws(() => summarize(rows), /timer trace/);
  }
});

test('desktop and JVM live reports count the first threshold crossing without adjusting waits', () => {
  const rows = fixture();
  const row = rows[0];
  row.injectedMs.splice(0, 7, 13, 75, 134, 193, 227, 312, 348);
  row.timerStartedMs[0] = 73;
  row.timerResumedMs.splice(0, 6, 74, 133, 192, 227, 312, 348);
  const expected = { name: 'short', group: 'B', round: 1, reason: 'injection-drift', driftMs: 15,
    counts: { early: 1, beforeWait: 1, onResume: 1, preparation: 2 } };
  const result = summarize(rows);
  assert.deepEqual(result.alerts.filter(a => a.reason === 'injection-drift'), [expected]);
  assert.deepEqual(result.summary, summarize(fixture()).summary);
  const plan = comparisonPlan('live');
  const samples = [];
  for (let i = 0; i < rows.length; i += 2) {
    const batch = rows.slice(i, i + 2).map(r => ({ ...r, javaNs: Array(15).fill(1e6),
      javaMs: 1, allocatedBytes: Array(15).fill(500), allocated: 500 }));
    samples.push(...validateRun(plan, batch));
  }
  const cross = summarizeComparison(plan, samples);
  assert.deepEqual(cross.alerts.filter(a => a.reason === 'injection-drift'), [expected]);
});

test('original live reports can be recomputed only with their matching untraced workload', () => {
  const rows = fixture();
  const { injectionTrace, ...original } = livePlan;
  assert.throws(() => summarize(rows, { ...livePlan, intervalMs: 61 }), /Unexpected traced live plan/);
  assert.throws(() => summarize(rows, original), /Unexpected injection trace/);
  for (const row of rows) {
    delete row.timerStartedMs;
    delete row.timerResumedMs;
  }
  rows[0].injectedMs[3] += 13;
  assert.throws(() => summarize(rows), /Incomplete timer trace/);
  assert.throws(() => summarize(rows, { ...original, intervalMs: 61 }), /Unexpected original live plan/);
  assert.deepEqual(summarize(rows, original).alerts[0],
    { name: 'short', group: 'B', round: 1, reason: 'injection-drift', driftMs: 13 });
});

function timedRow() {
  const waitsMs = Array(32).fill(10);
  return { ...fixture()[0], waitsMs, first: 10, p50: 10, p95: 10,
    frames: 32, frameBytes: Array(32).fill(200), wire: 6400 };
}

function tracedRow() {
  const row = timedRow();
  row.publishes = row.injectedMs.map(t => ({
    kind: 'fast', scheduledMs: t, delayMs: 5, idleMs: 8, activeMs: 1, callbackMs: t + 9, writeMs: t + 10,
  }));
  row.frameTrace = [
    { snapshotMs: .5, encodeMs: 1, writeMs: 2, returnedMs: 2.1, bytes: 800, rawBytes: 1200, kind: 'full' },
    ...row.injectedMs.map(t => ({ snapshotMs: t + 9, encodeMs: t + 9.5, writeMs: t + 10,
      returnedMs: t + 10.1, bytes: 200, rawBytes: 310, kind: 'append' })),
  ];
  return row;
}

test('initial request and frame boundaries reconcile with writes without changing older reports', () => {
  const rows = fixture().map(({ group, name, round }) => ({ ...tracedRow(), group, name, round }));
  Object.assign(rows[0].publishes[0], { delayMs: 0, immediate: true });
  const { short } = summarize(rows, gatewayPlan).summary;
  assert.equal(short.requestMs.A, .5);
  assert.equal(short.snapshotMs.B, .5);
  assert.equal(short.encodeMs.B, 1);
  assert.equal(short.updateEncodeMs.A, .5);
  assert.equal(short.updateRawBytes.B, 32 * 310);
  assert.equal(short.bytesPerFrame.A, 200);
  const previous = { ...gatewayPlan, publishTrace: 'gateway-timer-v1' };
  assert.throws(() => summarize(rows, previous), /loop trace/);
  for (const row of rows) row.publishes = row.publishes.map(({ idleMs, activeMs, ...event }) => event);
  assert.equal(summarize(rows, previous).summary.short.bytesPerFrame.A, 200);
  assert.throws(() => summarize(rows, gatewayPlan), /loop trace/);
  const { frameTrace, ...old } = previous;
  assert.throws(() => summarize(rows, old), /Unexpected frame trace/);
  for (const row of rows) delete row.frameTrace;
  assert.ok(!('requestMs' in summarize(rows, old).summary.long));
  assert.throws(() => summarize(rows, previous), /Incomplete frame trace/);
});

test('a timer can yield to the same batch without losing its original deadline or cancellation', () => {
  const row = tracedRow();
  Object.assign(row.publishes[0], { readyMs: 8, idleMs: 7 });
  row.publishes.unshift({ kind: 'fast', scheduledMs: 0, delayMs: 1, readyMs: 2,
    idleMs: 1.5, activeMs: .5, cancelledMs: 2.5 });
  assert.equal(publishWrites(row, gatewayPlan).length, 32);
  const tail = tailEvidence(row, gatewayPlan);
  assert.equal(tail.waitMs, 10);
  for (const patch of [{ idleMs: -1 }, { activeMs: null }, { activeMs: 2 }, { readyMs: -1 },
    { readyMs: 10 }, { kind: 'regular', delayMs: 250 }, { delayMs: 0, immediate: true }]) {
    const invalid = structuredClone(row);
    Object.assign(invalid.publishes[1], patch);
    assert.throws(() => tailEvidence(invalid, gatewayPlan), /publish/);
  }
  row.publishes[0].cancelledMs = 1;
  assert.throws(() => tailEvidence(row, gatewayPlan), /publish handoff/);
});

test('invalid frame timing, payload type and byte evidence reject the entire sample', () => {
  for (const [i, patch] of [[0,{ snapshotMs:-1 }], [0,{ writeMs:1.9 }], [0,{ kind:'append' }],
    [1,{ snapshotMs:8 }], [1,{ encodeMs:11 }], [1,{ writeMs:9.9 }], [1,{ returnedMs:70 }],
    [1,{ bytes:201 }], [1,{ rawBytes:null }], [1,{ kind:'full' }]]) {
    const row = tracedRow();
    Object.assign(row.frameTrace[i], patch);
    assert.throws(() => tailEvidence(row, gatewayPlan), /frame/);
  }
  const row = tracedRow();
  row.publishes[0].immediate = true;
  assert.throws(() => tailEvidence(row, gatewayPlan), /immediate/);
});

test('a regular batch can preempt a pending fast reply or expire without a write', () => {
  const row = tracedRow();
  const regular = { kind: 'regular', scheduledMs: 1555, delayMs: 250, idleMs: 250, activeMs: 4,
    callbackMs: 1809, writeMs: 1810 };
  row.publishes[30] = { kind: 'fast', scheduledMs: 1800, delayMs: 30, cancelledMs: 1809 };
  row.publishes.splice(26, 0, regular);
  row.publishes.unshift({ kind: 'regular', scheduledMs: 0, delayMs: 250, idleMs: 250, activeMs: 3, callbackMs: 253 });
  assert.equal(publishWrites(row)[30], regular);
  assert.deepEqual(tailEvidence(row, gatewayPlan).publish,
    { ...regular, dueMs: 1805, callbackDriftMs: 4, callbackToWriteMs: 1 });
  assert.throws(() => tailEvidence(row, livePlan), /Unexpected publish trace/);
  assert.throws(() => tailEvidence(timedRow(), gatewayPlan), /Missing publish trace/);
});

test('one fast callback can deliver multiple segments without inventing intervening writes', () => {
  const row = tracedRow();
  row.waitsMs.splice(30, 2, 102, 42);
  row.p95 = 42;
  row.frames--;
  row.wire -= row.frameBytes.pop();
  const fast = { kind: 'fast', scheduledMs: 1801, delayMs: 90, idleMs: 97, activeMs: 1, readyMs: 1899,
    callbackMs: 1900, writeMs: 1902 };
  row.publishes.splice(30, 2, fast);
  row.frameTrace.splice(31, 2, { ...row.frameTrace[31], snapshotMs:1900, encodeMs:1901, writeMs:1902, returnedMs:1903 });
  const tail = tailEvidence(row, gatewayPlan);
  assert.equal(tail.segment, 32);
  assert.equal(tail.previousWriteMs, 1750);
  assert.deepEqual(tail.publish, { ...fast, dueMs: 1891, callbackDriftMs: 9, callbackToWriteMs: 2 });
});

test('missing, contradictory or reordered publish observations invalidate the round', () => {
  for (const patch of [{ kind: 'unknown' }, { delayMs: 250 }, { scheduledMs: -1 }, { callbackMs: null },
    { cancelledMs: 302 }, { callbackMs: 299 }, { callbackMs: 311 }, { writeMs: 312 }, { writeMs: undefined }]) {
    const row = tracedRow();
    Object.assign(row.publishes[5], patch);
    assert.throws(() => tailEvidence(row, gatewayPlan), /publish/);
  }
  const row = tracedRow();
  row.publishes.reverse();
  assert.throws(() => tailEvidence(row, gatewayPlan), /Unordered publish/);
});

test('P95 uses the preceding distinct write and the matching timer, without subtracting drift', () => {
  const row = timedRow();
  row.injectedMs[5] = 302;
  row.timerResumedMs[4] = 301;
  row.waitsMs.splice(2, 5, 120, 60, 0, 100, 42);
  Object.assign(row, { p95: 100, frames: 29, frameBytes: Array(29).fill(200), wire: 5800 });
  const expected = { name: 'short', group: 'B', round: 1, segment: 6, waitMs: 100, over100Ms: 1,
    previousWriteMs: 240, injectedMs: 302, writeMs: 402, injectionDriftMs: 2, resumeDriftMs: 1 };
  assert.deepEqual(tailEvidence(row), expected);
  const { timerStartedMs, timerResumedMs, ...originalRow } = row;
  const { injectionTrace, ...originalPlan } = livePlan;
  assert.deepEqual(tailEvidence(originalRow, originalPlan), { ...expected, resumeDriftMs: null });
  assert.equal(tailEvidence(timedRow()).segment, 31); // Equal waits retain injection order.
});

test('P95 does not invent a previous frame, a timer for segment one or a missing update', () => {
  const row = timedRow();
  row.first = row.p95 = row.waitsMs[0] = 50;
  row.waitsMs[1] = 51;
  const tail = tailEvidence(row);
  assert.equal(tail.segment, 1);
  assert.equal(tail.previousWriteMs, null);
  assert.equal(tail.resumeDriftMs, null);
  row.waitsMs[0] = row.first = 111;
  row.p95 = 51;
  assert.throws(() => tailEvidence(row), /match update writes/);
  row.waitsMs[0] = row.first = 112;
  assert.throws(() => tailEvidence(row), /Reordered update writes/);
});

test('same-worktree control pins both inputs before any worker and records both slot labels', t => {
  const dir = mkdtempSync(join(tmpdir(), 'control-fixture-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const files = { 'server/gateway.mjs': 'a'.repeat(64) };
  const A = { worktreeHead: '1'.repeat(40), files, sha256: contentDigest(files) };
  const control = { kind: 'same-worktree', expectedSha256: A.sha256 };
  const metadata = { control, sources: { A, B: structuredClone(A) } };
  const slots = [];
  const run = group => {
    slots.push(group);
    return { status: 0, stdout: ['short', 'long'].map(name => JSON.stringify({ ...tracedRow(), name })).join('\n') };
  };
  for (const [change, error] of [
    [m => { m.sources.B.files['server/gateway.mjs'] = 'b'.repeat(64); }, /snapshots differ/],
    [m => { m.control.expectedSha256 = '0'.repeat(64); }, /Unexpected control snapshot/],
    [m => { for (const side of Object.values(m.sources)) side.files.extra = 'c'.repeat(64); }, /control digest/],
  ]) {
    const invalid = structuredClone(metadata);
    change(invalid);
    assert.throws(() => recordRounds(dir, invalid, run), error);
  }
  assert.deepEqual(slots, []);
  const report = recordRounds(dir, metadata, run);
  assert.deepEqual(JSON.parse(readFileSync(join(dir, 'plan.json'))).control, control);
  assert.deepEqual(report.control, control);
  assert.deepEqual(slots, livePlan.order);
  assert.deepEqual(report.tails, report.samples.map(row => tailEvidence(row, report.workload)));
  assert.equal(report.tails.length, 12);
  assert.equal(report.tails[11].group, 'A');
  assert.equal(report.tails[11].round, 6);
});

test('round evidence survives a failed worker and cannot masquerade as a complete report', t => {
  const dir = mkdtempSync(join(tmpdir(), 'benchmark-fixture-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const read = file => JSON.parse(readFileSync(join(dir, file), 'utf8'));
  const rows = ['short', 'long'].map(name => ({ ...tracedRow(), name }));
  assert.throws(() => recordRounds(dir, {}, group => group === 'B'
    ? { status: 0, stdout: rows.map(row => JSON.stringify(row)).join('\n') }
    : { status: 1 }), /round 2/);
  const report = read('report.json');
  assert.deepEqual(read('round-1-B.json'), rows);
  assert.deepEqual(report.samples, rows);
  assert.equal(report.status, 'invalid');
  assert.equal(report.failure.round, 2);
  assert.equal(report.summary, undefined);
});
