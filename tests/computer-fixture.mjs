import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

export async function computerFixture(t) {
  // The picker deliberately hides CodexLAN checkouts and Windows AppData.
  const base = /[\\/]AppData[\\/]/i.test(tmpdir()) ? process.cwd() : tmpdir();
  const root = await mkdtemp(join(base, 'test-computer-files-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  return root;
}
