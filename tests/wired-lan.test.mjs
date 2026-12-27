import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { ConfigStore, validateConfig } from '../desktop/config.mjs';
import { watchWiredLan, wiredCandidates } from '../desktop/wired-lan.mjs';
import { startOptionalListeners } from '../desktop/listeners.mjs';
import { GatewayRuntime } from '../desktop/runtime.mjs';
import { startLiveSync } from '../desktop/live-sync.mjs';

const old = '192.168.1.2', moved = '192.168.1.7', primary = '10.50.0.1';
const id = n => `${n}`.repeat(8) + '-1234-4567-89ab-123456789abc';
const wired = (address, other = {}) => ({ name: 'Ethernet', adapterId: id(1), networkId: id(2), address, prefix: 24, ...other });
const local = ({ name, address, prefix }) => ({ name, address, cidr: `${address}/${prefix}` });
const trust = wiredCandidates([wired(old)], [local(wired(old))])[0].trust;
const base = {
  mode: 'bundled', port: 9443, host: primary, lanHost: old, allowSelectedChats: true,
  easytier: { name: 'test', cidr: `${primary}/24`, peers: ['tcp://example.invalid:11010'] },
};

test('wired trust accepts DHCP and a renamed adapter but not another network, prefix or adapter', () => {
  const candidate = row => wiredCandidates([row], [local(row)])[0]?.trust;
  assert.equal(candidate(wired(moved, { name: 'Renamed' })), trust);
  for (const row of [wired(moved, { adapterId: id(3) }), wired(moved, { networkId: id(3) }),
    wired(moved, { prefix: 25 }), wired('192.168.2.7'), wired('192.168.1.0'), wired('192.168.1.255'),
    wired(moved, { networkId: id(1) }), wired(moved, { adapterId: '' }), wired('203.0.113.2'),
    wired(moved, { prefix: 12 }), wired('0.0.0.0')]) assert.notEqual(candidate(row), trust);
});

test('absent, stale and conflicting Windows snapshots never select a fallback interface', () => {
  const rows = [wired(moved)];
  for (const list of [[], [local(wired(old))], [local(wired(moved, { name: 'Wi-Fi' }))],
    [local(wired(moved, { prefix: 25 }))], [local(wired(moved)), local(wired(moved, { name: 'virtual' }))],
    [local(wired(moved)), local(wired('192.168.2.9', { prefix: 16 }))],
    [local(wired(moved)), local(wired(old))]]) assert.deepEqual(wiredCandidates(rows, list), []);
  assert.deepEqual(wiredCandidates([], rows.map(local)), []);
});

test('legacy settings do not enroll a network and ordinary saves cannot silently renew trust', async t => {
  const root = await mkdtemp(join(tmpdir(), 'wired-config-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  let snapshots = 0, rows = [wired(old)];
  const store = new ConfigStore(root, { readWired: async () => { snapshots++; return rows; }, list: () => rows.map(local) });
  assert.equal((await store.save(base)).followWiredLan, false);
  assert.equal(snapshots, 0);
  const visible = await store.save({ ...base, followWiredLan: true, wiredLanTrust: 'f'.repeat(64) });
  assert.equal(visible.followWiredLan, true);
  assert.equal(visible.lanNoPair, false);
  assert.equal(visible.wiredLanTrust, undefined);
  assert.equal(validateConfig(await store.load(), { allowOfflineLan: true }).wiredLanTrust, trust);
  rows = [wired(old, { networkId: id(3) })];
  await store.save({ ...visible, name: 'Edited' });
  await store.save(base);
  assert.equal(snapshots, 1);
  assert.equal((await store.load()).wiredLanTrust, trust);
  await assert.rejects(store.save({ ...base, lanHost: moved }), /请确认/);
  await assert.rejects(store.save({ ...base, followWiredLan: 'yes' }), /设置无效/);
  await store.save({ ...base, followWiredLan: false });
  assert.equal((await store.load()).wiredLanTrust, undefined);
  rows = [];
  await assert.rejects(store.save({ ...base, followWiredLan: true }), /物理以太网/);
  assert.equal((await store.load()).followWiredLan, false);
  for (const lanHost of ['', primary, '10.0.2.1']) {
    await assert.rejects(store.save({ ...base, followWiredLan: true, lanHost, natHost: '10.0.2.1' }), /独立/);
  }
});

class Listener extends EventEmitter {
  listen(port, host, ready) { this.host = host; this.port = port; if (ready) this.once('listening', ready); }
  address() { return this.listening ? { address: this.host } : null; }
  ready() { this.listening = true; this.emit('listening'); }
  closeAllConnections() { this.dropped = true; }
  close(done) { this.listening = false; this.emit('close'); done?.(); }
}

function fixture(t, overrides = {}, extra = []) {
  const config = Object.freeze({ ...base, followWiredLan: true, wiredLanTrust: trust, lanNoPair: true, ...overrides });
  const servers = [], updates = [], sync = [], directHosts = [], connectionAddresses = { primary: `https://${primary}:9443` };
  const main = new Listener(); main.listen(9443, primary); main.ready();
  const active = { config, servers: [main], directHosts, connectionAddresses,
    bridge: { snapshot: () => [], close() {} },
    gateway: { server: main, createListener(options) { const listener = Object.assign(new Listener(), options); servers.push(listener); return listener; },
      listDevices: () => [], publishNetworkPath() { updates.push(connectionAddresses.lan); } },
    sync: { refresh() { sync.push(active.lanHost?.address().address); }, close() {} },
  };
  const runtime = new GatewayRuntime('unused'); runtime.active = active;
  let callback, localRows = [local(wired(old))], watching = false;
  active.stopOptional = startOptionalListeners(active, {
    list: () => [...localRows, ...extra], watch(report) {
      callback = report; watching = true;
      return { refresh: async () => {}, close() { watching = false; } };
    },
  });
  t.after(() => runtime.stop());
  return { active, runtime, servers, updates, sync, directHosts, connectionAddresses, main, watching: () => watching,
    notify(...rows) { localRows = rows.map(local); callback(rows); } };
}

test('a DHCP change only moves the LAN listener, discovery, gateway state and LiveSync after binding', async t => {
  const f = fixture(t, { overlayNoPair: true });
  assert.equal(f.runtime.status().lanAddress, null);
  f.notify(wired(old));
  assert.deepEqual(f.directHosts, [primary]);
  f.servers[0].ready();
  assert.deepEqual(f.directHosts, [old, primary]);
  f.notify(wired(old));
  assert.equal(f.servers.length, 1);
  f.notify(wired(moved));
  assert.equal(f.servers[0].dropped, true);
  assert.equal(f.connectionAddresses.lan, undefined);
  assert.deepEqual(f.directHosts, [primary]);
  assert.deepEqual(f.runtime.status().listeners, [primary]);
  f.servers[1].ready();
  assert.equal(f.active.config.lanHost, old);
  assert.equal(f.runtime.status().lanAddress, `https://${moved}:9443`);
  assert.deepEqual(f.directHosts, [moved, primary]);
  assert.deepEqual(f.updates, [`https://${old}:9443`, undefined, `https://${moved}:9443`]);
  assert.deepEqual(f.sync.slice(-3), [old, undefined, moved]);
  assert.equal(f.main.listening, true);
  assert.equal(f.main.dropped, undefined);
  assert.ok(!JSON.stringify(f.runtime.status()).includes(trust));
});

test('cable loss and a different private network close LAN; only the trusted network restores it', t => {
  const f = fixture(t);
  f.notify(wired(old)); f.servers[0].ready();
  f.notify(wired(old, { networkId: id(3) }));
  assert.equal(f.servers[0].listening, false);
  assert.deepEqual(f.directHosts, []);
  f.notify(wired(moved), wired(old));
  f.notify(wired(old, { adapterId: id(4) }));
  assert.equal(f.servers.length, 1);
  f.notify(wired(moved)); f.servers[1].ready();
  f.notify();
  assert.equal(f.servers[1].listening, false);
  assert.equal(f.runtime.status().lanAddress, null);
  f.notify(wired(old)); f.servers[2].ready();
  assert.deepEqual(f.directHosts, [old]);
});

test('busy port retries, stale callbacks cannot replace a new binding or outlive manual stop', async t => {
  const f = fixture(t);
  f.notify(wired(old));
  f.servers[0].emit('error', Error('EADDRINUSE'));
  assert.deepEqual(f.updates, []);
  f.notify(wired(old)); f.notify(wired(moved));
  f.servers[2].ready(); f.servers[1].ready(); f.servers[0].emit('error', Error('late'));
  assert.equal(f.servers[1].listening, false);
  assert.deepEqual(f.directHosts, [moved]);
  f.notify(wired(old));
  await f.runtime.stop();
  assert.equal(f.watching(), false);
  f.servers[3].ready(); f.notify(wired(moved));
  assert.equal(f.servers.length, 4);
  assert.equal(f.servers[3].listening, false);
  assert.deepEqual(f.directHosts, []);
});

test('manual addresses need no Windows helper, and missing trust or a reserved host never falls back', t => {
  const manual = fixture(t, { followWiredLan: false });
  assert.equal(manual.watching(), false);
  manual.servers[0].ready();
  assert.deepEqual(manual.directHosts, [old]);
  for (const override of [{ wiredLanTrust: undefined }, { natHost: moved }]) {
    const f = fixture(t, override);
    f.notify(wired(moved));
    assert.equal(f.servers.length, 0);
    assert.deepEqual(f.directHosts, []);
  }
});

test('all three routes stay independent and direct admission rechecks the exact LAN listener', async t => {
  const natHost = '10.88.0.1';
  const f = fixture(t, { overlayNoPair: true, natHost }, [local(wired(natHost, { name: 'natpierce' }))]);
  assert.deepEqual(f.directHosts, [primary]);
  f.servers[0].ready();
  f.notify(wired(old)); f.servers[1].ready();
  assert.deepEqual(f.directHosts, [old, primary, natHost]);
  assert.equal(f.servers[0].confirmDirect, undefined);
  assert.equal(await f.servers[1].confirmDirect(), true);
  const pending = f.servers[1].confirmDirect();
  f.notify(wired(moved)); f.servers[2].ready();
  assert.equal(await pending, false);
  assert.deepEqual(f.directHosts, [moved, primary, natHost]);
  assert.equal(f.servers[0].listening, true);
  f.notify();
  assert.deepEqual(f.directHosts, [primary, natHost]);
});

test('LiveSync removes a lost LAN route immediately and a retiring listener cannot close its replacement', t => {
  const f = fixture(t);
  const servers = [];
  f.active.sync = startLiveSync(f.active, {}, () => {
    const listener = new Listener(); servers.push(listener); return listener;
  });
  const hosts = () => f.active.sync.status().listeners;
  servers[0].ready();
  f.notify(wired(old)); f.servers[0].ready();
  assert.deepEqual(hosts(), [primary]);
  servers[1].ready();
  assert.equal(servers[1].port, 15984);
  assert.deepEqual(hosts(), [primary, old]);
  f.notify();
  assert.equal(servers[1].dropped, true);
  f.notify(wired(old)); f.servers[1].ready(); servers[2].ready();
  servers[1].emit('error', Error('late'));
  assert.deepEqual(hosts(), [primary, old]);
  f.notify(wired(moved)); f.servers[2].ready(); servers[3].ready();
  assert.deepEqual(hosts(), [primary, moved]);
  assert.equal(servers[0].dropped, undefined);
});

test('one Windows helper handles repeated snapshots, drops failed trust and ignores late output', async t => {
  const child = Object.assign(new EventEmitter(), { stdin: new PassThrough(), stdout: new PassThrough(), exitCode: null });
  let starts = 0, stopped = 0;
  child.kill = () => { stopped++; };
  const reports = [];
  const watcher = watchWiredLan(rows => reports.push(rows), { spawnChild: () => { starts++; return child; } });
  t.after(watcher.close);
  const first = watcher.refresh();
  assert.equal(first, watcher.refresh());
  child.stdout.write(`${JSON.stringify([wired(old)])}\n`);
  assert.deepEqual(await first, [wired(old)]);
  const malformed = watcher.refresh();
  child.stdout.write('not JSON\n');
  assert.deepEqual(await malformed, []);
  const interrupted = watcher.refresh();
  child.emit('error', Error('lost'));
  assert.deepEqual(await interrupted, []);
  child.stdout.write(`${JSON.stringify([wired(moved)])}\n`);
  watcher.close();
  assert.equal(starts, 1);
  assert.equal(stopped, 1);
  assert.deepEqual(reports, [[wired(old)], [], []]);
});
