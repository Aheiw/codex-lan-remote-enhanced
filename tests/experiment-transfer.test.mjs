import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { Readable } from 'node:stream';
import test from 'node:test';
import { BLOCK, changedBlocks, fileBlocks, payloadLength, reconstruct, signatures } from '../scripts/experiment-transfer-delta.mjs';
import { labStore, nextBatch, options, summarize } from '../scripts/experiment-transfer.mjs';
import { UploadStore } from '../server/upload-store.mjs';

const MiB = 1024 * 1024;
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const collect = async parts => Buffer.concat(await Array.fromAsync(parts));

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'transfer-experiment-test-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  return { root, base: join(root, 'base'), target: join(root, 'target') };
}

test('transfer lab defaults to a small run and accepts neither an external host nor unbounded workloads', () => {
  assert.deepEqual(options([]), { mib: 1, ackMs: 0, rounds: 1 });
  assert.deepEqual(options(['--mib', '32', '--ack-ms', '80', '--rounds', '3']), { mib: 32, ackMs: 80, rounds: 3 });
  for (const args of [['--host', 'example.invalid'], ['--mib', '0'], ['--mib', '65'], ['--ack-ms', '501'],
    ['--rounds', '10'], ['--rounds', '1.5'], ['--mib', 'NaN']]) assert.throws(() => options(args));
});

test('adaptive batches grow or shrink only outside the dead band and obey both limits', () => {
  assert.equal(nextBatch(4 * MiB, 124, 32 * MiB), 8 * MiB);
  for (const elapsed of [125, 300, 500]) assert.equal(nextBatch(4 * MiB, elapsed, 32 * MiB), 4 * MiB);
  assert.equal(nextBatch(4 * MiB, 501, 32 * MiB), 2 * MiB);
  assert.equal(nextBatch(MiB, 900, 32 * MiB), MiB);
  assert.equal(nextBatch(4 * MiB, 10, 4 * MiB), 4 * MiB);
  assert.equal(nextBatch(32 * MiB, 10, 64 * MiB), 32 * MiB);
});

test('medians stay within one scenario and handle both odd and even runs', () => {
  const row = (name, ms) => ({ name, ms, requests: 2, payloadBytes: 12, replyBytes: 10, manifestBytes: 3, mapBytes: 1 });
  const result = summarize([row('a', 11), row('b', 2), row('a', 4), row('b', 6), row('a', 9)]);
  assert.equal(result.a.ms, 9);
  assert.equal(result.b.ms, 4);
  assert.equal(result.b.replyBytes, 10);
});

test('delta restores a nonzero range across fragmented data, copied blocks and a short tail', async t => {
  const { base, target } = await fixture(t);
  const before = Buffer.concat([Buffer.alloc(BLOCK, 1), Buffer.alloc(BLOCK, 2), Buffer.alloc(BLOCK, 3), Buffer.of(4, 5, 6)]);
  const after = Buffer.from(before);
  after[BLOCK + 42] ^= 1;
  after[after.length - 1] ^= 1;
  await writeFile(base, before);
  await writeFile(target, after);
  const map = changedBlocks(await signatures(base, before.length), await signatures(target, after.length));
  assert.equal(map, '0101');
  const length = after.length - BLOCK, bits = map.slice(1);
  const patch = await collect(fileBlocks(target, BLOCK, length, bits));
  assert.equal(patch.length, BLOCK + 3);
  assert.equal(payloadLength(bits, length), patch.length);
  const input = Readable.from([patch.subarray(0, 17), patch.subarray(17, BLOCK + 1), patch.subarray(BLOCK + 1)]);
  assert.deepEqual(await collect(reconstruct(base, BLOCK, length, bits, input)), after.subarray(BLOCK));
});

test('delta rejects malformed manifests, maps, truncated bases and short or trailing patch bytes', async t => {
  const { base } = await fixture(t);
  await writeFile(base, Buffer.of(1, 2));
  assert.throws(() => changedBlocks([], [sha256('a')]), /manifest/);
  assert.throws(() => changedBlocks(['invalid'], [sha256('a')]), /manifest/);
  assert.throws(() => changedBlocks([[sha256('a')]], [sha256('a')]), /manifest/);
  for (const bits of ['2', '11', '', '1\n']) assert.throws(() => payloadLength(bits, 3), /block map/);
  const restore = (bits, chunks) => collect(reconstruct(base, 0, 3, bits, Readable.from(chunks)));
  await assert.rejects(restore('0', []), /Truncated fixture/);
  await assert.rejects(restore('1', [Buffer.alloc(2)]), /Truncated patch/);
  await assert.rejects(restore('1', [Buffer.alloc(4)]), /Trailing patch/);
  await assert.rejects(restore('1', [Buffer.alloc(3), Buffer.alloc(1)]), /Trailing patch/);
});

test('a synthetic base is scoped to one authorized device and chat; a stale base cannot publish a file', async t => {
  const { root, base } = await fixture(t);
  const bytes = Buffer.of(0, 7, 255, 3);
  await writeFile(base, bytes);
  const store = new UploadStore(join(root, 'store'));
  await store.ready;
  const info = { session: 'owner', threadId: 'lab', authorized: () => true, key: 'transfer-test-001', name: 'sample.bin',
    digest: sha256(bytes), offset: 0, total: bytes.length, length: 0, batch: true };
  const lab = labStore({ store, total: bytes.length, ackMs: 0 }, 'owner', base);
  const emptyPatch = () => Object.assign(Readable.from([]), { headers: { 'x-lab-map': '0' } });
  for (const invalid of [{ session: 'other' }, { threadId: 'other' }, { authorized: () => false }]) {
    await assert.rejects(lab.chunk(null, { ...info, ...invalid }), { status: 403 });
    await assert.rejects(lab.chunk(emptyPatch(), { ...info, ...invalid }), { status: 403 });
  }
  assert.deepEqual((await lab.chunk(null, info)).baseHashes, [info.digest]);
  await writeFile(base, Buffer.alloc(bytes.length));
  await assert.rejects(lab.chunk(emptyPatch(), info), { status: 409 });
  assert.equal(store.records.size, 0);
  assert.equal((await lab.chunk(null, info)).offset, 0);
  await writeFile(base, bytes);
  const result = await lab.chunk(emptyPatch(), info);
  assert.equal(result.done, true);
  assert.deepEqual(await readFile(store.records.get(result.file.id).path), bytes);
  await store.discard(result.file.id, info.session, info.threadId);
});

test('a manifest cannot be returned after authorization changes during the lookup', async t => {
  const { base } = await fixture(t);
  await writeFile(base, Buffer.of(42));
  let active = true;
  const store = { async chunk() { active = false; return { offset: 0 }; } };
  const lab = labStore({ store, total: 1, ackMs: 0 }, 'owner', base);
  await assert.rejects(lab.chunk(null, { session: 'owner', threadId: 'lab', authorized: () => active }), { status: 403 });
});
