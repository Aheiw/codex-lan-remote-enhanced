import assert from 'node:assert/strict';
import { hash } from 'node:crypto';

export const order = ['B', 'A', 'A', 'B', 'B', 'A'];
export const livePlan = {
  endpoint: 'synthetic-gateway-write', names: ['short', 'long'], seedLines: [0, 190],
  segments: 32, intervalMs: 60, drainMs: 550, warmupsPerScenario: 1, repetitions: 3, order,
  injectionTrace: 'timer-v1',
};
const timerPlan = { ...livePlan, publishTrace: 'gateway-timer-v1' };
const framePlan = { ...timerPlan, frameTrace: 'state-write-v1' };
export const gatewayPlan = { ...framePlan, publishTrace: 'gateway-timer-v2' };

export function contentDigest(files) {
  const entries = Object.keys(files).sort().map(name => [name, files[name]]);
  assert.ok(entries.length, 'Empty source manifest');
  return hash('sha256', JSON.stringify(entries), 'hex');
}

export function percentile(values, fraction) {
  assert.ok(values.length && fraction > 0 && fraction <= 1);
  assert.ok([...values].every(Number.isFinite), 'Non-numeric sample');
  return [...values].sort((a, b) => a - b)[Math.ceil(fraction * values.length) - 1];
}

// Use process medians, not a pooled distribution that weights runs by frame count.
export function compareMetrics(name, rows, metrics, { neutral = [], higher = [], signed = [] } = {}) {
  const summary = {}, alerts = [], losses = [];
  const groups = [...new Set(rows.map(row => row.group))];
  assert.ok(groups.includes('A'));
  for (const metric of metrics) {
    const result = summary[metric] = {};
    for (const group of groups) {
      const runs = rows.filter(row => row.group === group);
      assert.equal(runs.length, 3, `Missing samples: ${name}/${group}`);
      const values = runs.map(row => row[metric]);
      assert.ok(values.every(x => Number.isFinite(x) && (signed.includes(metric) || x >= 0)),
        `Invalid metric: ${name}/${group}/${metric}`);
      const median = result[group] = percentile(values, 0.5);
      if ((Math.max(...values) - Math.min(...values)) * 5 > Math.abs(median)) {
        alerts.push({ name, metric, group, reason: 'spread-over-20pct',
          rounds: runs.map(row => row.round), values });
      }
    }
    if (neutral.includes(metric)) continue;
    for (const baseline of groups.filter(group => group !== 'A')) {
      const before = result[baseline], after = result.A;
      const [numerator, denominator] = higher.includes(metric) ? [after, before] : [before, after];
      result[baseline === 'B' ? 'speedup' : `speedupVs${baseline}`] = denominator ? numerator / denominator : null;
      const loss = denominator - numerator;
      if (loss > 0) {
        const detail = { name, metric, baseline, before, after, lossPct: before ? 100 * loss / before : null };
        losses.push(detail);
        const regression = higher.includes(metric) ? after * 10 <= before * 9 : after * 10 >= before * 11;
        if (regression) alerts.push({ ...detail, reason: 'regression-at-least-10pct' });
      }
    }
  }
  return { summary, alerts, losses };
}

export const liveMetrics = ['firstFrameMs', 'first', 'p50', 'p95', 'frames', 'initialBytes', 'wire',
  'cpuMs', 'maxRssKiB', 'heapUsedBytes'];

// A regular timer can fire without writing, or preempt and cancel a fast timer.
// Timer creation order is therefore not necessarily frame order.
export function publishWrites(row, workload) {
  assert.ok(Array.isArray(row.publishes), 'Missing publish trace');
  const writes = [];
  let previous = 0;
  for (const event of row.publishes) {
    const { kind, scheduledMs, delayMs, callbackMs, cancelledMs, writeMs } = event;
    assert.ok(Number.isFinite(scheduledMs) && scheduledMs >= previous, 'Unordered publish schedule');
    previous = scheduledMs;
    assert.ok(Number.isFinite(delayMs) && (kind === 'fast' && delayMs >= 0 && delayMs <= 95 ||
      kind === 'regular' && delayMs === 250 || kind === 'urgent' && delayMs === 0), 'Invalid publish delay');
    if ('immediate' in event) assert.ok(event.immediate === true && kind === 'fast' && delayMs === 0,
      'Invalid immediate publish');
    const { readyMs, idleMs, activeMs } = event;
    if ('readyMs' in event) {
      assert.ok(kind === 'fast' && delayMs > 0 && Number.isFinite(readyMs) &&
        readyMs >= scheduledMs && readyMs <= (cancelledMs ?? callbackMs), 'Invalid publish handoff');
    }
    const observed = 'idleMs' in event || 'activeMs' in event || 'readyMs' in event;
    if (workload) assert.equal(observed, workload.publishTrace === gatewayPlan.publishTrace &&
      (callbackMs !== undefined || readyMs !== undefined), 'Unexpected publish loop trace');
    if (observed) {
      // The two utilization reads are inside the corresponding wall-clock interval.
      assert.ok(Number.isFinite(idleMs) && idleMs >= 0 && Number.isFinite(activeMs) && activeMs >= 0 &&
        idleMs + activeMs <= (readyMs ?? callbackMs) - scheduledMs + 1e-6, 'Invalid publish loop time');
    }
    if (cancelledMs !== undefined) {
      assert.ok(Number.isFinite(cancelledMs) && cancelledMs >= scheduledMs &&
        callbackMs === undefined && writeMs === undefined, 'Invalid publish cancellation');
      continue;
    }
    assert.ok(Number.isFinite(callbackMs) && callbackMs >= scheduledMs, 'Missing or invalid publish callback');
    if (writeMs === undefined) continue;
    assert.ok(Number.isFinite(writeMs) && writeMs >= callbackMs, 'Invalid publish write');
    writes.push(event);
  }
  writes.sort((a, b) => a.callbackMs - b.callbackMs);
  assert.equal(writes.length, row.frames, 'Unmatched publish count');
  let segment = 0, previousWrite = -Infinity;
  for (const { callbackMs, writeMs } of writes) {
    assert.ok(callbackMs >= previousWrite, 'Overlapping publish callbacks');
    const first = segment;
    while (segment < row.waitsMs.length &&
      Math.abs(row.injectedMs[segment] + row.waitsMs[segment] - writeMs) <= 1e-6) {
      assert.ok(row.injectedMs[segment] <= callbackMs, 'Injection after publish callback');
      segment++;
    }
    assert.ok(segment > first, 'Unmatched publish write');
    previousWrite = writeMs;
  }
  assert.equal(segment, row.waitsMs.length, 'Incomplete publish writes');
  return writes;
}

function validateFrames(row, writes) {
  assert.ok(Array.isArray(row.frameTrace) && row.frameTrace.length === writes.length + 1, 'Incomplete frame trace');
  for (const [i, frame] of row.frameTrace.entries()) {
    const { snapshotMs, encodeMs, writeMs, returnedMs, bytes, rawBytes, kind } = frame;
    const start = i ? writes[i - 1].callbackMs : 0;
    assert.ok([snapshotMs, encodeMs, writeMs, returnedMs].every(Number.isFinite) &&
      start <= snapshotMs && snapshotMs <= encodeMs && encodeMs <= writeMs && writeMs <= returnedMs &&
      (!i || i === writes.length || returnedMs <= writes[i].callbackMs), 'Unordered frame trace');
    assert.equal(writeMs, i ? writes[i - 1].writeMs : row.firstFrameMs, 'Unmatched frame write');
    assert.equal(bytes, i ? row.frameBytes[i - 1] : row.initialBytes, 'Unmatched frame bytes');
    assert.ok(Number.isSafeInteger(rawBytes) && rawBytes > 0 && rawBytes <= 8 * 1024 * 1024, 'Invalid raw frame size');
    assert.ok(i ? ['append','prefix','turn'].includes(kind) : kind === 'full', 'Unexpected frame kind');
  }
}

function frameMetrics(row) {
  const [initial, ...updates] = row.frameTrace;
  return {
    requestMs: initial.snapshotMs, snapshotMs: initial.encodeMs - initial.snapshotMs,
    encodeMs: initial.writeMs - initial.encodeMs, writeCallMs: initial.returnedMs - initial.writeMs,
    updateSnapshotMs: percentile(updates.map(f => f.encodeMs - f.snapshotMs), .5),
    updateEncodeMs: percentile(updates.map(f => f.writeMs - f.encodeMs), .5),
    updateRawBytes: updates.reduce((sum, frame) => sum + frame.rawBytes, 0),
    bytesPerFrame: row.wire / row.frames,
  };
}

export function validateLive(row, workload = livePlan) {
  const { segments, intervalMs, warmupsPerScenario } = livePlan;
  assert.equal(row.warmups, warmupsPerScenario, 'Unexpected warmup count');
  assert.ok(Array.isArray(row.waitsMs) && row.waitsMs.length === segments, 'Incomplete waits');
  assert.ok(Array.isArray(row.injectedMs) && row.injectedMs.length === segments, 'Incomplete injection times');
  assert.ok(Array.isArray(row.frameBytes) && row.frameBytes.length === row.frames && row.frames > 0 &&
    row.frameBytes.every(n => Number.isSafeInteger(n) && n > 4), 'Incomplete update frames');
  assert.ok([...row.waitsMs, ...row.injectedMs, ...liveMetrics.map(k => row[k])]
    .every(x => Number.isFinite(x) && x >= 0), 'Invalid live metric');
  assert.ok(row.injectedMs.every((t, i, times) => !i || t >= times[i - 1]), 'Unordered injection');
  if (workload.publishTrace === undefined) assert.ok(!('publishes' in row), 'Unexpected publish trace');
  if (workload.frameTrace === undefined) assert.ok(!('frameTrace' in row), 'Unexpected frame trace');
  if (workload.injectionTrace === undefined) {
    const { injectionTrace, ...originalPlan } = livePlan;
    assert.deepEqual(workload, originalPlan, 'Unexpected original live plan');
    assert.ok(!('timerStartedMs' in row || 'timerResumedMs' in row), 'Unexpected injection trace');
  } else {
    const expected = workload.publishTrace === undefined ? livePlan
      : workload.frameTrace === undefined ? timerPlan
      : workload.publishTrace === framePlan.publishTrace ? framePlan : gatewayPlan;
    assert.deepEqual(workload, expected, 'Unexpected traced live plan');
    if (workload.publishTrace) {
      const writes = publishWrites(row, workload);
      if (workload.frameTrace) validateFrames(row, writes);
    }
    const { timerStartedMs: started, timerResumedMs: resumed, injectedMs } = row;
    // Segment zero has no timer. Each wait is bounded by the two adjacent injections.
    assert.ok([started, resumed].every(a => Array.isArray(a) && a.length === segments - 1 &&
      [...a].every(Number.isFinite)), 'Incomplete timer trace');
    assert.ok(started.every((t, i) => injectedMs[i] <= t && t <= resumed[i] && resumed[i] <= injectedMs[i + 1]),
      'Unordered timer trace');
  }
  assert.equal(row.wire, row.frameBytes.reduce((sum, n) => sum + n, 0), 'Incorrect byte total');
  assert.ok(Number.isSafeInteger(row.initialBytes) && row.initialBytes > 4 && row.maxRssKiB > 0 && row.heapUsedBytes > 0);
  assert.equal(row.first, row.waitsMs[0], 'First segment mismatch');
  assert.equal(row.p50, percentile(row.waitsMs, .5), 'P50 mismatch');
  assert.equal(row.p95, percentile(row.waitsMs, .95), 'P95 mismatch');
  return Math.max(...row.injectedMs.map((t, i) => Math.abs(t - i * intervalMs)));
}

export function injectionAlert(row, workload = livePlan) {
  const driftMs = validateLive(row, workload);
  const { name, group, round, injectedMs, timerStartedMs, timerResumedMs } = row;
  const limit = livePlan.intervalMs * .2;
  if (driftMs <= limit) return;
  const alert = { name, group, round, reason: 'injection-drift', driftMs };
  if (!timerStartedMs) return alert; // Original schema 2 reports have only injection timestamps.
  const counts = { early: 0, beforeWait: 0, onResume: 0, preparation: 0 };
  for (const [i, t] of injectedMs.entries()) {
    const target = i * livePlan.intervalMs;
    if (t - target < -limit) counts.early++;
    if (t - target <= limit) continue;
    // Attribute a late injection to the first observation beyond the threshold, not a cause.
    if (i && timerStartedMs[i - 1] - target > limit) counts.beforeWait++;
    else if (i && timerResumedMs[i - 1] - target > limit) counts.onResume++;
    else counts.preparation++;
  }
  return { ...alert, counts };
}

export function summarize(samples, workload = livePlan) {
  const { names } = livePlan;
  const summary = {}, alerts = [], losses = [];
  assert.equal(samples.length, order.length * names.length, 'Incomplete benchmark');
  for (const [index, row] of samples.entries()) {
    const round = Math.floor(index / names.length) + 1;
    assert.ok(row.round === round && row.group === order[round - 1] && row.name === names[index % names.length],
      `Unexpected order: sample ${index + 1}`);
    const alert = injectionAlert(row, workload);
    if (alert) alerts.push(alert);
  }
  for (const name of names) {
    const rows = samples.filter(row => row.name === name);
    const metrics = [...liveMetrics];
    if (workload.frameTrace) metrics.push(...Object.keys(frameMetrics(rows[0])));
    const result = compareMetrics(name, workload.frameTrace ? rows.map(row => ({ ...row, ...frameMetrics(row) })) : rows,
      metrics, { neutral: ['frames', 'bytesPerFrame'] });
    summary[name] = result.summary;
    alerts.push(...result.alerts);
    losses.push(...result.losses);
  }
  return { summary, alerts, losses };
}
