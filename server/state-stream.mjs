import { gzipSync } from 'node:zlib';

// Each gzip member is independent. A 2 KiB window fits a 1 KiB update plus
// deflate lookahead, without reserving the default 16 KiB output chunk.
const smallFrameGzip = { level: 1, windowBits: 11, chunkSize: 2048 };
const maxFrameBytes = 8 * 1024 * 1024;

function encodeLargeState(json) {
  if (json.length > maxFrameBytes) return;
  const size = Buffer.byteLength(json);
  if (size > maxFrameBytes) return;
  // Reuse the measured size and only compress a complete write.
  const raw = Buffer.allocUnsafe(size);
  if (raw.write(json) === size) return raw;
}

// Each ordered frame has a big-endian compressed length. Zero is a heartbeat.
export function streamState(response, snapshot, authorized, cleanup, heartbeatMs = 10000) {
  let baseline, stalled, pending = false, closed = false;
  let backoffUntil = 0;
  function stop() {
    if (closed) return;
    closed = true;
    clearInterval(timer);
    clearTimeout(stalled);
    cleanup();
    response.destroy();
  }
  function send(heartbeat = false) {
    if (closed) return;
    try {
      if (!authorized() || response.destroyed) return stop();
      if (stalled) {
        if (!heartbeat) pending = true;
        return;
      }
      let frame = Buffer.alloc(4);
      if (!heartbeat) {
        const result = snapshot(baseline);
        const json = JSON.stringify(result.payload);
        // UTF-8 uses at most three bytes per UTF-16 code unit, four per surrogate pair.
        const raw = json.length * 3 <= maxFrameBytes ? Buffer.from(json) : encodeLargeState(json);
        if (!raw) return stop();
        const compressed = gzipSync(raw, raw.length <= 1024 ? smallFrameGzip : { level: 1 });
        frame.writeUInt32BE(compressed.length);
        frame = Buffer.concat([frame, compressed]);
        baseline = result.baseline;
      }
      if (!response.write(frame)) {
        // Coalesce changes while the socket drains, keeping the last sent baseline.
        const blockedAt = performance.now();
        stalled = setTimeout(stop, 30000);
        response.once('drain', () => {
          clearTimeout(stalled);
          stalled = undefined;
          const now = performance.now();
          if (now - blockedAt >= 80) backoffUntil = now + 3000;
          if (pending) { pending = false; send(); }
        });
      }
    } catch { stop(); }
  }
  const timer = setInterval(() => send(true), heartbeatMs);
  response.once('close', stop);
  response.once('error', stop);
  response.writeHead(200, { 'content-type': 'application/x-codex-state-v1', 'cache-control': 'no-store, no-transform',
    'x-accel-buffering': 'no', 'connection': 'close' });
  return { send, stop, get backlogged() { return !!stalled || performance.now() < backoffUntil; } };
}
