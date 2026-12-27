// Experiment only. Blocks refer to the same position in one authorized, immutable base.
import { createHash } from 'node:crypto';
import { open } from 'node:fs/promises';

export const BLOCK = 256 * 1024;

async function readBlock(file, position, length) {
  const block = Buffer.allocUnsafe(length);
  for (let pos = 0; pos < length;) {
    const { bytesRead } = await file.read(block, pos, length - pos, position + pos);
    if (!bytesRead) throw new Error('Truncated fixture');
    pos += bytesRead;
  }
  return block;
}

// Only read the blocks selected for transmission, without buffering a whole batch.
export async function* fileBlocks(path, start, length, map) {
  const file = await open(path, 'r');
  try {
    for (let pos = 0; pos < length; pos += BLOCK) {
      if (map?.[pos / BLOCK] !== '0') yield await readBlock(file, start + pos, Math.min(length - pos, BLOCK));
    }
  } finally { await file.close(); }
}

export async function signatures(path, length) {
  const hashes = [];
  for await (const block of fileBlocks(path, 0, length)) {
    hashes.push(createHash('sha256').update(block).digest('hex'));
  }
  return hashes;
}

export function changedBlocks(base, target) {
  if (!Array.isArray(base) || base.length !== target.length || !base.every(hash => typeof hash === 'string' && /^[a-f0-9]{64}$/.test(hash))) {
    throw new Error('Invalid base manifest');
  }
  return target.map((hash, i) => hash === base[i] ? '0' : '1').join('');
}

export function payloadLength(map, length) {
  if (typeof map !== 'string' || map.length !== Math.ceil(length / BLOCK) || /[^01]/.test(map)) {
    throw new Error('Invalid block map');
  }
  let bytes = 0;
  for (let i = 0; i < map.length; i++) {
    if (map[i] === '1') bytes += Math.min(BLOCK, length - i * BLOCK);
  }
  return bytes;
}

// Incoming TLS fragments need not line up with block boundaries. Do not release the
// final checkpoint until both logical length and end of the patch stream agree.
export async function* reconstruct(basePath, start, length, map, stream) {
  payloadLength(map, length);
  const base = await open(basePath, 'r');
  const chunks = stream[Symbol.asyncIterator]();
  let pending = Buffer.alloc(0);
  try {
    for (let i = 0; i < map.length; i++) {
      let left = Math.min(BLOCK, length - i * BLOCK);
      if (map[i] === '0') {
        yield await readBlock(base, start + i * BLOCK, left);
        continue;
      }
      while (left) {
        if (!pending.length) {
          const part = await chunks.next();
          if (part.done) throw new Error('Truncated patch');
          pending = part.value;
        }
        const count = Math.min(left, pending.length);
        yield pending.subarray(0, count);
        pending = pending.subarray(count);
        left -= count;
      }
    }
    if (pending.length || !(await chunks.next()).done) throw new Error('Trailing patch data');
  } finally {
    await base.close();
    await chunks.return?.();
  }
}
