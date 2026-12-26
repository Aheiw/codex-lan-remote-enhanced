import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { runInNewContext } from 'node:vm';
import { GatewayRuntime } from '../desktop/runtime.mjs';

const context = {};
runInNewContext(await readFile(new URL('../desktop/web/chat-status.js', import.meta.url), 'utf8'), context);

test('desktop settings distinguish no chats, ready chats, and live sync retries', () => {
  const describe = context.codexLanChatStatus;
  assert.equal(describe([]), '暂无可连接的桌面聊天');
  assert.equal(describe([{ ready: true, writable: true, liveSyncStatus: 'ready' }]), '实时可控聊天 1 个');
  assert.equal(describe([{
    ready: false, writable: false, liveSyncStatus: 'retrying', liveSyncStage: 'follow', liveSyncAttempts: 3,
  }]), '实时可控聊天 0 个 · 1 个同步未就绪：建立实时订阅 · 第 3 次重试');
  assert.equal(describe([{
    ready: false, writable: false, liveSyncStatus: 'retrying', liveSyncStage: 'bridge', liveSyncAttempts: 2,
  }]), '实时可控聊天 0 个 · 1 个同步未就绪：连接桌面实时桥 · 第 2 次重试');
  assert.equal(describe([{
    ready: false, liveSyncStatus: 'retrying', liveSyncStage: 'snapshot', liveSyncAttempts: 2, liveSyncWaitMs: 8500,
  }]), '实时可控聊天 0 个 · 1 个同步未就绪：等待桌面状态快照 · 已等待 8 秒 · 第 2 次重试');
  assert.equal(describe([{
    ready: false, liveSyncStatus: 'connecting', liveSyncStage: 'follow', liveSyncWaitMs: 8500,
  }]), '实时可控聊天 0 个 · 1 个同步未就绪：建立实时订阅');
  assert.equal(describe([
    { ready: false, liveSyncStatus: 'disconnected' },
    { ready: false, liveSyncStatus: 'disconnected' },
  ]), '实时可控聊天 0 个 · 2 个桌面实时连接已断开，正在重连');
});

test('desktop status refresh ignores an older response that completes last', async () => {
  const pending = [];
  const applied = [];
  const refresh = context.codexLanCreateLatestRefresh(
    () => new Promise(resolve => pending.push(resolve)),
    value => applied.push(value),
  );

  const older = refresh();
  const newer = refresh();
  pending[1]('new status');
  assert.equal(await newer, true);
  pending[0]('old status');
  assert.equal(await older, false);
  assert.deepEqual(applied, ['new status']);
});

test('desktop status refresh ignores an older failure after a newer success', async () => {
  const pending = [];
  const applied = [];
  const refresh = context.codexLanCreateLatestRefresh(
    () => new Promise((resolve, reject) => pending.push({ resolve, reject })),
    value => applied.push(value),
  );

  const older = refresh();
  const newer = refresh();
  pending[1].resolve('new status');
  assert.equal(await newer, true);
  pending[0].reject(Error('stale request failed'));
  assert.equal(await older, false);
  assert.deepEqual(applied, ['new status']);
});

test('desktop device polling reuses rows and keeps keyboard focus on the revoke action', async t => {
  let created = 0;
  class Element {
    constructor(tagName, ownerDocument) {
      created++;
      this.tagName = tagName;
      this.ownerDocument = ownerDocument;
      this.children = [];
      this.parentNode = null;
      this._text = '';
      this.value = '';
      this.checked = false;
      this.disabled = false;
      this.hidden = false;
      this.className = '';
      this.placeholder = '';
      this.dataset = {};
    }
    get childNodes() { return this.children; }
    get firstChild() { return this.children[0] || null; }
    get textContent() { return this._text || this.children.map(child => child.textContent).join(''); }
    set textContent(value) {
      this._text = String(value);
      for (const child of this.children) child.parentNode = null;
      this.children = [];
    }
    append(...nodes) { for (const node of nodes) this.insertBefore(node, null); }
    replaceChildren(...nodes) { this.textContent = ''; this.append(...nodes); }
    insertBefore(node, reference) {
      if (node.parentNode) node.parentNode.removeChild(node);
      const index = reference == null ? this.children.length : this.children.indexOf(reference);
      if (index < 0) throw new Error('reference node is not a child');
      this.children.splice(index, 0, node);
      node.parentNode = this;
      if (reference && node !== reference && this.ownerDocument.activeElement) {
        this.ownerDocument.activeElement = null;
      }
      return node;
    }
    removeChild(node) {
      const index = this.children.indexOf(node);
      if (index < 0) throw new Error('node is not a child');
      if (this.ownerDocument.activeElement && node.contains(this.ownerDocument.activeElement)) {
        this.ownerDocument.activeElement = null;
      }
      this.children.splice(index, 1);
      node.parentNode = null;
      return node;
    }
    remove() { this.parentNode?.removeChild(this); }
    contains(node) {
      return node === this || this.children.some(child => child.contains(node));
    }
    focus() { this.ownerDocument.activeElement = this; }
  }

  const elements = new Map();
  const document = {
    activeElement: null,
    hidden: false,
    createElement(tagName) { return new Element(tagName, this); },
    getElementById(id) {
      if (!elements.has(id)) elements.set(id, new Element('div', this));
      return elements.get(id);
    },
    querySelector(selector) {
      if (selector === 'input[name=network]:checked') return lanMode;
      const match = selector.match(/^input\[name=network\]\[value=(.+)\]$/);
      if (match) return match[1] === 'lan' ? lanMode : easyTierMode;
      return null;
    },
    querySelectorAll() { return []; },
    addEventListener() {},
  };
  const lanMode = new Element('input', document);
  lanMode.value = 'lan';
  lanMode.checked = true;
  const easyTierMode = new Element('input', document);
  easyTierMode.value = 'easytier';

  const status = devices => ({
    version: 'test',
    addresses: [{name:'LAN',address:'127.0.0.1'}, {name:'NatPierce',address:'192.0.2.2'}],
    config: { mode: 'existing', host: '127.0.0.1', port: 9443, profiles: {}, threads: [], easytier: {} },
    gateway: { running: false, devices, listeners: [], chats: [], events: [] },
    easytier: { state: 'stopped', version: 'test' },
    events: Array.from({length: 30}, (_, i) => ({ at: 1000 * i, message: 'event ' + i })),
  });
  const responses = [
    status([{ id: 'phone-1', name: '测试手机', recentlyOnline: true }]),
    status([{ id: 'phone-1', name: '测试手机', recentlyOnline: false }]),
  ];
  responses[0].noteGuards=[{active:true,watching:true,localRoute:true,lastTransfer:new Date().toISOString()}];
  responses[0].gateway.obsidian={listeners:['127.0.0.1'],lastCheckpoint:null};
  let requests = 0;
  let poll;
  const window = {
    codexLanChatStatus: context.codexLanChatStatus,
    codexLanCreateLatestRefresh: context.codexLanCreateLatestRefresh,
  };
  const appContext = {
    document,
    window,
    location: { hash: '', pathname: '/' },
    sessionStorage: { getItem() { return null; }, setItem() {} },
    history: { replaceState() {} },
    fetch: async () => ({ ok: true, json: async () => responses[Math.min(requests++, responses.length - 1)] }),
    setInterval(callback) { poll = callback; },
    Option: class extends Element {
      constructor(text, value) { super('option', document); this.textContent = text; this.value = value; }
    },
    URL,
    confirm() { return false; },
  };

  runInNewContext(await readFile(new URL('../desktop/web/app.js', import.meta.url), 'utf8'), appContext);
  while (requests < 1) await new Promise(resolve => setImmediate(resolve));
  await new Promise(resolve => setImmediate(resolve));
  const container = document.getElementById('devices');
  const sync=document.getElementById('syncStatus');
  assert.match(sync.textContent,/电脑笔记库 · 使用本机数据库 · 最近传输/);
  assert.match(sync.textContent,/尚未收到手机同步检查点/);
  const row = container.children[0];
  const revokeButton = row.children[1];
  revokeButton.focus();

  const before = created;
  poll();
  while (requests < 2) await new Promise(resolve => setImmediate(resolve));
  await new Promise(resolve => setImmediate(resolve));

  assert.equal(container.children[0], row);
  assert.equal(sync.hidden,true);
  assert.equal(row.children[1], revokeButton);
  assert.equal(document.activeElement, revokeButton);
  assert.equal(row.children[0].children[1].textContent, '已授权');
  t.diagnostic(`new nodes on unchanged routes/events: ${created - before}`);
  assert.equal(created - before, 0);

  const changed = status([]);
  changed.addresses[0].name = 'Updated LAN';
  changed.gateway.listeners = ['127.0.0.1'];
  changed.events[29].message = 'updated event';
  responses.push(changed);
  poll();
  await new Promise(resolve => setImmediate(resolve));
  assert.match(document.getElementById('events').firstChild.textContent, /updated event/);
  assert.equal(document.getElementById('routes').firstChild.className, 'listening');
  assert.match(document.getElementById('lanAdapter').children[1].textContent, /Updated LAN/);
});

test('gateway runtime keeps live sync diagnostics in its public chat projection', () => {
  const runtime = Object.create(GatewayRuntime.prototype);
  runtime.identity = { fingerprint: 'test-fingerprint', deviceId: 'test-device' };
  runtime.active = {
    config: { mode: 'existing', host: '192.0.2.1', port: 9443 },
    servers: [],
    bridge: { snapshot: () => [{
      id: 'chat', name: 'Test chat', ready: false, writable: false,
      liveSyncStatus: 'retrying', liveSyncStage: 'snapshot', liveSyncAttempts: 2, liveSyncWaitMs: 5200,
    }] },
    gateway: { listDevices: () => [] },
  };

  assert.deepEqual(runtime.status().chats[0], {
    id: 'chat', name: 'Test chat', ready: false, writable: false,
    liveSyncStatus: 'retrying', liveSyncStage: 'snapshot', liveSyncAttempts: 2, liveSyncWaitMs: 5200,
  });
});
