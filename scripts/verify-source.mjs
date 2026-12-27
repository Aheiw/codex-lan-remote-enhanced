import assert from 'node:assert/strict';
import { readFileSync, statSync } from 'node:fs';
import { dirname, resolve, sep } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const read = file => readFileSync(resolve(root, file), 'utf8');
const manifest = file => JSON.parse(read(file));
const android = read('android/app/build.gradle');
function androidValue(pattern, label) {
  const matches = [...android.matchAll(pattern)];
  assert.equal(matches.length, 1, `Expected one ${label} in Android source`);
  return matches[0][1];
}
const version = androidValue(/^\s*versionName\s+'([^']+)'\s*$/gm, 'versionName');
const code = androidValue(/^\s*versionCode\s+([1-9]\d*)\s*$/gm, 'versionCode');
assert.equal(androidValue(/^\s*applicationId\s+'([^']+)'\s*$/gm, 'applicationId'), 'dev.codexlan.remote');
assert.match(android, /gradleProperty\('codexApplicationIdSuffix'\)\.getOrElse\('\.render'\)/);
const plugin = manifest('plugins/codex-lan-desktop/.codex-plugin/plugin.json');
const bridge = manifest('integrations/codexpp-live-bridge/codexpp.json');
const guard = manifest('integrations/obsidian-note-guard/manifest.json');
for (const value of [version, plugin.version]) assert.match(value, /^\d+\.\d+\.\d+-render\.\d+$/);
assert.equal(plugin.name, 'codex-lan-desktop');
assert.equal(bridge.id, 'codex-lan-live-bridge');
assert.equal(guard.id, 'codex-lan-note-guard');
for (const value of [bridge.version, guard.version]) assert.match(value, /^\d+\.\d+\.\d+$/);
const desktop = manifest('desktop/marketplace.json').plugins.filter(entry => entry.name === plugin.name);
assert.equal(desktop.length, 1);
assert.equal(desktop[0].source.path, `./plugins/${plugin.name}`);
const qr = 'qrcode-generator';
const locked = manifest('package-lock.json').packages;
assert.equal(manifest('package.json').devDependencies[qr], '2.0.4');
assert.equal(locked[''].devDependencies[qr], '2.0.4');
assert.equal(locked[`node_modules/${qr}`].version, '2.0.4');
assert.match(locked[`node_modules/${qr}`].integrity, /^sha512-[A-Za-z0-9+/]{86}==$/);

// STATUS records the reviewed tuple, not a requirement that both platforms advance together.
const rows = read('docs/STATUS.md').split(/\r?\n/);
for (const [label, ...values] of [
  ['当前 Android', version, code], ['当前桌面', plugin.version], ['扩展', bridge.version, guard.version],
]) {
  const matching = rows.filter(line => line.startsWith(`| ${label} |`));
  assert.equal(matching.length, 1, `Expected one STATUS row: ${label}`);
  const [row] = matching;
  for (const value of values) assert.ok(value && row?.includes('`' + value + '`'), `Review STATUS: ${label} ${value}`);
}
const config = read('docs/CONFIGURATION.md');
const releases = 'https://github.com/Aheiw/codex-lan-remote-enhanced/releases';
assert.ok(config.includes(`](${releases})`), 'Use the enhanced Releases index for first installation');
assert.ok(!config.includes(`${releases}/tag/`), 'Do not pin the installation guide to an old build');
const published = read('README.md').match(/\/releases\/tag\/(v\d+\.\d+\.\d+-render\.\d+)\)/)?.[1];
assert.ok(published && read('docs/CHANGELOG.md').includes('`' + published + '`') &&
  rows.some(line => line.includes(`${releases}/tag/${published})`)), 'Check public release references');
const retired = read('scripts/update-release-notes.mjs');
assert.match(retired, /process\.exitCode = 1/);
assert.doesNotMatch(retired, /child_process|delete-asset|\bfetch\s*\(/);

const pages = ['STATUS', 'HANDOFF', 'ARCHITECTURE', 'DECISIONS', 'COMPATIBILITY', 'KNOWN-ISSUES',
  'PERFORMANCE', 'MAINTENANCE', 'SYNC-BENCHMARK', 'LIVE-BENCHMARK', 'TRANSFER-BENCHMARK',
  'ROADMAP', 'CHANGELOG', 'BUILD', 'CONFIGURATION', '更新发布约定'].map(name => `docs/${name}.md`);
pages.push('README.md', 'AGENTS.md');
for (const role of ['dev', 'release', 'optimize', 'diagnose']) {
  const name = `codex-lan-${role}`;
  const file = `.agents/skills/${name}/SKILL.md`;
  assert.ok(read(file).replaceAll('\r\n', '\n').startsWith(`---\nname: ${name}\ndescription: `), file);
  assert.doesNotMatch(read(file), /\[TODO:/);
  pages.push(file);
}
let links = 0;
for (const file of pages) {
  const text = read(file).replace(/```[^]*?```/g, '');
  for (const [, target] of text.matchAll(/\]\(([^)\n]+)\)/g)) {
    if (/^https?:\/\/|^#/.test(target)) continue;
    const path = resolve(root, dirname(file), decodeURIComponent(target.split('#')[0]));
    assert.ok(path.startsWith(root + sep) && statSync(path, { throwIfNoEntry: false }), `${file}: ${target}`);
    links++;
  }
}
console.log(`Android ${version} (${code}), desktop ${plugin.version}, bridge ${bridge.version}, Note Guard ${guard.version}; ${links} local links.`);
