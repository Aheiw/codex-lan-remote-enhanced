import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { allowedComputerPath } from '../server/computer-files.mjs';

export async function computerFixture(t) {
  const base = [tmpdir(), process.cwd()].find(dir => allowedComputerPath(dir, true));
  if (!base) throw new Error('Computer fixtures require a visible directory. Supply a visible -WorkRoot or set TEMP and TMP.');
  const root = await mkdtemp(join(base, 'test-computer-files-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  return root;
}
