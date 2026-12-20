import test from 'node:test';
import assert from 'node:assert/strict';
import { desktopVersion } from '../desktop/version.mjs';
import { recoveryEvidence } from '../scripts/verify-recovery.mjs';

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
    gateway: { running: true, mode: 'bundled', listeners: [host],
      obsidian: { listeners: [host], lastCheckpoint: ago(10) } }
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
