// Compare only production sources represented in the independent pre-optimization snapshot.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { resolve } from 'node:path';

assert.ok(process.argv[2], 'Expected BeforeRoot');
const before = resolve(process.argv[2], 'before');
const current = resolve(import.meta.dirname, '..');
assert.notEqual(before, current);
const areas = [['server', '.mjs'], ['desktop/web', '.js'], ['android/app/src/main/java/dev/codexlan/remote', '.java']];
const source = path => existsSync(path) ? readFileSync(path, 'utf8').replaceAll('\r\n', '\n') : '';
const lines = text => text ? text.split('\n').length - Number(text.endsWith('\n')) : 0;
const empty = () => ({ files: 0, changed: 0, before: 0, after: 0, added: 0, removed: 0, net: 0 });
const total = empty();
for (const [area, extension] of areas) {
  const stats = empty();
  const list = root => readdirSync(resolve(root, area)).filter(name => name.endsWith(extension));
  for (const file of new Set([...list(before), ...list(current)])) {
    const relative = `${area}/${file}`;
    const left = resolve(before, relative), right = resolve(current, relative);
    const old = source(left), next = source(right);
    stats.files++;
    stats.before += lines(old);
    stats.after += lines(next);
    if (old === next) continue;
    stats.changed++;
    if (!old || !next) {
      stats.added += lines(next);
      stats.removed += lines(old);
      continue;
    }
    const result = spawnSync('git', ['diff', '--no-index', '--numstat', '--ignore-cr-at-eol', '--', left, right], {encoding:'utf8'});
    assert.equal(result.status, 1, result.stderr);
    const [added, removed] = result.stdout.split('\t').map(Number);
    stats.added += added;
    stats.removed += removed;
  }
  stats.net = stats.after - stats.before;
  assert.equal(stats.added - stats.removed, stats.net, area);
  for (const key of Object.keys(total)) total[key] += stats[key];
  console.log(JSON.stringify({area, ...stats}));
}
console.log(JSON.stringify({area:'total', ...total}));
