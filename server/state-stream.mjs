import { gzipSync } from 'node:zlib';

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
        const raw = Buffer.from(JSON.stringify(result.payload));
        if (raw.length > 8 * 1024 * 1024) return stop();
        const compressed = gzipSync(raw, { level: 1 });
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
