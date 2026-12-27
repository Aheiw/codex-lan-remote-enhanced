import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { privateV4 } from '../server/lan-access.mjs';

const script = fileURLToPath(new URL('./wired-lan.ps1', import.meta.url));
const shell = join(process.env.SystemRoot || 'C:/Windows', 'System32/WindowsPowerShell/v1.0');
const guid = /^(?!00000000-0000-0000-0000-000000000000$)[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/;
const number = ip => ip.split('.').reduce((n, part) => (n << 8) | Number(part), 0);

// Windows supplies only physical, connected Ethernet adapters on Private networks.
// Pin their identity AND subnet, never their changing DHCP host bits or friendly name.
export function wiredCandidates(rows, local) {
  const candidates = [];
  for (const row of rows) {
    const { adapterId, networkId, name, address, prefix } = row || {};
    if (!guid.test(adapterId) || !guid.test(networkId) || adapterId === networkId || !name || !privateV4(address)) continue;
    const minPrefix = address.startsWith('10.') ? 8 : address.startsWith('172.') ? 12 : 16;
    if (!Number.isInteger(prefix) || prefix < minPrefix || prefix > 30) continue;
    const ip = number(address), mask = -1 << (32 - prefix), network = ip & mask;
    if (ip === network || (ip | mask) === -1) continue;
    const owners = local.filter(other => other.address === address);
    if (owners.length !== 1 || owners[0].name !== name || owners[0].cidr !== `${address}/${prefix}`) continue;
    // An overlapping virtual or second physical route makes subnet discovery ambiguous.
    if (local.some(other => {
      if (other === owners[0]) return false;
      const bits = Number(other.cidr?.split('/')[1]);
      if (!Number.isInteger(bits) || bits < 1 || bits > 32) return true;
      const common = -1 << (32 - Math.min(prefix, bits));
      return (number(other.address) & common) === (ip & common);
    })) continue;
    const trust = createHash('sha256').update(`${adapterId}:${networkId}:${network}/${prefix}`).digest('hex');
    candidates.push({ address, trust });
  }
  return candidates;
}

export function watchWiredLan(report, { spawnChild = spawn, interval = 4000, timeout = 10000 } = {}) {
  let worker, timer, pending, stopped = false;
  function discard() {
    clearTimeout(timer);
    const child = worker;
    worker = null;
    child?.stdin.destroy();
    if (child?.exitCode === null) child.kill();
  }
  function finish(rows, delay) {
    clearTimeout(timer);
    timer = setTimeout(refresh, delay).unref();
    pending?.resolve(rows);
    pending = null;
    report(rows);
  }
  function failed() {
    discard();
    finish([], Math.max(interval, 15000));
  }
  function refresh() {
    if (stopped) return Promise.resolve([]);
    if (pending) return pending.promise;
    clearTimeout(timer);
    const request = pending = Promise.withResolvers();
    if (!worker) {
      try {
        worker = spawnChild(join(shell, 'powershell.exe'), ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', script], {
          windowsHide: true, stdio: ['pipe', 'pipe', 'ignore'], env: { ...process.env, PSModulePath: join(shell, 'Modules') },
        });
      } catch { failed(); return request.promise; }
      const child = worker;
      const lost = () => { if (worker === child) failed(); };
      child.on('error', lost);
      child.on('exit', lost);
      child.stdin.on('error', lost);
      const lines = createInterface({ input: child.stdout });
      lines.on('error', lost);
      lines.on('line', line => {
        if (child !== worker || !pending) return;
        let rows;
        try { rows = JSON.parse(line); } catch {}
        finish(Array.isArray(rows) ? rows : [], interval);
      });
    }
    timer = setTimeout(failed, timeout).unref();
    worker.stdin.write('\n');
    return request.promise;
  }
  refresh();
  return { refresh, close() { stopped = true; discard(); pending?.resolve([]); pending = null; } };
}

export async function readWiredLan() {
  const watcher = watchWiredLan(() => {});
  try { return await watcher.refresh(); }
  finally { watcher.close(); }
}
