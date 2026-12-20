import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { adminCall, dataRoot } from '../desktop/client.mjs';
import { readJson } from '../desktop/config.mjs';
import { desktopVersion } from '../desktop/version.mjs';

// Do not call ensureManager here. A probe that starts the service hides login failures.
export function recoveryEvidence(report, since, now = Date.now()) {
  const { startup, gateway, easytier, recovery, config } = report;
  const started = Date.parse(startup?.startedAt);
  const generated = Date.parse(report.generatedAt);
  const age = startup?.systemUptimeSeconds;
  const boot = Number.isSafeInteger(age) && age >= 0 ? generated - age * 1000 : NaN;
  const afterBaseline = stamp => Number.isFinite(since) && stamp > since && stamp <= now;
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
    managedTunnel: easytier?.owned === true && easytier.state === '已连接' && easytier.connectedPeers?.length > 0,
    syncListening: !!host && sync?.listeners?.includes(host) === true,
    replicationCheckpoint: afterBaseline(Date.parse(sync?.lastCheckpoint)) &&
      Date.parse(sync.lastCheckpoint) >= started && !sync.error,
  };
  return { checks, pending: Object.keys(checks).filter(key => !checks[key]) };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const since = Date.parse(process.argv[2]);
  if (!Number.isFinite(since) || since >= Date.now()) {
    console.error('请提供测试开始时的 ISO 时间，例如 node scripts/verify-recovery.mjs 2026-12-21T01:00:00Z');
    process.exitCode = 1;
  } else {
    try {
      const endpoint = await readJson(join(dataRoot(), 'manager.local.json'), null);
      const report = await adminCall(endpoint, '/api/diagnostics', undefined, 10000);
      const evidence = recoveryEvidence(report, since);
      console.log(JSON.stringify(evidence, null, 2));
      if (evidence.pending.length) process.exitCode = 2;
    } catch {
      console.error('无法读取已有的本机后台诊断。请先检查登录启动任务和后台进程。');
      process.exitCode = 1;
    }
  }
}
