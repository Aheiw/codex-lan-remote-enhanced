import { join } from 'node:path';
import { open } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';
import { adminCall, dataRoot } from '../desktop/client.mjs';
import { readJson } from '../desktop/config.mjs';
import { desktopVersion } from '../desktop/version.mjs';

// Android repeats the most recent transfer in the summary and the log body.
// Only return measurements, never the surrounding text or file path.
export function phoneUploadEvidence(text, since, now = Date.now()) {
  const version = /^Codex LAN 0\.5\.0-render\.(\d+) · Android /.exec(text);
  if (!version || Number(version[1]) < 54) return { status: 'unsupportedVersion' };
  const pattern = /^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z) UPLOAD bytes=(\d+) duration_ms=(\d+) bytes_per_second=(\d+) retries=(\d+) resumed=(true|false)$/;
  let latest;
  for (const line of text.split(/\r?\n/)) {
    if (line.length > 256) continue;
    const match = pattern.exec(line);
    if (!match) continue;
    const [, time, size, duration, rate, count, resumed] = match;
    const [stamp, bytes, durationMs, bytesPerSecond, retries] =
      [Date.parse(time), Number(size), Number(duration), Number(rate), Number(count)];
    if (![stamp, bytes, durationMs, bytesPerSecond, retries].every(Number.isSafeInteger) ||
        stamp > now || stamp - durationMs <= since || durationMs <= 0 || bytes <= 0 ||
        Math.floor(bytes * 1000 / durationMs) !== bytesPerSecond) continue;
    if (!latest || stamp > latest.stamp) latest = { stamp, bytes, durationMs, bytesPerSecond, retries, resumed: resumed === 'true' };
  }
  if (!latest) return { status: 'noRecentUpload' };
  return { status: 'measured', ...latest, atLeastOneMBps: latest.bytesPerSecond >= 1_000_000 };
}

async function readPhoneLog(path) {
  const file = await open(path, 'r');
  try {
    const info = await file.stat();
    // Android retains up to 256 KiB plus its exported summary.
    if (!info.isFile() || info.size > 512 * 1024) throw Error('invalid log');
    return await file.readFile('utf8');
  } finally {
    await file.close();
  }
}

// Do not call ensureManager here. A probe that starts the service hides login failures.
export function recoveryEvidence(report, since, now = Date.now()) {
  const { startup, gateway, easytier, recovery, config } = report;
  const started = Date.parse(startup?.startedAt);
  const generated = Date.parse(report.generatedAt);
  const age = startup?.systemUptimeSeconds;
  const boot = Number.isSafeInteger(age) && age >= 0 ? generated - age * 1000 : NaN;
  const afterBaseline = stamp => Number.isFinite(since) && stamp > since && stamp <= generated && generated <= now;
  const sync = gateway?.obsidian;
  const host = config?.easytier?.cidr?.split('/')[0];
  const checks = {
    versionMatches: !!desktopVersion && report.version === desktopVersion,
    // Uptime is rounded down to whole seconds. Require a full second of margin.
    rebootObserved: afterBaseline(boot - 1000) && boot <= started && generated <= now,
    backgroundStarted: afterBaseline(started) && startup?.source === 'background',
    autoRestoreReady: config?.autoStart === true && recovery?.state === 'ready' && recovery.attempts > 0,
    gatewayListening: !!host && gateway?.mode === 'bundled' && gateway.running === true &&
      gateway.listeners?.includes(host) === true,
    connectionLimit: gateway?.maxConnections === 128,
    managedTunnel: easytier?.owned === true && easytier.state === '已连接' && easytier.connectedPeers?.length > 0,
    syncListening: !!host && sync?.listeners?.includes(host) === true,
    replicationCheckpoint: afterBaseline(Date.parse(sync?.lastCheckpoint)) &&
      Date.parse(sync.lastCheckpoint) >= started && Date.parse(sync.lastResponse) >= Date.parse(sync.lastCheckpoint) &&
      Date.parse(sync.lastResponse) <= generated && !sync.error,
  };
  const guards = report.noteGuards ?? [];
  const noteGuard = {
    reported: guards.length,
    watching: guards.filter(row => row.active && row.watching).length,
    writeErrors: guards.filter(row => row.active && row.writeError).length,
    recentTransfer: guards.some(row => row.active && afterBaseline(Date.parse(row.lastTransfer)) &&
      Date.parse(row.lastTransfer) >= started),
  };
  return { checks, pending: Object.keys(checks).filter(key => !checks[key]), noteGuard };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const since = Date.parse(process.argv[2]);
  if (!Number.isFinite(since) || since >= Date.now() || process.argv.length > 4) {
    console.error('请提供测试开始时的 ISO 时间，例如 node scripts/verify-recovery.mjs 2026-12-21T01:00:00Z');
    process.exitCode = 1;
  } else {
    let phoneUpload;
    if (process.argv[3]) {
      try {
        phoneUpload = phoneUploadEvidence(await readPhoneLog(process.argv[3]), since);
      } catch {
        console.error('无法读取手机诊断文本，请确认文件存在且不超过 512 KiB。');
        process.exitCode = 1;
      }
    }
    try {
      const endpoint = await readJson(join(dataRoot(), 'manager.local.json'), null);
      const report = await adminCall(endpoint, '/api/diagnostics', undefined, 10000);
      const evidence = recoveryEvidence(report, since);
      console.log(JSON.stringify({ ...evidence, phoneUpload }, null, 2));
      if (evidence.pending.length || (phoneUpload && phoneUpload.status !== 'measured')) process.exitCode ||= 2;
    } catch {
      if (phoneUpload) console.log(JSON.stringify({ phoneUpload }, null, 2));
      console.error('无法读取已有的本机后台诊断。请先检查登录启动任务和后台进程。');
      process.exitCode = 1;
    }
  }
}
