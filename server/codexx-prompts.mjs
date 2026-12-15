import { access, mkdir, readFile, rename, unlink, writeFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { resolveCodexHome } from './token-stats.mjs';

const BEGIN_MARKER = '<!-- CODEX-X:INSTRUCTIONS:BEGIN -->';
const END_MARKER = '<!-- CODEX-X:INSTRUCTIONS:END -->';
const TEMPLATE_RE = /^<!--\s*CODEX-X:TEMPLATE:\s*(saved|builtin):([^\s>]+)\s*-->\r?\n?/;
const MAX_CONTENT_CHARS = 200_000;

export function resolveCodexxDb(override) {
  return override || process.env.CODEXX_DB_PATH || path.join(homedir(), '.codexx', 'codexx.db');
}

function fail(status, message) {
  return Object.assign(new Error(message), { status });
}

function normalizeNewlines(value) {
  return String(value ?? '').replace(/\r\n/g, '\n');
}

function countOccurrences(haystack, needle) {
  let count = 0;
  let idx = 0;
  while ((idx = haystack.indexOf(needle, idx)) !== -1) {
    count++;
    idx += needle.length;
  }
  return count;
}

export function parseManagedAgents(rawText) {
  const text = normalizeNewlines(rawText);
  const beginCount = countOccurrences(text, BEGIN_MARKER);
  const endCount = countOccurrences(text, END_MARKER);
  if (beginCount === 0 && endCount === 0) {
    return {
      managed: false,
      malformed: false,
      kind: '',
      templateId: '',
      content: '',
      externalContent: text.trim(),
      beginIndex: -1,
      endIndex: -1,
    };
  }
  const beginIndex = text.indexOf(BEGIN_MARKER);
  const endIndex = text.indexOf(END_MARKER);
  if (beginCount !== 1 || endCount !== 1 || beginIndex === -1 || endIndex < beginIndex) {
    return {
      managed: false,
      malformed: true,
      kind: '',
      templateId: '',
      content: '',
      externalContent: '',
      beginIndex: -1,
      endIndex: -1,
      error: 'AGENTS.md 中的 Codex-X 受管区块标记不完整或重复，请先在电脑修复',
    };
  }

  const innerRaw = text.slice(beginIndex + BEGIN_MARKER.length, endIndex).replace(/^\n+|\n+$/g, '');
  let kind = 'custom';
  let templateId = '';
  let content = innerRaw;
  const match = TEMPLATE_RE.exec(innerRaw);
  if (match) {
    kind = match[1];
    templateId = match[2];
    content = innerRaw.slice(match[0].length).replace(/^\n+|\n+$/g, '');
  }
  const before = text.slice(0, beginIndex).trim();
  const after = text.slice(endIndex + END_MARKER.length).trim();
  const externalContent = [before, after].filter(Boolean).join('\n\n');
  return {
    managed: true,
    malformed: false,
    kind,
    templateId,
    content,
    externalContent,
    beginIndex,
    endIndex,
  };
}

function buildManagedBlock(kind, id, content) {
  const cleanContent = normalizeNewlines(content).trim();
  return [
    BEGIN_MARKER,
    `<!-- CODEX-X:TEMPLATE: ${kind}:${id} -->`,
    cleanContent,
    END_MARKER,
  ].join('\n');
}

function validateId(id, label = '提示词编号') {
  const value = String(id || '').trim();
  if (!value || value.length > 160 || /[\r\n<>]/.test(value)) {
    throw fail(400, `${label}无效`);
  }
  return value;
}

function validateTitle(title) {
  const value = String(title || '').trim();
  if (!value || value.length > 80) {
    throw fail(400, '请输入 1 到 80 个字符的提示词名称');
  }
  return value;
}

function validateContent(content) {
  if (typeof content !== 'string') throw fail(400, '请输入提示词内容');
  const trimmed = normalizeNewlines(content).trim();
  if (!trimmed || trimmed.length > MAX_CONTENT_CHARS) {
    throw fail(400, `提示词内容不能为空，且不超过 ${MAX_CONTENT_CHARS} 字符`);
  }
  return trimmed;
}

export class CodexXPromptStore {
  constructor({ codexHome, dbPath } = {}) {
    this.codexHome = codexHome;
    this.dbPath = dbPath;
  }

  home() {
    return resolveCodexHome(this.codexHome);
  }

  agentsPath() {
    return path.join(this.home(), 'AGENTS.md');
  }

  databasePath() {
    return resolveCodexxDb(this.dbPath);
  }

  async readAgentsFile() {
    try {
      const raw = await readFile(this.agentsPath(), 'utf8');
      return { exists: true, raw, parsed: parseManagedAgents(raw) };
    } catch (error) {
      if (error.code === 'ENOENT') {
        return { exists: false, raw: '', parsed: parseManagedAgents('') };
      }
      throw error;
    }
  }

  async writeAgentsAtomic(nextText) {
    const target = this.agentsPath();
    await mkdir(path.dirname(target), { recursive: true });
    const temp = `${target}.${process.pid}.${Date.now()}.tmp`;
    await writeFile(temp, nextText, 'utf8');
    await rename(temp, target);
  }

  async withDb(fn, { readOnly = true } = {}) {
    const dbFile = this.databasePath();
    try {
      await access(dbFile);
    } catch {
      return null;
    }
    const db = new DatabaseSync(dbFile, { readOnly });
    try {
      db.exec('PRAGMA busy_timeout = 3000;');
      return fn(db);
    } finally {
      db.close();
    }
  }

  readCatalogFromDb(db) {
    const savedRows = db.prepare(
      `SELECT id, title, filename, content, created_at, updated_at
       FROM prompts
       ORDER BY CASE WHEN id LIKE 'external-%' THEN 1 ELSE 0 END, updated_at DESC, created_at DESC`
    ).all();

    const builtinRows = db.prepare(
      `SELECT c.id, c.filename, c.content AS base_content,
              o.content AS override_content,
              COALESCE(o.updated_at, c.updated_at) AS updated_at
       FROM builtin_prompt_cache c
       LEFT JOIN builtin_prompt_overrides o ON o.template_id = c.id
       ORDER BY c.id ASC`
    ).all();

    const saved = savedRows.map(row => ({
      id: String(row.id),
      title: String(row.title || row.filename || row.id),
      filename: String(row.filename || ''),
      content: String(row.content || ''),
      updatedAt: String(row.updated_at || row.created_at || ''),
    }));

    const builtin = builtinRows.map(row => {
      const hasOverride = typeof row.override_content === 'string';
      return {
        id: String(row.id),
        title: String(row.filename || row.id).replace(/\.md$/i, ''),
        filename: String(row.filename || ''),
        content: hasOverride ? row.override_content : String(row.base_content || ''),
        overridden: hasOverride,
        updatedAt: String(row.updated_at || ''),
      };
    });

    return { saved, builtin };
  }

  async list() {
    const { parsed } = await this.readAgentsFile();
    const dbData = await this.withDb(db => this.readCatalogFromDb(db), { readOnly: true });
    if (!dbData) {
      return {
        available: false,
        reason: '未检测到 Codex-X 提示词数据库',
        active: this.describeActive(parsed, [], []),
        saved: [],
        builtin: [],
      };
    }
    return {
      available: true,
      active: this.describeActive(parsed, dbData.saved, dbData.builtin),
      saved: dbData.saved,
      builtin: dbData.builtin,
    };
  }

  describeActive(parsed, saved, builtin) {
    let title = '';
    if (parsed.managed) {
      if (parsed.kind === 'saved') {
        title = saved.find(item => item.id === parsed.templateId)?.title || parsed.templateId;
      } else if (parsed.kind === 'builtin') {
        title = builtin.find(item => item.id === parsed.templateId)?.title || parsed.templateId;
      } else {
        title = '自定义受管指令';
      }
    }
    return {
      enabled: parsed.managed,
      malformed: parsed.malformed,
      error: parsed.error || '',
      kind: parsed.kind,
      templateId: parsed.templateId,
      title,
      content: parsed.managed ? parsed.content : '',
      hasExternal: !!parsed.externalContent,
    };
  }

  async writeManagedBlock(kind, id, content) {
    const { raw, parsed } = await this.readAgentsFile();
    if (parsed.malformed) throw fail(409, parsed.error);
    const block = buildManagedBlock(kind, id, content);
    let next;
    if (parsed.managed) {
      const normalized = normalizeNewlines(raw);
      next = `${normalized.slice(0, parsed.beginIndex)}${block}${normalized.slice(parsed.endIndex + END_MARKER.length)}`;
    } else if (parsed.externalContent) {
      next = `${block}\n\n${normalizeNewlines(raw).trim()}\n`;
    } else {
      next = `${block}\n`;
    }
    await this.writeAgentsAtomic(next);
  }

  async removeManagedBlock() {
    const { exists, raw, parsed } = await this.readAgentsFile();
    if (!exists) return;
    if (parsed.malformed) throw fail(409, parsed.error);
    if (!parsed.managed) return;
    const normalized = normalizeNewlines(raw);
    const before = normalized.slice(0, parsed.beginIndex).trimEnd();
    const after = normalized.slice(parsed.endIndex + END_MARKER.length).trimStart();
    const combined = [before, after].filter(Boolean).join('\n\n').trim();
    if (!combined) {
      await unlink(this.agentsPath()).catch(err => {
        if (err.code !== 'ENOENT') throw err;
      });
      return;
    }
    await this.writeAgentsAtomic(`${combined}\n`);
  }

  async activate({ kind, id } = {}) {
    if (!['saved', 'builtin'].includes(kind)) throw fail(400, '不支持的提示词类型');
    const cleanId = validateId(id);
    const content = await this.withDb(db => {
      if (kind === 'saved') {
        const row = db.prepare('SELECT content FROM prompts WHERE id = ?').get(cleanId);
        if (!row) throw fail(404, '提示词不存在');
        return String(row.content || '');
      }
      const base = db.prepare('SELECT content FROM builtin_prompt_cache WHERE id = ?').get(cleanId);
      if (!base) throw fail(404, '内置模板不存在');
      const override = db.prepare('SELECT content FROM builtin_prompt_overrides WHERE template_id = ?').get(cleanId);
      return String(override ? override.content : base.content || '');
    }, { readOnly: true });
    if (content === null) throw fail(404, '未检测到 Codex-X 提示词数据库');
    await this.writeManagedBlock(kind, cleanId, content);
    return this.list();
  }

  async disable() {
    await this.removeManagedBlock();
    return this.list();
  }

  async save({ id, title, content } = {}) {
    const cleanTitle = validateTitle(title);
    const cleanContent = validateContent(content);
    const nowIso = new Date().toISOString();
    const cleanId = id ? validateId(id) : `provider-${Date.now()}`;
    const updated = await this.withDb(db => {
      if (id) {
        const result = db.prepare(
          'UPDATE prompts SET title = ?, content = ?, updated_at = ? WHERE id = ?'
        ).run(cleanTitle, cleanContent, nowIso, cleanId);
        if (!result.changes) throw fail(404, '提示词不存在');
      } else {
        const existing = db.prepare('SELECT 1 FROM prompts WHERE id = ?').get(cleanId);
        const finalId = existing ? `provider-${Date.now()}-${Math.floor(Math.random() * 1000)}` : cleanId;
        db.prepare(
          'INSERT INTO prompts (id, title, filename, content, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)'
        ).run(finalId, cleanTitle, `${finalId}.md`, cleanContent, nowIso, nowIso);
        return finalId;
      }
      return cleanId;
    }, { readOnly: false });
    if (updated === null) throw fail(404, '未检测到 Codex-X 提示词数据库');

    const { parsed } = await this.readAgentsFile();
    if (parsed.managed && parsed.kind === 'saved' && parsed.templateId === updated) {
      await this.writeManagedBlock('saved', updated, cleanContent);
    }
    return this.list();
  }

  async remove({ id } = {}) {
    const cleanId = validateId(id);
    const changes = await this.withDb(db => {
      const result = db.prepare('DELETE FROM prompts WHERE id = ?').run(cleanId);
      return result.changes;
    }, { readOnly: false });
    if (changes === null) throw fail(404, '未检测到 Codex-X 提示词数据库');
    if (!changes) throw fail(404, '提示词不存在');

    const { parsed } = await this.readAgentsFile();
    if (parsed.managed && parsed.kind === 'saved' && parsed.templateId === cleanId) {
      await this.removeManagedBlock();
    }
    return this.list();
  }

  async saveBuiltinOverride({ id, content } = {}) {
    const cleanId = validateId(id, '模板编号');
    const cleanContent = validateContent(content);
    const nowIso = new Date().toISOString();
    const result = await this.withDb(db => {
      const exists = db.prepare('SELECT 1 FROM builtin_prompt_cache WHERE id = ?').get(cleanId);
      if (!exists) throw fail(404, '内置模板不存在');
      db.prepare(
        `INSERT INTO builtin_prompt_overrides (template_id, content, created_at, updated_at)
         VALUES (?, ?, ?, ?)
         ON CONFLICT(template_id) DO UPDATE SET content = excluded.content, updated_at = excluded.updated_at`
      ).run(cleanId, cleanContent, nowIso, nowIso);
      return true;
    }, { readOnly: false });
    if (result === null) throw fail(404, '未检测到 Codex-X 提示词数据库');

    const { parsed } = await this.readAgentsFile();
    if (parsed.managed && parsed.kind === 'builtin' && parsed.templateId === cleanId) {
      await this.writeManagedBlock('builtin', cleanId, cleanContent);
    }
    return this.list();
  }

  async resetBuiltinOverride({ id } = {}) {
    const cleanId = validateId(id, '模板编号');
    const baseContent = await this.withDb(db => {
      const base = db.prepare('SELECT content FROM builtin_prompt_cache WHERE id = ?').get(cleanId);
      if (!base) throw fail(404, '内置模板不存在');
      db.prepare('DELETE FROM builtin_prompt_overrides WHERE template_id = ?').run(cleanId);
      return String(base.content || '');
    }, { readOnly: false });
    if (baseContent === null) throw fail(404, '未检测到 Codex-X 提示词数据库');

    const { parsed } = await this.readAgentsFile();
    if (parsed.managed && parsed.kind === 'builtin' && parsed.templateId === cleanId) {
      await this.writeManagedBlock('builtin', cleanId, baseContent);
    }
    return this.list();
  }
}
