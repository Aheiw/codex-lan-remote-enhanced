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
async function windowsProcessStart(pid) {
  if (process.platform !== 'win32') return null;
  const { stdout } = await run(join(process.env.SystemRoot || 'C:/Windows', 'System32/WindowsPowerShell/v1.0/powershell.exe'),
    ['-NoProfile', '-NonInteractive', '-Command',
      `([DateTimeOffset](Get-Process -Id ${pid} -ErrorAction Stop).StartTime).ToUnixTimeMilliseconds()`],
    { windowsHide: true, timeout: 3000, maxBuffer: 4096 });
  return Number(stdout.trim());
}
export async function managerLockBusy(lock, processStart = windowsProcessStart) {
  const pidFile = join(lock, 'pid');
  try {
    const owner = Number(await readFile(pidFile, 'utf8').catch(error => {
      if (error.code !== 'ENOENT') throw error;
      return 0;
    }));
    if (!Number.isSafeInteger(owner) || owner < 1 || owner > 2147483647) return Date.now() - (await stat(lock)).mtimeMs < 30000;
    const file = await stat(pidFile);
    try {
      process.kill(owner, 0);
      // Windows can reuse a PID across boots. A later process cannot have created
      // this lock. Allow for timestamp rounding and never evict on a failed query.
      const started = await processStart(owner).catch(() => null);
      if (!Number.isFinite(started) || started <= file.mtimeMs + 2000) return true;
    } catch (error) {
      if (error.code !== 'ESRCH') return true;
    }
    // A different daemon may have claimed the directory during the lookup.
    const current = await stat(pidFile);
    return current.ino !== file.ino || current.mtimeMs !== file.mtimeMs ||
      Number(await readFile(pidFile, 'utf8')) !== owner;
  } catch (error) {
    if (error.code !== 'ENOENT') return true;
    return stat(lock).then(() => true, failure => failure.code !== 'ENOENT');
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
