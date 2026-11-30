import { isIP } from 'node:net';
import { networkInterfaces } from 'node:os';
import dgram from 'node:dgram';

const number = ip => ip.split('.').reduce((n, part) => (n * 256 + +part) >>> 0, 0);
export function privateV4(ip) {
  return isIP(ip) === 4 && /^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(ip);
}
// Only the explicitly selected LAN listener and its directly attached subnet qualify.
export function lanPeer(remote, local, host, rows = Object.values(networkInterfaces()).flat()) {
  remote = String(remote || '').replace(/^::ffff:/, '');
  local = String(local || '').replace(/^::ffff:/, '');
  if (!host || local !== host || !privateV4(host) || !privateV4(remote)) return false;
  const row = rows.find(row => row.address === host && row.netmask);
  if (!row) return false;
  const mask = number(row.netmask), ip = number(remote);
  return (ip & mask) === (number(host) & mask) && (ip & ~mask) !== 0 && (ip | mask) !== -1;
}
export async function startLanDiscovery({ host, hosts = [host], port, fingerprint, deviceId, deviceName, discoveryPort = 19443 }) {
  const socket = dgram.createSocket('udp4');
  const recent = new Map();
  socket.on('message', (bytes, peer) => {
    const selectedHost=hosts.find(value=>lanPeer(peer.address,value,value));
    if (bytes.length > 512 || !selectedHost) return;
    let query; try { query = JSON.parse(bytes); } catch { return; }
    if (!query || query.type !== 'codex-lan-discover' || !/^[a-f0-9]{32}$/.test(query.nonce || '')) return;
    const now = Date.now(); if (now - (recent.get(peer.address) || 0) < 500) return;
    if (recent.size >= 256) recent.clear(); recent.set(peer.address, now);
    // Discovery reveals identity only, never credentials, chats or network secrets.
    const reply = Buffer.from(JSON.stringify({ type:'codex-lan-desktop', nonce:query.nonce, protocol:1,
      address:`https://${selectedHost}:${port}`, fingerprint, deviceId, deviceName }));
    socket.send(reply, peer.port, peer.address, () => {});
  });
  try { await new Promise((resolve, reject) => { socket.once('error', reject); socket.bind(discoveryPort, '0.0.0.0', resolve); }); }
  catch(error) { try { socket.close(); } catch {} throw error; }
  socket.on('error', () => {});
  return socket;
}
