// PowerShell resolves the local toolchain. Keep the schedule, validation and evidence together.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { hash } from 'node:crypto';
import { cpSync, lstatSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { delimiter, dirname, join, relative, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { compareMetrics, contentDigest, injectionAlert, liveMetrics, livePlan, order, percentile, validateLive } from './benchmark-stats.mjs';

const root = resolve(import.meta.dirname, '..');
const resources = ['cpuMs', 'maxRssKiB'];
const downloadMetrics = ['downloadMs', 'warmDownloadMs', 'headersMs', 'finishMs', 'warmHeadersMs', 'warmFinishMs'];
const clientStages = ['Response', 'FirstBlock', 'ToHalf', 'ToEnd', 'Close'];
const clientMetrics = ['client', 'warmClient'].flatMap(prefix => clientStages.map(stage => `${prefix}${stage}Ms`));
const transfers = {
  all: ['confirmed', 'requests', 'uploadMs', 'warmUploadMs', 'lostReceiptMs', 'interruptedMs', ...downloadMetrics],
  download: downloadMetrics,
  concurrent: ['overlap', 'startMs', 'interruptMs', 'approveMs', 'uploadMs'],
  cut: ['deltas', 'reconnectMs', 'reconnectP95Ms', 'initial', 'reconnect'],
  recovery: ['threadsMs', 'sessionMs', 'fullMs', 'deltaMs', 'threadsP95Ms', 'sessionP95Ms', 'fullP95Ms',
    'deltaP95Ms', 'discoveryMs', 'threads', 'session', 'full', 'delta'],
};

export function comparisonPlan(mode, prefixMin = 4096, downloadTrace) {
  if (downloadTrace !== undefined) {
    assert.ok(downloadTrace === 'progress-v1' && (mode === 'all' || mode === 'download'), 'Invalid download trace');
  }
  if (Object.hasOwn(transfers, mode)) {
    let groups = ['R', 'A', 'A', 'R', 'R', 'A'];
    if (mode === 'recovery') groups = ['A', 'A', 'A'];
    if (mode === 'concurrent') groups = order;
    // Android first, server second. R and A alone denote matching pairs.
    if (mode === 'download') groups = ['R', 'A', 'RA', 'AR', 'AR', 'RA', 'A', 'R', 'RA', 'AR', 'R', 'A'];
    const repeated = ['cut', 'recovery'].includes(mode);
    return { mode, groups, driver: 'benchmark-transfer.mjs', delays: mode === 'all' ? [0, 80] : [0],
      mib: repeated ? 1 : 32, warmups: repeated ? 3 : 0, iterations: repeated ? 9 : 1,
      ...(downloadTrace && { downloadTrace }),
      metrics: [...transfers[mode], ...(downloadTrace ? clientMetrics : []), ...resources] };
  }
  if (mode === 'live') return { mode, groups: order, driver: 'benchmark-live.mjs', desktop: livePlan,
    names: livePlan.names, javaWarmups: 10, javaRuns: 15, metrics: [...liveMetrics, 'javaMs', 'javaP95Ms', 'allocated'] };
  if (mode === 'micro') return { mode, groups: order, batches: 7, warmups: 4,
    modes: ['--costs', '--rows', '--rows-steady'] };
  assert.ok(['sync', 'tail'].includes(mode) && [4096, 8192].includes(prefixMin));
  return { mode, groups: ['R', 'B', 'A', 'B', 'A', 'R', 'A', 'R', 'B'], driver: 'benchmark-pipeline.mjs',
    names: mode === 'tail' ? ['early', 'warm'] : ['single', 'history', 'rich', 'plans', 'long', 'mixed', 'multi'],
    prefixMin, seed: 1, warmups: mode === 'tail' ? [150, 1150] : [150], window: 300,
    metrics: ['total', 'p95', 'server', 'decode', 'merge', 'rows', 'bytes', 'wire', 'firstFrameMs', 'initialBytes',
      ...resources, ...(mode === 'tail' ? ['residual'] : [])] };
}

function fieldsFor(plan, name) {
  return plan.metrics ?? (name.includes('/history bytes/') ? ['plainBytes', 'sealedBytes'] : ['p50', 'p95', 'allocated']);
}

function series(values, count) {
  assert.ok(Array.isArray(values) && values.length === count &&
    [...values].every(n => Number.isFinite(n) && n >= 0), 'Incomplete or invalid series');
  return values;
}

function validateClientDownloads(plan, row) {
  if (plan.downloadTrace === undefined) {
    assert.equal(row.clientDownloads, undefined, 'Unexpected client download trace');
    return;
  }
  assert.equal(plan.downloadTrace, 'progress-v1');
  assert.ok(Array.isArray(row.clientDownloads) && row.clientDownloads.length === 2, 'Missing client download trace');
  for (const [i, trace] of row.clientDownloads.entries()) {
    const total = i ? row.warmDownloadMs : row.downloadMs;
    const times = series([0, trace.responseMs, trace.firstBlockMs, trace.halfMs, trace.lastBlockMs, total], 6);
    const prefix = i ? 'warmClient' : 'client';
    for (const [index, stage] of clientStages.entries()) {
      const duration = times[index + 1] - times[index];
      assert.ok(duration >= 0, 'Out-of-order client download trace');
      row[`${prefix}${stage}Ms`] = Number(duration.toFixed(2));
    }
  }
}

export function validateRun(plan, rows, ackMs) {
  const { mode } = plan;
  if (plan.delays) {
    assert.equal(rows.length, 1);
    const [row] = rows;
    assert.ok(row.verified === true && row.mode === mode && row.mib === plan.mib && row.ackMs === ackMs,
      'Unexpected transfer workload');
    assert.match(row.inputSha256, /^[0-9a-f]{64}$/);
    const downloads = mode === 'all' || mode === 'download' ? 2 : 0;
    const uploads = mode === 'all' ? 4 : mode === 'concurrent' ? 1 : 0;
    assert.equal(row.verifiedUploadBytes, uploads * row.mib * 1048576);
    assert.equal(row.verifiedDownloadBytes, downloads * row.mib * 1048576);
    assert.equal(row.downloads.length, downloads);
    for (const [i, sample] of row.downloads.entries()) {
      assert.ok(sample.status === 200 && sample.finishMs >= sample.headersMs, 'Incomplete download response');
      row[i ? 'warmHeadersMs' : 'headersMs'] = sample.headersMs;
      row[i ? 'warmFinishMs' : 'finishMs'] = sample.finishMs;
    }
    validateClientDownloads(plan, row);
    if (mode === 'all') {
      assert.ok(row.posts === 12 && row.executions === 12 && row.lost === 6 && row.resumedAt === 1048576);
    }
    if (mode === 'concurrent') assert.equal(row.overlap, 3, 'Commands did not overlap the upload');
    if (mode === 'cut' || mode === 'recovery') {
      const keys = mode === 'cut' ? ['reconnect'] : ['threads', 'session', 'full', 'delta'];
      for (const key of keys) {
        const times = series(row[`${key}SamplesMs`], plan.iterations);
        assert.equal(row[`${key}Ms`], percentile(times, .5));
        assert.equal(row[`${key}P95Ms`], percentile(times, .95));
      }
      for (const key of mode === 'cut' ? ['initial', 'reconnect'] : keys) {
        const sizes = series(row.sizeSamples[key], ['session', 'full'].includes(key) ? 13 : 12);
        assert.equal(row.sizes[key], percentile(sizes.slice(plan.warmups), .5));
        row[key] = row.sizes[key];
      }
    }
    row.name = `${mode}/${ackMs}ms`;
  } else if (mode === 'micro') {
    for (const flag of plan.modes) {
      const batch = rows.filter(row => row.flag === flag);
      assert.equal(batch.length, flag === '--costs' ? 13 : 5, 'Missing micro samples');
      for (const row of batch) {
        if (!row.name.startsWith('history bytes/')) {
          assert.ok(Number.isSafeInteger(row.iterations) && row.iterations > 0);
          const times = series(row.nsPerOp, plan.batches);
          row.p50 = percentile(times, .5) / 1e6;
          row.p95 = percentile(times, .95) / 1e6;
          row.allocated = percentile(series(row.bytesPerOp, plan.batches), .5);
        }
        row.name = `${flag.slice(2)}/${row.name}`;
      }
    }
    assert.equal(new Set(rows.map(row => row.name)).size, rows.length, 'Duplicate micro sample');
  } else {
    assert.deepEqual(rows.map(row => row.name), plan.names, 'Unexpected scenario order');
    for (const row of rows) {
      if (mode === 'live') {
        row.driftMs = validateLive(row, plan.desktop);
        const costs = series(row.javaNs, plan.javaRuns);
        assert.equal(row.javaMs, percentile(costs, .5) / 1e6);
        assert.equal(row.allocated, percentile(series(row.allocatedBytes, plan.javaRuns), .5));
        row.javaP95Ms = percentile(costs, .95) / 1e6;
      } else {
        assert.equal(row.samples.length, plan.window);
        const first = row.name === 'warm' ? 1151 : 151;
        for (const [i, sample] of row.samples.entries()) {
          assert.equal(sample.revision, first + i, 'Missing or reordered pipeline frame');
          series([sample.total, sample.server, sample.decode, sample.merge, sample.rows, sample.bytes], 6);
        }
        const times = row.samples.map(sample => sample.total);
        assert.equal(row.total, percentile(times, .5));
        assert.equal(row.p95, percentile(times, .95));
        assert.equal(row.wire, row.samples.reduce((sum, sample) => sum + sample.bytes, 0));
      }
    }
  }
  for (const row of rows) {
    for (const key of fieldsFor(plan, row.name)) {
      assert.ok(Number.isFinite(row[key]) && (key === 'residual' || row[key] >= 0), `Invalid ${key}`);
    }
  }
  return rows;
}

export function summarizeComparison(plan, samples) {
  const summary = {}, alerts = [], losses = [], table = [];
  const rounds = (plan.delays ?? [null]).flatMap(ack => plan.groups.map(group => ({ ack, group })));
  assert.deepEqual([...new Set(samples.map(row => row.round))], rounds.map((_, i) => i + 1), 'Incomplete rounds');
  const seen = new Map();
  for (const [index, { group, ack }] of rounds.entries()) {
    const rows = samples.filter(row => row.round === index + 1);
    assert.ok(rows.every(row => row.group === group && (row.ackMs ?? null) === ack), 'Unexpected comparison order');
    const layout = rows.map(row => [row.name, row.iterations, row.inputSha256]);
    if (seen.has(ack)) assert.deepEqual(layout, seen.get(ack), 'Workload drift');
    else seen.set(ack, layout);
    if (plan.delays) assert.equal(rows[0].inputSha256, samples[0].inputSha256, 'Transfer input changed');
  }
  for (const name of new Set(samples.map(row => row.name))) {
    const rows = samples.filter(row => row.name === name);
    const fields = fieldsFor(plan, name);
    const result = compareMetrics(name, rows, fields, {
      neutral: ['frames', 'residual', 'plainBytes'], higher: ['confirmed', 'deltas', 'overlap'], signed: ['residual'],
    });
    summary[name] = result.summary;
    losses.push(...result.losses);
    alerts.push(...result.alerts);
    if (plan.mode === 'live') {
      for (const row of rows) {
        const alert = injectionAlert(row, plan.desktop);
        if (alert) alerts.push(alert);
      }
    }
    for (const group of new Set(plan.groups)) {
      const columns = plan.metrics ?? ['p50', 'p95', 'allocated', 'plainBytes', 'sealedBytes'];
      const values = Object.fromEntries(columns.map(key => [key, result.summary[key]?.[group] ?? null]));
      table.push({ scenario: name, ackMs: rows[0].ackMs, group, ...values });
    }
  }
  return { summary, alerts, losses, table };
}

const digest = path => hash('sha256', readFileSync(path), 'hex');
function manifest(dir, extension) {
  const files = {};
  function visit(sub) {
    const folder = join(dir, sub);
    assert.ok(lstatSync(folder).isDirectory(), 'Expected a regular input directory');
    for (const entry of readdirSync(folder, { withFileTypes: true })) {
      const file = sub ? `${sub}/${entry.name}` : entry.name;
      assert.ok(!entry.isSymbolicLink(), 'Linked benchmark inputs are not supported');
      if (entry.isDirectory()) visit(file);
      else if (entry.isFile() && file.endsWith(extension)) files[file] = digest(join(dir, file));
    }
  }
  visit('');
  return { sha256: contentDigest(files), files };
}

function compare([mode, prefix, before, current, release, source, jdkBin, jsonJar, androidJar, psVersion, downloadTrace]) {
  assert.equal(process.versions.node.split('.')[0], '24', 'Use a trusted Node 24 plugin runtime');
  const plan = comparisonPlan(mode, Number(prefix), downloadTrace);
  const entry = plan.delays ? 'TransferBenchmark' : 'SyncBenchmark';
  const javaFile = `tests/android/${entry}.java`;
  const classes = dir => realpathSync(join(dir, 'app/intermediates/javac/debug/compileDebugJavaWithJavac/classes'));
  const old = classes(before), next = classes(current);
  assert.notEqual(relative(old, next), '', 'Use separate build roots');
  const server = { R: release, B: source, A: root };
  const parent = join(root, '.local', 'performance');
  mkdirSync(parent, { recursive: true });
  const dir = mkdtempSync(join(parent, `${mode}-`)), bench = join(dir, 'bench');
  const write = (name, value) => writeFileSync(join(dir, name), JSON.stringify(value, null, 2) + '\n', { flag: 'wx' });
  const report = { schemaVersion: 2, createdAt: new Date().toISOString(), workload: plan, samples: [] };
  const env = { ...process.env, CODEX_BENCH_RAW: '1', CODEX_LAN_TEST_KEYTOOL: join(jdkBin, 'keytool.exe') };
  for (const key of Object.keys(env)) {
    if (/^(JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|_JAVA_OPTIONS|NODE_OPTIONS)$/i.test(key)) delete env[key];
  }
  const exec = (exe, args) => execFileSync(exe, args, { cwd: root, env, encoding: 'utf8', windowsHide: true,
    stdio: ['ignore', 'pipe', 'inherit'], maxBuffer: 8 * 1024 * 1024, timeout: 180000 }).trim();
  const java = join(jdkBin, 'java.exe'), javac = join(jdkBin, 'javac.exe');
  const cp = (...dirs) => [...dirs, jsonJar, androidJar].join(delimiter);
  const inputs = () => {
    const drivers = ['scripts/benchmark-compare.ps1', 'scripts/benchmark-compare.mjs', 'scripts/benchmark-stats.mjs', javaFile];
    if (plan.driver) drivers.push(`scripts/${plan.driver}`);
    const harness = Object.fromEntries(drivers.map(file => [file, digest(join(root, file))]));
    const servers = {};
    if (plan.driver) for (const group of new Set(plan.groups.map(group => group.at(-1)))) {
      servers[group] = manifest(join(server[group], 'server'), '.mjs');
    }
    return { harness, harnessSha256: contentDigest(harness), servers, classes: {
      A: manifest(next, '.class'), ...(mode === 'recovery' ? {} : { before: manifest(old, '.class') }) },
      jsonJar: digest(jsonJar), androidJar: digest(androidJar) };
  };
  let failure = { phase: 'inputs' };
  try {
    report.sources = inputs();
    report.tools = { node: process.version, v8: process.versions.v8, zlib: process.versions.zlib,
      arch: process.arch, platform: process.platform, powershell: psVersion, java: exec(java, ['--version']).split(/\r?\n/)[0],
      javac: exec(javac, ['--version']), nodeSha256: digest(process.execPath),
      javaOptions: mode === 'live' || plan.delays ? ['-Xms8m', '-Xmx64m', '-XX:+UseSerialGC'] : ['-Xmx256m'] };
    assert.match(report.tools.javac, /^javac 17(?:\.|$)/);
    assert.match(report.tools.java, /\b17(?:\.|\s|$)/);
    failure = { phase: 'compile' };
    // javac may only be allowed to write to the process temp directory. Run the archived classes.
    const tempRoot = realpathSync(tmpdir());
    const output = mkdtempSync(join(tempRoot, 'codex-lan-javac-'));
    try {
      exec(javac, ['-encoding', 'UTF-8', '-cp', cp(next), '-d', output, join(root, javaFile)]);
      report.benchmarkClasses = manifest(output, '.class');
      cpSync(output, bench, { recursive: true, force: false, errorOnExist: true });
      assert.deepEqual(manifest(bench, '.class'), report.benchmarkClasses, 'Benchmark class copy mismatch');
    } finally {
      assert.equal(realpathSync(output), output);
      assert.equal(dirname(output), tempRoot);
      rmSync(output, { recursive: true, force: true });
    }
    write('plan.json', report);
    const parse = output => output.split(/\r?\n/).map(line => JSON.parse(line));
    let round = 0;
    for (const ack of plan.delays ?? [null]) {
      for (const group of plan.groups) {
        failure = { phase: 'sample', round: ++round, group, ackMs: ack };
        const classpath = cp(bench, group[0] === 'A' ? next : old);
        const desktop = server[group.at(-1)];
        let rows;
        if (mode === 'micro') {
          rows = plan.modes.flatMap(flag => parse(exec(java, ['-Xmx256m', '-Dcodex.benchmark.json=true', '-cp',
            classpath, 'dev.codexlan.remote.SyncBenchmark', flag])).map(row => ({ ...row, flag })));
        } else {
          const args = mode === 'live' ? [desktop, classpath] : plan.delays ? [classpath, desktop, String(ack), String(plan.mib), mode]
            : [classpath, desktop, prefix, ...(mode === 'tail' ? ['--tail'] : [])];
          if (plan.downloadTrace) args.push(plan.downloadTrace);
          rows = parse(exec(process.execPath, [join(import.meta.dirname, plan.driver), ...args]));
        }
        write(`round-${round}-${group}.json`, rows);
        for (const row of validateRun(plan, rows, ack)) report.samples.push({ ...row, group, round });
      }
    }
    failure = { phase: 'identity' };
    assert.deepEqual(inputs(), report.sources, 'Inputs changed during benchmark');
    assert.deepEqual(manifest(bench, '.class'), report.benchmarkClasses, 'Benchmark classes changed');
    failure = { phase: 'summary' };
    Object.assign(report, summarizeComparison(plan, report.samples));
    report.status = report.alerts.length ? 'review' : 'complete';
  } catch (error) {
    write('report.json', { ...report, status: 'invalid', failure: { ...failure, exitCode: error.status, code: error.code } });
    console.error(`Invalid comparison: ${relative(root, dir)}`);
    throw error;
  }
  write('report.json', report);
  console.log(JSON.stringify({ report: relative(root, join(dir, 'report.json')), status: report.status,
    alerts: report.alerts.length, losses: report.losses.length, table: report.table }));
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) compare(process.argv.slice(2));
