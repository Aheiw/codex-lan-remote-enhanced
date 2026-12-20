import { join } from 'node:path';
import { spawn } from 'node:child_process';
import { access } from 'node:fs/promises';
import { readJson } from './config.mjs';
import { fileURLToPath } from 'node:url';
import { startBackgroundTask } from './autostart.mjs';
import { desktopVersion } from './version.mjs';
export function dataRoot() {
  if (process.env.CODEX_LAN_DATA_DIR) return process.env.CODEX_LAN_DATA_DIR;
  if (!process.env.LOCALAPPDATA) throw Error('此插件需要 Windows 本地执行环境');
  return join(process.env.LOCALAPPDATA, 'CodexLAN');
}
export async function adminCall(endpoint, path, body, timeoutMs = 30000) {
  const base = new URL(endpoint.origin);
  if (base.protocol !== 'http:' || base.hostname !== '127.0.0.1' || base.username || base.password || base.pathname !== '/') throw Error('本机管理地址无效');
  const response = await fetch(new URL(path, base), { method: body === undefined ? 'GET' : 'POST',
    headers: { authorization: 'Bearer ' + endpoint.token, ...(body === undefined ? {} : { 'content-type': 'application/json' }) },
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(timeoutMs), redirect: 'error' });
  const result = await response.json(); if (!response.ok) throw Error(result.error || '本机连接设置不可用'); return result;
}
const starting = new Map();
export function ensureManager(root = dataRoot()) {
  if (starting.has(root)) return starting.get(root);
  const pending = findOrStartManager(root).finally(() => starting.delete(root));
  starting.set(root, pending); return pending;
}
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
async function managerStatus(endpoint) {
  if (!endpoint) return null;
  try {
    const status = await adminCall(endpoint, '/api/status', undefined, 1500);
    return status.kind === 'codex-lan-manager' ? status : null;
  } catch { return null; }
}
const isCurrent = status => status?.kind === 'codex-lan-manager' && !status.stopping
  && (!desktopVersion || status.version === desktopVersion);
async function waitForManagerExit(root, path, oldEndpoint, stopping) {
  if (!stopping) {
    try { await adminCall(oldEndpoint, '/api/shutdown', {}, 5000); } catch {}
  }
  const lock = join(root, 'manager.lock');
  let exitedAt = 0;
  for (let i = 0; i < 120; i++) {
    const [current, lockExists] = await Promise.all([
      readJson(path, null),
      access(lock).then(() => true, () => false),
    ]);
    if (current && current.token !== oldEndpoint.token) {
      const replacement = await managerStatus(current);
      if (isCurrent(replacement)) return current;
    }
    if (!lockExists && (!current || current.token !== oldEndpoint.token)) {
      if (!exitedAt) exitedAt = Date.now();
      if (Date.now() - exitedAt >= 750) return current;
    } else exitedAt = 0;
    await delay(250);
  }
  throw Error('旧版手机连接后台仍在退出；为避免端口冲突，暂未启动另一版本，请稍后重试');
}
async function findOrStartManager(root) {
  const path = join(root, 'manager.local.json');
  let endpoint = await readJson(path, null);
  const status = await managerStatus(endpoint);
  if (isCurrent(status)) return endpoint;
  if (status) endpoint = await waitForManagerExit(root, path, endpoint, status.stopping);
  const available = async value => isCurrent(await managerStatus(value));
  if (await available(endpoint)) return endpoint;
  if (!await startBackgroundTask(root)) {
    const child = spawn(process.execPath, [fileURLToPath(new URL('./daemon.mjs', import.meta.url)), '--data', root], { detached: true, windowsHide: true, stdio: 'ignore', env: process.env });
    child.on('error', () => {}); child.unref();
  }
  for (let i = 0; i < 80; i++) {
    await delay(250); endpoint = await readJson(path, null);
    if (await available(endpoint)) return endpoint;
  }
  throw Error('后台启动失败，请检查管理端口占用或用启动脚本查看错误');
}
export async function restoreAutoStart(root = dataRoot()) {
  const config = await readJson(join(root, 'config.local.json'), null);
  // Initialization is not permission to enable a previously disabled service.
  if (config?.autoStart !== true) return null;
  return ensureManager(root);
}
