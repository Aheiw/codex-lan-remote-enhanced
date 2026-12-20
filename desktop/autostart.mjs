import { fileURLToPath } from 'node:url';
import { join } from 'node:path';
import { readFile, stat } from 'node:fs/promises';
import { run, readJson } from './config.mjs';
const script = fileURLToPath(new URL('../scripts/configure-desktop-autostart.ps1', import.meta.url));
async function invoke(root, flags) {
  await run(join(process.env.SystemRoot || 'C:/Windows', 'System32/WindowsPowerShell/v1.0/powershell.exe'),
    ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', script, '-DataDirectory', root, ...flags],
    {windowsHide:true, timeout:20000, maxBuffer:65536});
}
export async function waitForFreshEndpoint(root, previousToken, attempts = 12) {
  const path = join(root, 'manager.local.json');
  for (let attempt = 0; attempt < attempts; attempt++) {
    if (attempt) await new Promise(resolve => setTimeout(resolve, 250));
    const endpoint = await readJson(path, null);
    if (endpoint?.origin && endpoint?.token && endpoint.token !== previousToken) return true;
  }
  return false;
}
export async function managerLockBusy(lock) {
  try {
    const owner = Number(await readFile(join(lock, 'pid'), 'utf8').catch(error => {
      if (error.code !== 'ENOENT') throw error;
      return 0;
    }));
    if (!Number.isSafeInteger(owner) || owner < 1) return Date.now() - (await stat(lock)).mtimeMs < 30000;
    process.kill(owner, 0);
    return true;
  } catch (error) {
    return error.code !== 'ESRCH' && error.code !== 'ENOENT';
  }
}
export async function configureAutoStart(root) {
  if (process.platform !== 'win32') return;
  try { await invoke(root, []); }
  catch { throw Error('配置已保存，但 Windows 自动恢复任务未能更新；请在设置中请求管理员启动后重新保存'); }
}
export async function startBackgroundTask(root) {
  if (process.platform !== 'win32') return false;
  const state = await readJson(join(root, 'autostart.local.json'), null);
  if (state?.kind !== 'windows-task' || state.configured !== true) return false;
  const prior = await readJson(join(root, 'manager.local.json'), null);
  try {
    await invoke(root, ['-StartOnly']);
    // Start-ScheduledTask can report success while MultipleInstances=IgnoreNew
    // silently discards the request during an old process handover.
    if (await waitForFreshEndpoint(root, prior?.token)) return true;
    // A slow scheduled startup may already own the lock. Never race that owner.
    return await managerLockBusy(join(root, 'manager.lock'));
  } catch { return false; }
}
