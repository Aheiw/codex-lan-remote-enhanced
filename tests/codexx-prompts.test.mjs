import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, rmSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { CodexXPromptStore, parseManagedAgents } from '../server/codexx-prompts.mjs';
import { DesktopBridge } from '../server/desktop-bridge.mjs';
import { createGateway } from '../server/gateway.mjs';

function createTempCodexEnv() {
  const root = mkdtempSync(path.join(tmpdir(), 'codexx-prompts-'));
  const codexHome = path.join(root, 'codex');
  const dbPath = path.join(root, 'codexx.db');
  mkdirSync(codexHome, { recursive: true });
  const db = new DatabaseSync(dbPath);
  db.exec(`
    CREATE TABLE prompts (
      id TEXT PRIMARY KEY,
      title TEXT NOT NULL,
      filename TEXT NOT NULL,
      content TEXT NOT NULL,
      created_at TEXT NOT NULL,
      updated_at TEXT NOT NULL
    );
    CREATE TABLE builtin_prompt_cache (
      id TEXT PRIMARY KEY,
      filename TEXT NOT NULL,
      source_url TEXT NOT NULL,
      content TEXT NOT NULL,
      checked_at TEXT NOT NULL,
      updated_at TEXT NOT NULL
    );
    CREATE TABLE builtin_prompt_overrides (
      template_id TEXT PRIMARY KEY,
      content TEXT NOT NULL,
      created_at TEXT NOT NULL,
      updated_at TEXT NOT NULL
    );
  `);
  const now = '2026-12-07T08:00:00.000Z';
  db.prepare('INSERT INTO prompts (id, title, filename, content, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)')
    .run('provider-1', '猫娘', 'provider-1.md', '说话带喵', now, now);
  db.prepare('INSERT INTO builtin_prompt_cache (id, filename, source_url, content, checked_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)')
    .run('builtin-review', 'code-review.md', 'https://example.com/review.md', '默认代码审查', now, now);
  db.close();
  return { root, codexHome, dbPath };
}

test('CodexXPromptStore lists, activates, preserves unmanaged AGENTS.md text, saves, and disables', async () => {
  const { root, codexHome, dbPath } = createTempCodexEnv();
  try {
    const agentsPath = path.join(codexHome, 'AGENTS.md');
    writeFileSync(agentsPath, '# 用户自定义规则\n永远不要删这个段落。\n', 'utf8');
    const store = new CodexXPromptStore({ codexHome, dbPath });

    const initial = await store.list();
    assert.equal(initial.available, true);
    assert.equal(initial.active.enabled, false);
    assert.equal(initial.active.hasExternal, true);
    assert.equal(initial.saved.length, 1);
    assert.equal(initial.builtin.length, 1);

    const activated = await store.activate({ kind: 'saved', id: 'provider-1' });
    assert.equal(activated.active.enabled, true);
    assert.equal(activated.active.kind, 'saved');
    assert.equal(activated.active.templateId, 'provider-1');
    assert.equal(activated.active.title, '猫娘');
    const fileText = readFileSync(agentsPath, 'utf8');
    assert.match(fileText, /<!-- CODEX-X:TEMPLATE: saved:provider-1 -->/);
    assert.match(fileText, /说话带喵/);
    assert.match(fileText, /永远不要删这个段落/);

    const updated = await store.save({ id: 'provider-1', title: '傲娇猫娘', content: '说话带喵呜' });
    assert.equal(updated.active.title, '傲娇猫娘');
    assert.equal(updated.active.content, '说话带喵呜');
    assert.match(readFileSync(agentsPath, 'utf8'), /说话带喵呜/);

    const overridden = await store.saveBuiltinOverride({ id: 'builtin-review', content: '自定义审查规则' });
    assert.equal(overridden.builtin[0].overridden, true);
    assert.equal(overridden.builtin[0].content, '自定义审查规则');

    const activeBuiltin = await store.activate({ kind: 'builtin', id: 'builtin-review' });
    assert.equal(activeBuiltin.active.kind, 'builtin');
    assert.equal(activeBuiltin.active.content, '自定义审查规则');

    const reset = await store.resetBuiltinOverride({ id: 'builtin-review' });
    assert.equal(reset.builtin[0].overridden, false);
    assert.equal(reset.active.content, '默认代码审查');

    const created = await store.save({ title: '新提示词', content: '测试内容' });
    assert.equal(created.saved.length, 2);

    const disabled = await store.disable();
    assert.equal(disabled.active.enabled, false);
    assert.equal(readFileSync(agentsPath, 'utf8').trim(), '# 用户自定义规则\n永远不要删这个段落。');

    const removed = await store.remove({ id: 'provider-1' });
    assert.equal(removed.saved.length, 1);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('CodexXPromptStore removes AGENTS.md when disabling if no external text remains and protects malformed blocks', async () => {
  const { root, codexHome, dbPath } = createTempCodexEnv();
  try {
    const agentsPath = path.join(codexHome, 'AGENTS.md');
    const store = new CodexXPromptStore({ codexHome, dbPath });
    await store.activate({ kind: 'saved', id: 'provider-1' });
    assert.equal(existsSync(agentsPath), true);
    await store.disable();
    assert.equal(existsSync(agentsPath), false);

    writeFileSync(agentsPath, '<!-- CODEX-X:INSTRUCTIONS:BEGIN -->\n未闭合', 'utf8');
    const malformed = parseManagedAgents(readFileSync(agentsPath, 'utf8'));
    assert.equal(malformed.malformed, true);
    await assert.rejects(() => store.activate({ kind: 'saved', id: 'provider-1' }), { status: 409 });
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('CodexXPromptStore returns available: false when database is missing and DesktopBridge delegates', async () => {
  const root = mkdtempSync(path.join(tmpdir(), 'codexx-missing-'));
  try {
    const store = new CodexXPromptStore({ codexHome: root, dbPath: path.join(root, 'missing.db') });
    const bridge = new DesktopBridge([], {
      clientFactory: () => ({ on() {}, close() {} }),
      promptStore: store,
    });
    const list = await bridge.listPrompts();
    assert.equal(list.available, false);
    assert.deepEqual(list.saved, []);
    bridge.close();
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
