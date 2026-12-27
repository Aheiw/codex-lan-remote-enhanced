// Pass a reviewed Git ref for B/A, or --control <reviewed worktree SHA-256> for A/A.
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { hash } from 'node:crypto';
import { lstatSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { release } from 'node:os';
import { join, relative, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { contentDigest, gatewayPlan, livePlan, order, publishWrites, summarize, validateLive } from './benchmark-stats.mjs';
export { summarize };

const root = resolve(import.meta.dirname, '..');
const git = (...args) => execFileSync('git', args, {
  cwd: root, windowsHide: true, env: { ...process.env, GIT_NO_LAZY_FETCH: '1', GIT_NO_REPLACE_OBJECTS: '1' },
});

export function resolveBaseline(ref) {
  const message = 'Expected a trusted local Git tag or commit, not HEAD or a branch';
  assert.ok(typeof ref === 'string' && /^[a-zA-Z0-9][a-zA-Z0-9._/-]*$/.test(ref) &&
    !ref.includes('..') && !/(^|\/)(?:\w*_)?HEAD$/i.test(ref) && !/^refs\/(?!tags\/)/.test(ref), message);
  if (/^[0-9a-f]{7,40}$/i.test(ref)) {
    // Do not let a branch with a hex-looking name win Git's DWIM lookup.
    const oid = git('rev-parse', `--disambiguate=${ref.toLowerCase()}`).toString().trim();
    assert.match(oid, /^[0-9a-f]{40}$/, 'Missing or ambiguous commit');
    assert.equal(git('cat-file', '-t', oid).toString().trim(), 'commit', message);
    return oid;
  }
  const tag = ref.startsWith('refs/tags/') ? ref : `refs/tags/${ref}`;
  return git('rev-parse', '--verify', '--end-of-options', `${tag}^{commit}`).toString().trim();
}

function save(dir, file, bytes) {
  writeFileSync(join(dir, file), bytes, { flag: 'wx' });
  return hash('sha256', bytes, 'hex');
}

function snapshot(dir, commit) {
  mkdirSync(join(dir, 'server'), { recursive: true });
  const list = commit ? git('ls-tree', '-r', '-z', commit, '--', 'server/')
    : git('ls-files', '-z', '--cached', '--others', '--exclude-standard', '--', 'server/');
  const files = {};
  if (!commit) assert.ok(lstatSync(join(root, 'server')).isDirectory());
  for (const entry of list.toString().split('\0').filter(name => name.endsWith('.mjs')).sort()) {
    if (commit) assert.match(entry, /^100(?:644|755) blob [a-f0-9]{40}\tserver\//);
    const file = commit ? entry.slice(entry.indexOf('\t') + 1) : entry;
    assert.match(file, /^server\/[a-zA-Z0-9_-]+\.mjs$/);
    const path = join(root, file);
    if (!commit) {
      const stat = lstatSync(path, { throwIfNoEntry: false });
      if (!stat) continue; // Tracked deletions are absent from the actual worktree.
      assert.ok(stat.isFile(), `Expected a regular module: ${file}`);
    }
    files[file] = save(dir, file, commit ? git('cat-file', 'blob', `${commit}:${file}`) : readFileSync(path));
  }
  for (const module of ['gateway', 'desktop-bridge', 'modern-desktop']) {
    assert.ok(files[`server/${module}.mjs`], `Missing benchmark module: ${module}`);
  }
  return { files, sha256: contentDigest(files) };
}

// Derive the timeline after sampling. A single update can deliver several successive segments.
export function tailEvidence(row, workload = livePlan) {
  validateLive(row, workload);
  const { name, group, round, injectedMs, waitsMs, timerResumedMs } = row;
  const ranked = waitsMs.map((_, i) => i).sort((a, b) => waitsMs[a] - waitsMs[b]);
  const index = ranked[Math.ceil(ranked.length * .95) - 1];
  const writes = [];
  let previousWriteMs = null, frame;
  for (const [i, wait] of waitsMs.entries()) {
    const at = injectedMs[i] + wait;
    // Subtraction and addition of relative times can differ by a few ulps.
    const last = writes.at(-1);
    if (last === undefined || at - last > 1e-6) writes.push(at);
    else assert.ok(last - at <= 1e-6, 'Reordered update writes');
    if (i === index) {
      previousWriteMs = writes.at(-2) ?? null;
      frame = writes.length - 1;
    }
  }
  assert.equal(writes.length, row.frames, 'Cannot match update writes to frames');
  const target = index * workload.intervalMs;
  const publish = workload.publishTrace && publishWrites(row)[frame];
  return {
    name, group, round, segment: index + 1, waitMs: waitsMs[index],
    over100Ms: waitsMs.filter(ms => ms > 100).length,
    previousWriteMs, injectedMs: injectedMs[index], writeMs: injectedMs[index] + waitsMs[index],
    injectionDriftMs: injectedMs[index] - target,
    resumeDriftMs: index && timerResumedMs ? timerResumedMs[index - 1] - target : null,
    ...(publish && { publish: {
      ...publish, dueMs: publish.scheduledMs + publish.delayMs,
      callbackDriftMs: publish.callbackMs - (publish.scheduledMs + publish.delayMs),
      callbackToWriteMs: publish.writeMs - publish.callbackMs,
    } }),
  };
}

export function recordRounds(dir, metadata, run) {
  if (metadata.control) {
    const { A, B } = metadata.sources;
    assert.equal(metadata.control.kind, 'same-worktree');
    assert.deepEqual(B, A, 'Control snapshots differ');
    assert.equal(A.sha256, metadata.control.expectedSha256, 'Unexpected control snapshot');
    assert.equal(contentDigest(A.files), A.sha256, 'Incorrect control digest');
  }
  const samples = [];
  const report = { schemaVersion: 2, createdAt: new Date().toISOString(), ...metadata, workload: gatewayPlan, samples };
  const json = (file, value) => save(dir, file, JSON.stringify(value, null, 2) + '\n');
  json('plan.json', report);
  let failure;
  try {
    for (const [i, group] of order.entries()) {
      const round = i + 1;
      failure = { group, round, phase: 'process' };
      const result = run(group);
      failure.exitCode = result.status;
      failure.errorCode = result.error?.code;
      failure.signal = result.signal;
      if (result.error) throw result.error;
      if (result.status !== 0) throw new Error(`Live process failed: round ${round}, ${group} (exit ${result.status})`);
      failure.phase = 'samples';
      const rows = result.stdout.trim().split(/\r?\n/).map(line => JSON.parse(line));
      const batch = rows.map(row => ({ ...row, group, round }));
      json(`round-${round}-${group}.json`, batch);
      assert.deepEqual(rows.map(row => row.name), livePlan.names, 'Incomplete or misordered live scenarios');
      for (const row of batch) validateLive(row, gatewayPlan);
      samples.push(...batch);
    }
    failure = { phase: 'summary' };
    const result = summarize(samples, gatewayPlan);
    const tails = samples.map(row => tailEvidence(row, gatewayPlan));
    Object.assign(report, result, { tails, status: result.alerts.length ? 'review' : 'complete' });
  } catch (error) {
    json('report.json', { ...report, status: 'invalid', failure });
    throw error;
  }
  json('report.json', report);
  return report;
}

function record(args) {
  const [ref, digest] = args;
  const control = ref === '--control';
  assert.equal(args.length, control ? 2 : 1,
    'Usage: node scripts/benchmark-record.mjs <trusted local Git ref> | --control <worktree SHA-256>');
  if (control) assert.match(digest, /^[a-f0-9]{64}$/i, 'Expected reviewed worktree SHA-256');
  const baseline = control ? null : resolveBaseline(ref);
  const head = git('rev-parse', '--verify', 'HEAD').toString().trim();
  const parent = join(root, '.local', 'performance');
  mkdirSync(parent, { recursive: true });
  const dir = mkdtempSync(join(parent, control ? 'control-' : 'live-'));
  console.error(`Performance evidence: ${relative(root, dir)}`);
  const driver = 'benchmark-live.mjs';
  const harness = {};
  for (const file of [driver, 'benchmark-stats.mjs', 'benchmark-record.mjs']) {
    harness[file] = save(dir, file, readFileSync(join(import.meta.dirname, file)));
  }
  const sources = {
    B: { ...(control ? { worktreeHead: head } : { ref, commit: baseline }), ...snapshot(join(dir, 'B'), baseline) },
    A: { worktreeHead: head, ...snapshot(join(dir, 'A')) },
    harness, harnessSha256: contentDigest(harness),
  };
  const tools = { node: process.version, nodeSha256: hash('sha256', readFileSync(process.execPath), 'hex'),
    v8: process.versions.v8, zlib: process.versions.zlib,
    git: git('--version').toString().trim(), platform: process.platform, osRelease: release(), arch: process.arch };
  const env = { ...process.env };
  for (const key of Object.keys(env)) if (['NODE_OPTIONS', 'NODE_PATH'].includes(key.toUpperCase())) delete env[key];
  const metadata = { sources, tools };
  if (control) metadata.control = { kind: 'same-worktree', expectedSha256: digest.toLowerCase() };
  const report = recordRounds(dir, metadata, group => spawnSync(process.execPath, [driver, group, '--samples'],
    { cwd: dir, env, encoding: 'utf8', windowsHide: true, timeout: 30000, stdio: ['ignore', 'pipe', 'inherit'] }));
  console.log(JSON.stringify({ report: relative(root, join(dir, 'report.json')), status: report.status,
    control: report.control, summary: report.summary, alerts: report.alerts, losses: report.losses }));
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  assert.equal(process.versions.node.split('.')[0], '24', 'Use Node 24 for performance comparisons');
  record(process.argv.slice(2));
}
