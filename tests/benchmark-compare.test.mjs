import assert from 'node:assert/strict';
import test from 'node:test';
import { comparisonPlan, summarizeComparison, validateRun } from '../scripts/benchmark-compare.mjs';

function transfer(plan, group, ackMs) {
  const downloads = ['all', 'download'].includes(plan.mode)
    ? [{ status: 200, headersMs: 2, finishMs: 80 }, { status: 200, headersMs: 1, finishMs: 30 }] : [];
  return {
    mode: plan.mode, group, ackMs, verified: true, mib: plan.mib, inputSha256: 'a'.repeat(64),
    cpuMs: 10, maxRssKiB: 50000, posts: 12, executions: 12, confirmed: 12, lost: 6,
    resumedAt: 1048576, requests: 2, uploadMs: 12, warmUploadMs: 11, interruptedMs: 50, lostReceiptMs: 40,
    downloads, verifiedDownloadBytes: downloads.length * 32 * 1048576,
    verifiedUploadBytes: plan.mode === 'all' ? 4 * 32 * 1048576 : plan.mode === 'concurrent' ? 32 * 1048576 : 0,
    downloadMs: group === 'A' ? 125 : 100, warmDownloadMs: group === 'A' ? 50 : 75,
  };
}

function fixture(plan) {
  let round = 0;
  return plan.delays.flatMap(ack => plan.groups.map(group => {
    const [row] = validateRun(plan, [transfer(plan, group, ack)], ack);
    return { ...row, round: ++round };
  }));
}

test('cold download regression is not offset by warm gains or merged across ACK delays', () => {
  const plan = comparisonPlan('all');
  const samples = fixture(plan);
  const result = summarizeComparison(plan, samples);
  assert.deepEqual(result.alerts.map(a => [a.name, a.metric, a.lossPct]), [
    ['all/0ms', 'downloadMs', 25], ['all/80ms', 'downloadMs', 25],
  ]);
  assert.equal(result.summary['all/0ms'].warmDownloadMs.speedupVsR, 1.5);
  assert.throws(() => summarizeComparison(plan, samples.slice(0, 6)), /Incomplete rounds/);
  samples[6].inputSha256 = 'b'.repeat(64);
  assert.throws(() => summarizeComparison(plan, samples), /Transfer input changed/);
});

test('independent first download crosses Android and desktop in the reviewed order', () => {
  const plan = comparisonPlan('download');
  const samples = fixture(plan);
  assert.deepEqual(plan.groups, ['R', 'A', 'RA', 'AR', 'AR', 'RA', 'A', 'R', 'RA', 'AR', 'R', 'A']);
  assert.equal(summarizeComparison(plan, samples).table.length, 4);
  samples[2].group = 'AR';
  assert.throws(() => summarizeComparison(plan, samples), /Unexpected comparison order/);
});

test('opt-in client stages use only progress times from the same download', () => {
  for (const mode of ['all', 'download']) {
    const plan = comparisonPlan(mode, 4096, 'progress-v1');
    const row = transfer(plan, 'A', 0);
    row.clientDownloads = [
      { responseMs: 3.1, firstBlockMs: 3.3, halfMs: 65, lastBlockMs: 122 },
      { responseMs: 1, firstBlockMs: 1, halfMs: 30, lastBlockMs: 49.9 },
    ];
    const [sample] = validateRun(plan, [structuredClone(row)], 0);
    assert.deepEqual(plan.metrics.filter(key => /^(client|warmClient)/.test(key)).map(key => sample[key]),
      [3.1, 0.2, 61.7, 57, 3, 1, 0, 29, 19.9, 0.1]);
    assert.throws(() => validateRun(comparisonPlan(mode), [row], 0), /Unexpected client/);
    assert.throws(() => validateRun(plan, [transfer(plan, 'A', 0)], 0), /Missing client/);
    for (const patch of [{ responseMs: -1 }, { firstBlockMs: null }, { halfMs: 0.5 },
      { lastBlockMs: 50.01 }, { halfMs: Infinity }]) {
      const invalid = structuredClone(row);
      Object.assign(invalid.clientDownloads[1], patch);
      assert.throws(() => validateRun(plan, [invalid], 0), /series|Out-of-order/);
    }
    row.clientDownloads.pop();
    assert.throws(() => validateRun(plan, [row], 0), /Missing client/);
  }
  assert.throws(() => comparisonPlan('cut', 4096, 'progress-v1'), /Invalid download trace/);
});

test('transfer verification, input size, receipt count, resume position and overlap are mandatory', () => {
  const plan = comparisonPlan('all');
  for (const patch of [{ verified: false }, { mib: 1 }, { ackMs: 80 }, { executions: 10 }, { resumedAt: 0 },
    { downloadMs: null }, { downloads: [] }, { verifiedDownloadBytes: 1 }, { cpuMs: -1 }, { inputSha256: '' }]) {
    assert.throws(() => validateRun(plan, [{ ...transfer(plan, 'A', 0), ...patch }], 0));
  }
  const concurrent = comparisonPlan('concurrent');
  assert.throws(() => validateRun(concurrent, [{ ...transfer(concurrent, 'A', 0), overlap: 2 }], 0), /overlap/);
});

test('cut uses nine measured timings and excludes three warmup frames from the size median', () => {
  const plan = comparisonPlan('cut');
  const row = { ...transfer(plan, 'A', 0), deltas: 12, reconnectMs: 5, reconnectP95Ms: 9,
    reconnectSamplesMs: [2, 3, 9, 8, 1, 4, 5, 6, 7], sizes: { initial: 42, reconnect: 5 },
    sizeSamples: { initial: Array(12).fill(42), reconnect: [90, 90, 90, 1, 2, 3, 4, 5, 6, 7, 8, 9] } };
  assert.equal(validateRun(plan, [row], 0)[0].reconnect, 5);
  row.reconnectSamplesMs.pop();
  assert.throws(() => validateRun(plan, [row], 0), /Incomplete/);
});

test('tail validates both windows in original frame order, including signed residual', () => {
  const plan = comparisonPlan('tail', 8192);
  const rows = plan.names.map((name, i) => ({
    name, total: 5, p95: 5, wire: 3000, bytes: 10, firstFrameMs: 80, initialBytes: 100,
    cpuMs: 3, maxRssKiB: 3000, server: 1, decode: 2, merge: 1, rows: 1, residual: -.0001,
    samples: Array.from({ length: 300 }, (_, j) => ({
      revision: 151 + i * 1000 + j, total: 5, bytes: 10, server: 1, decode: 2, merge: 1, rows: 1,
    })),
  }));
  validateRun(plan, rows);
  rows[1].samples[3].revision++;
  assert.throws(() => validateRun(plan, rows), /reordered/);
  assert.throws(() => validateRun(plan, [rows[0]]), /scenario order/);
});

test('micro timings are batch medians in ms per operation, not summed allocations', () => {
  const plan = comparisonPlan('micro');
  const rows = plan.modes.flatMap(flag => Array.from({ length: flag === '--costs' ? 13 : 5 }, (_, i) => ({
    flag, name: `operation-${i}`, iterations: 20, nsPerOp: [100, 200, 900, 400, 500, 300, 600], bytesPerOp: Array(7).fill(32),
  })));
  const [row] = validateRun(plan, structuredClone(rows));
  assert.equal(row.p50, .0004);
  assert.equal(row.p95, .0009);
  assert.equal(row.allocated, 32);
  assert.throws(() => validateRun(plan, rows.slice(1)), /Missing micro samples/);
});
