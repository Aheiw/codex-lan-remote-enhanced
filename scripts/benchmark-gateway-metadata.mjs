import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir, writeFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { performance } from 'node:perf_hooks';
import { buildNetworkPathSnapshot, createNetworkPathProvider, networkPathSnapshot } from '../desktop/manager.mjs';
import { sameConnectionAddresses, sameNetworkPath } from '../server/gateway.mjs';

const root = resolve(import.meta.dirname, '..');
const output = process.argv[2] ? resolve(process.argv[2]) : join(root, '.local', 'performance', 'gateway-metadata-cost-20261227');
const iterations = Number(process.env.METADATA_BENCH_ITERATIONS || 1_000_000);
const rounds = Number(process.env.METADATA_BENCH_ROUNDS || 5);
const warmups = 20_000;
assert.ok(Number.isSafeInteger(iterations) && iterations > 0);
assert.ok(Number.isSafeInteger(rounds) && rounds > 0);

const sourcePaths = Array.from({ length: 8 }, (_, index) => ({
  route: index % 3 === 0 ? '直连' : '中继',
  transport: index % 2 ? 'udp' : 'tcp',
  latencyMs: index + 4,
  lossRate: index / 10,
}));
const status = { paths: sourcePaths };
const runtime = { active: { config: { mode: 'bundled' } } };
let statusCalls = 0;
const easytier = { pathRevision: 0, status: () => { statusCalls++; return status; } };
const legacyProvider = () => {
  const paths = Array.isArray(easytier.status?.().paths) ? easytier.status().paths : [];
  const direct = paths.filter(row => row?.route === '直连');
  const relay = paths.filter(row => row?.route === '中继');
  const route = direct.length && relay.length ? 'mixed' : direct.length ? 'direct' : relay.length ? 'relay' : 'unknown';
  return {
    mode: runtime.active?.config?.mode === 'bundled' ? 'easytier' : 'lan',
    route,
    label: route === 'direct' ? '直连' : route === 'relay' ? '中转' : route === 'mixed' ? '直连/中转候选' : '路径确认中',
    paths: paths.slice(0, 8).map(row => ({
      route: row?.route || '未知',
      transport: row?.transport || '',
      latencyMs: Number.isFinite(row?.latencyMs) ? row.latencyMs : null,
      lossRate: Number.isFinite(row?.lossRate) ? row.lossRate : null,
    })),
    updatedAt: new Date().toISOString(),
  };
};

function digest(value) {
  return createHash('sha256').update(JSON.stringify(value)).digest('hex');
}

function semanticDigest(value) {
  return digest(JSON.parse(JSON.stringify(value, (key, next) => key === 'updatedAt' ? undefined : next)));
}

function measure(name, fn, digestValue = semanticDigest) {
  for (let i = 0; i < warmups; i++) fn();
  const samples = [];
  let checksum = '';
  for (let round = 0; round < rounds; round++) {
    const start = performance.now();
    let value;
    for (let i = 0; i < iterations; i++) value = fn();
    const elapsedMs = performance.now() - start;
    checksum = digestValue(value);
    samples.push(elapsedMs);
  }
  return {
    name,
    iterations,
    rounds,
    warmups,
    samplesMs: samples,
    medianMs: [...samples].sort((a, b) => a - b)[Math.floor(samples.length / 2)],
    checksum,
  };
}

const legacy = measure('provider-legacy-double-status', legacyProvider);
const legacyCalls = statusCalls;
statusCalls = 0;
const optimized = measure('provider-single-status', () => networkPathSnapshot(runtime, easytier));
const optimizedCalls = statusCalls;
statusCalls = 0;
const cachedProvider = createNetworkPathProvider(runtime, easytier);
const cached = measure('provider-stable-revision', cachedProvider);
const cachedCalls = statusCalls;
statusCalls = 0;
const fastPath = cachedProvider(null);
const fast = measure('provider-stable-fast-metadata', () => cachedProvider(fastPath));
const fastCalls = statusCalls;
assert.equal(cachedProvider(fastPath), fastPath);
statusCalls = 0;
const construction = measure('snapshot-construction', () => buildNetworkPathSnapshot('bundled', status));
const constructionCalls = statusCalls;

const addressLeft = { primary: 'https://10.0.0.1:9443', lan: 'https://192.168.1.2:9443', overlay: 'https://10.90.0.1:9443' };
const addressRight = { ...addressLeft };
const networkLeft = buildNetworkPathSnapshot('bundled', status);
const networkRight = buildNetworkPathSnapshot('bundled', status);
const sharedLeft = cachedProvider(), sharedRight = cachedProvider();
assert.notEqual(sharedLeft, sharedRight);
assert.equal(sharedLeft.paths, sharedRight.paths);
const sharedRowsRight = { ...sharedRight, paths: Object.freeze([...sharedRight.paths]) };
const addressCompare = measure('connection-address-semantic-compare', () => sameConnectionAddresses(addressLeft, addressRight), value => digest(value));
const networkCompare = measure('network-path-semantic-compare', () => sameNetworkPath(networkLeft, networkRight), value => digest(value));
const sharedCompare = measure('network-path-shared-compare', () => sameNetworkPath(sharedLeft, sharedRight), value => digest(value));
const sharedRowsCompare = measure('network-path-shared-rows-compare', () => sameNetworkPath(sharedLeft, sharedRowsRight), value => digest(value));
assert.equal(legacy.checksum, optimized.checksum);
assert.equal(cached.checksum, optimized.checksum);
assert.equal(fast.checksum, optimized.checksum);
assert.equal(optimizedCalls, warmups + iterations * rounds);
assert.equal(cachedCalls, 1);
assert.equal(fastCalls, 0);
assert.equal(optimized.checksum, construction.checksum);
assert.equal(addressCompare.checksum, digest(true));
assert.equal(networkCompare.checksum, digest(true));
assert.equal(sharedCompare.checksum, networkCompare.checksum);
assert.equal(sharedRowsCompare.checksum, networkCompare.checksum);

const report = {
  schema: 1,
  createdAt: new Date().toISOString(),
  node: process.version,
  iterations,
  rounds,
  warmups,
  source: {
    legacy: 'desktop/manager.mjs networkPath body before single status read',
    optimized: 'desktop/manager.mjs networkPathSnapshot',
    cached: 'desktop/manager.mjs createNetworkPathProvider with a stable mode and path revision',
    fast: 'desktop/manager.mjs same warm provider with the previous fast snapshot and unchanged addresses',
    comparator: 'server/gateway.mjs exported production comparators',
  },
  statusCalls: { legacy: legacyCalls, optimized: optimizedCalls, cached: cachedCalls, fast: fastCalls, construction: constructionCalls },
  measurements: { legacy, optimized, cached, fast, construction, addressCompare, networkCompare, sharedCompare, sharedRowsCompare },
  notes: [
    'The gateway still calls the provider on every comparison. Cached reads reuse rows; fast reads can reuse the whole snapshot.',
    'Ordinary reads refresh updatedAt. sameNetworkPath ignores it.',
  ],
};
await mkdir(output, { recursive: true });
await writeFile(join(output, 'report.json'), JSON.stringify(report, null, 2) + '\n');
console.log(JSON.stringify({
  report: join(output, 'report.json'),
  statusCalls: report.statusCalls,
  mediansMs: Object.fromEntries(Object.entries(report.measurements).map(([key, value]) => [key, value.medianMs])),
}));
