import { createServer } from 'node:tls';
import { connect } from 'node:net';
import { lanPeer } from '../server/lan-access.mjs';

// Opt-in TLS for the local CouchDB instance. CouchDB owns authentication.
function listen(host, tls, listeners,state) {
  const connections = new Set();
  const server = createServer({ ...tls, minVersion: 'TLSv1.2', handshakeTimeout: 8000 }, client => {
    if (!lanPeer(client.remoteAddress, client.localAddress, host)) return client.destroy();
    const database = connect(5984, '127.0.0.1');
    const finish = () => {
      client.destroy();
      database.destroy();
      connections.delete(client);
    };
    connections.add(client);
    database.once('connect',()=>{state.lastConnection=new Date().toISOString();state.error=null;});
    database.once('data',bytes=>{
      const status=/^HTTP\/1\.[01] (\d{3})/.exec(bytes.toString('ascii',0,16))?.[1];
      if(status>=200&&status<300)state.lastResponse=new Date().toISOString();
      if(status>=400)state.error='HTTP '+status;
    });
    database.once('error',error=>{state.error=error.code||'CouchDB unavailable';});
    for (const socket of [client, database]) {
      socket.on('error', finish);
      socket.once('close', finish);
      socket.setTimeout(180000, finish);
    }
    client.pipe(database).pipe(client);
  });
  server.maxConnections = 48;
  server.on('error', error => {state.error=error.code;listeners.get(host)?.();});
  listeners.set(host, () => {
    listeners.delete(host);
    server.close();
    for (const socket of connections) socket.destroy();
  });
  server.listen(15984, host);
}

export function startLiveSync(active, tls) {
  const listeners = new Map();
  const state={lastConnection:null,lastResponse:null,error:null};
  function refresh() {
    const servers = [...active.servers, active.lanHost, active.natHost];
    const hosts = new Set(servers.filter(server => server?.listening).map(server => server.address().address));
    for (const [host, close] of listeners) if (!hosts.has(host)) close();
    for (const host of hosts) if (!listeners.has(host)) listen(host, tls, listeners,state);
  }
  refresh();
  const timer = setInterval(refresh, 3000);
  timer.unref();
  return {
    status:()=>({...state,port:15984,listeners:[...listeners.keys()]}),
    close() {
      clearInterval(timer);
      for (const close of listeners.values()) close();
    }
  };
}
