import test from 'node:test';
import assert from 'node:assert/strict';
import { desktopVersion } from '../desktop/version.mjs';
import { recoveryEvidence, phoneUploadEvidence } from '../scripts/verify-recovery.mjs';

const now = Date.parse('2026-12-21T05:00:00Z');
const since = now - 600000;
const ago = seconds => new Date(now - seconds * 1000).toISOString();
function report() {
  const host = '192.168.101.1';
  return {
    version: desktopVersion, generatedAt: ago(0),
    startup: { startedAt: ago(120), systemUptimeSeconds: 180, source: 'background' },
    recovery: { state: 'ready', attempts: 1 },
    config: { autoStart: true, easytier: { cidr: host + '/24' } },
    easytier: { owned: true, state: '已连接', connectedPeers: ['test'] },
    gateway: { running: true, mode: 'bundled', listeners: [host], maxConnections: 128,
      obsidian: { listeners: [host], lastCheckpoint: ago(10), lastResponse: ago(10) } }
  };
}

test('a fresh managed gateway and a replication checkpoint satisfy the measured checks', () => {
  assert.deepEqual(recoveryEvidence(report(), since, now).pending, []);
});

test('relaunching a daemon during the same boot and probing CouchDB cannot pass recovery checks', () => {
  const data = report();
  data.startup.systemUptimeSeconds = 900;
  data.startup.source = 'direct';
  data.gateway.obsidian = { listeners: ['192.168.101.1'], lastProbe: { status: 204 }, lastResponse: ago(1) };
  assert.deepEqual(recoveryEvidence(data, since, now).pending,
    ['rebootObserved', 'backgroundStarted', 'replicationCheckpoint']);
});

test('old checkpoints, a wrong listener and disconnected peers remain pending', () => {
  const data = report();
  data.gateway.obsidian = { listeners: ['127.0.0.1'], lastCheckpoint: ago(200) };
  data.easytier.connectedPeers = [];
  assert.deepEqual(recoveryEvidence(data, since, now).pending,
    ['managedTunnel', 'syncListening', 'replicationCheckpoint']);
});

test('a desktop vault transfer cannot confirm a phone checkpoint outside the report window', () => {
  const data = report();
  data.generatedAt = ago(20);
  data.gateway.maxConnections = 32;
  data.noteGuards = [
    { active: true, watching: true, lastTransfer: ago(30), path: 'private-note' },
    { active: false, watching: true, writeError: true },
  ];
  const evidence = recoveryEvidence(data, since, now);
  assert.deepEqual(evidence.pending, ['connectionLimit', 'replicationCheckpoint']);
  assert.deepEqual(evidence.noteGuard, { reported: 2, watching: 1, writeErrors: 0, recentTransfer: true });
  assert.doesNotMatch(JSON.stringify(evidence), /private-note/);
  data.gateway.obsidian.lastCheckpoint = ago(30);
  data.gateway.obsidian.lastResponse = ago(40);
  assert.equal(recoveryEvidence(data, since, now).checks.replicationCheckpoint, false);
});

test('Android share summary and full log use the latest consistent sample once', () => {
  const header = 'Codex LAN 0.5.0-render.54 · Android 15';
  const latest = `${ago(5).replace('.000Z', '.000123456Z')} UPLOAD bytes=1173815 duration_ms=896 bytes_per_second=1310061 retries=0 resumed=true`;
  const slower = `${ago(60)} UPLOAD bytes=5368119 duration_ms=7616 bytes_per_second=704847 retries=1 resumed=false`;
  const text = [header, 'private-note', latest, slower, latest, 'other private data'].join('\r\n');
  assert.deepEqual(phoneUploadEvidence(text, since, now), {
    status: 'measured', stamp: now - 5000, bytes: 1173815, durationMs: 896, bytesPerSecond: 1310061,
    retries: 0, resumed: true, atLeastOneMBps: true,
  });
  assert.equal(phoneUploadEvidence([header, slower].join('\n'), since, now).atLeastOneMBps, false);
  assert.equal(phoneUploadEvidence(text.replace('render.54', 'render.53'), since, now).status, 'unsupportedVersion');
});

test('stale, future, invalid and pre-baseline uploads are not counted as speed evidence', () => {
  const header = 'Codex LAN 0.5.0-render.54 · Android 15';
  const sample = 'UPLOAD bytes=1000000 duration_ms=1000 bytes_per_second=1000000 retries=1 resumed=false';
  const text = [header, `${ago(700)} ${sample}`, `${ago(-1)} ${sample}`, `${ago(600)} ${sample}`,
    `${ago(599)} ${sample}`, `${ago(1)} ${sample.replace('duration_ms=1000', 'duration_ms=50')}`].join('\n');
  assert.equal(phoneUploadEvidence(text, since, now).status, 'noRecentUpload');
});
