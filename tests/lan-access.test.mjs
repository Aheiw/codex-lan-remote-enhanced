import test from 'node:test';
import assert from 'node:assert/strict';
import { lanPeer, privateV4 } from '../server/lan-access.mjs';
import { startLanDiscovery } from '../server/lan-access.mjs';
import { networkInterfaces } from 'node:os';
import dgram from 'node:dgram';
import { randomBytes } from 'node:crypto';

const rows=[{address:'192.168.50.5',netmask:'255.255.255.0'}];
test('LAN admission requires the selected listener and directly attached private subnet',()=>{
  assert.equal(lanPeer('192.168.50.8','192.168.50.5','192.168.50.5',rows),true);
  assert.equal(lanPeer('::ffff:192.168.50.8','::ffff:192.168.50.5','192.168.50.5',rows),true);
  for(const peer of ['192.168.51.8','10.20.30.2','8.8.8.8','127.0.0.1','192.168.50.0','192.168.50.255'])assert.equal(lanPeer(peer,'192.168.50.5','192.168.50.5',rows),false,peer);
  assert.equal(lanPeer('192.168.50.8','10.20.30.1','192.168.50.5',rows),false);
  assert.equal(lanPeer('192.168.50.8','192.168.50.5','',rows),false);
  assert.equal(lanPeer('192.168.50.8','192.168.50.5','192.168.50.5',[]),false);
  assert.equal(privateV4('192.168.50.999'),false);
  assert.equal(privateV4('172.32.0.1'),false);
});

test('discovery survives malformed packets and returns only a nonce-bound identity',async t=>{
  const host=Object.values(networkInterfaces()).flat().find(row=>privateV4(row.address))?.address;
  if(!host){t.skip('No private LAN interface');return;}
  const server=await startLanDiscovery({host,port:9443,discoveryPort:0,fingerprint:'a'.repeat(64),deviceId:'test',deviceName:'Test'});
  const client=dgram.createSocket('udp4');t.after(()=>{server.close();client.close();});
  await new Promise(resolve=>client.bind(0,host,resolve));
  for(const text of ['null','{','[]','{"type":"codex-lan-discover"}'])client.send(Buffer.from(text),server.address().port,host);
  const nonce=randomBytes(16).toString('hex');
  const reply=new Promise((resolve,reject)=>{const timer=setTimeout(()=>reject(Error('Discovery timed out')),2000);client.once('message',bytes=>{clearTimeout(timer);resolve(JSON.parse(bytes));});});
  client.send(Buffer.from(JSON.stringify({type:'codex-lan-discover',nonce})),server.address().port,host);
  assert.deepEqual(await reply,{type:'codex-lan-desktop',nonce,protocol:1,address:`https://${host}:9443`,fingerprint:'a'.repeat(64),deviceId:'test',deviceName:'Test'});
});
