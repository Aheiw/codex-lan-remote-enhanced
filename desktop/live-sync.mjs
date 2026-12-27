import { createServer } from 'node:https';
import { request } from 'node:http';
import { pipeline } from 'node:stream';
import { setTimeout as delay } from 'node:timers/promises';
import { readdir, readFile, lstat } from 'node:fs/promises';
import { join } from 'node:path';
import { lanPeer } from '../server/lan-access.mjs';

// Note Guard runs separately from the phone gateway. Never export the vault identifier.
export async function readNoteGuardStatus(root) {
  const files=await readdir(root).catch(()=>[]);
  const reports=files.filter(name=>/^obsidian-[a-f0-9]{64}\.local\.json\.status$/.test(name)).slice(0,16);
  const rows=await Promise.all(reports.map(async name=>{
    try{
      const file=join(root,name);
      const info=await lstat(file);
      if(!info.isFile()||info.size>2048)return;
      const row=JSON.parse(await readFile(file,'utf8'));
      if(!Number.isSafeInteger(row.processId)||row.processId<1||row.processId>2147483647||
        typeof row.version!=='string'||!/^\d{1,4}\.\d{1,4}\.\d{1,4}$/.test(row.version))return;
      let active=Date.now()-info.mtimeMs<120000;
      try{process.kill(row.processId,0);}catch{active=false;}
      const last=typeof row.lastTransfer==='string'?Date.parse(row.lastTransfer):NaN;
      return {version:row.version,active,watching:active&&row.watching===true,localRoute:active&&row.localRoute===true,
        writeError:row.writeError===true,lastTransfer:Number.isFinite(last)?new Date(last).toISOString():null};
    }catch{return;}
  }));
  return rows.filter(Boolean);
}

// Keep short responses and change-feed heartbeats immediate. Limit bursts on
// virtual adapters without buffering the whole database response.
async function* syncChunks(source, {signal}) {
  const chunkSize=16384;
  let sent=0;
  for await(const bytes of source){
    for(let offset=0;offset<bytes.length;){
      if(sent===chunkSize){
        await delay(1,undefined,{signal});
        sent=0;
      }
      const chunk=bytes.subarray(offset,offset+chunkSize-sent);
      offset+=chunk.length;
      sent+=chunk.length;
      yield chunk;
    }
  }
}

// Only observe completed responses. Never retain URLs, credentials or document bodies.
export function forwardSync(client, response, state, port=5984) {
  const checkpoint=client.method==='PUT' && /^\/[^/?]+\/_local(?:\/|%2f)[^/?]+/i.test(client.url);
  const probe=client.method==='OPTIONS'||(
    ['GET','HEAD'].includes(client.method)&&/^\/(?:\?|$)/.test(client.url)&&
    !client.headers.authorization&&!client.headers.cookie
  );
  state.lastConnection=new Date().toISOString();
  const headers={...client.headers};
  delete headers.connection;
  delete headers['keep-alive'];
  const database=request({hostname:'127.0.0.1',port,method:client.method,path:client.url,headers},reply=>{
    const outgoing={...reply.headers};
    delete outgoing.connection;
    delete outgoing['keep-alive'];
    response.writeHead(reply.statusCode,outgoing);
    pipeline(reply,syncChunks,response,error=>{
      if(error||!reply.complete||!response.writableFinished)return;
      const status=reply.statusCode;
      if(probe){
        state.lastProbe={time:new Date().toISOString(),status};
        return;
      }
      if(status>=200&&status<300){
        state.lastResponse=new Date().toISOString();
        if(checkpoint)state.lastCheckpoint=state.lastResponse;
        state.error=null;
      }else if(status>=400&&status!==404)state.error='HTTP '+status;
    });
  });
  database.setTimeout(180000,()=>database.destroy(Error('timeout')));
  database.on('error',error=>{
    if(response.destroyed)return;
    if(probe)state.lastProbe={time:new Date().toISOString(),status:502};
    else state.error=error.code||'CouchDB unavailable';
    if(response.headersSent)response.destroy();
    else response.writeHead(502).end();
  });
  client.on('error',()=>database.destroy());
  response.once('close',()=>database.destroy());
  client.pipe(database);
}

function listen(host, tls, listeners, state, create) {
  const server = create({ ...tls, minVersion: 'TLSv1.2', handshakeTimeout: 8000 }, (client,response) => {
    if (!lanPeer(client.socket.remoteAddress, client.socket.localAddress, host)) return client.destroy();
    forwardSync(client,response,state);
  });
  server.maxConnections = 48;
  function close() {
    if (listeners.get(host)?.server !== server) return;
    listeners.delete(host);
    server.close();
    server.closeAllConnections();
  }
  server.on('error', error => {
    if (listeners.get(host)?.server !== server) return;
    state.error = error.code;
    close();
  });
  listeners.set(host, { server, close });
  server.listen(15984, host, () => {
    if (listeners.get(host)?.server !== server) server.close();
  });
}

export function startLiveSync(active, tls, create = createServer) {
  const listeners = new Map();
  const state={lastConnection:null,lastProbe:null,lastResponse:null,lastCheckpoint:null,error:null};
  function refresh() {
    const servers = [...active.servers, active.lanHost, active.natHost];
    const hosts = new Set(servers.filter(server => server?.listening).map(server => server.address().address));
    for (const [host, { close }] of listeners) if (!hosts.has(host)) close();
    for (const host of hosts) if (!listeners.has(host)) listen(host, tls, listeners, state, create);
  }
  refresh();
  const timer = setInterval(refresh, 3000);
  timer.unref();
  return {
    refresh,
    status:()=>({...state,port:15984,listeners:[...listeners.keys()].filter(host => listeners.get(host).server.listening)}),
    close() {
      clearInterval(timer);
      for (const { close } of listeners.values()) close();
    }
  };
}
