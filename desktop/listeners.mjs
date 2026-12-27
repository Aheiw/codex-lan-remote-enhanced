import { addresses } from './config.mjs';
import { watchWiredLan, wiredCandidates } from './wired-lan.mjs';

// Keep the saved config stable for pairing and runtime comparisons. Only a bound
// listener can enter the gateway and discovery service's shared address lists.
export function startOptionalListeners(active, { list = addresses, watch = watchWiredLan } = {}) {
  const { config, gateway, directHosts, connectionAddresses } = active;
  const optionalLan = config.mode === 'bundled' && config.lanHost && config.lanHost !== config.host;
  const optionalNat = config.natHost && ![config.host, config.lanHost].includes(config.natHost);
  const bindings = new Map();
  let stopped = false;

  function publish() {
    const lan = optionalLan ? active.lanHost?.address()?.address : config.lanHost;
    const direct = lan || (config.mode === 'existing' ? config.host : '');
    directHosts.length = 0;
    if (direct) directHosts.push(direct);
    if (config.overlayNoPair) {
      directHosts.push(config.host);
      if (active.natHost) directHosts.push(config.natHost);
    }
    const previous = connectionAddresses.lan;
    if (lan) connectionAddresses.lan = `https://${lan}:${config.port}`;
    else delete connectionAddresses.lan;
    active.sync?.refresh();
    if (previous !== connectionAddresses.lan) gateway.publishNetworkPath();
  }

  function remove(key) {
    const binding = bindings.get(key);
    if (!binding) return;
    bindings.delete(key);
    if (active[key]) {
      active[key] = null;
      if (!stopped) publish();
    }
    binding.listener.closeAllConnections();
    return new Promise(resolve => binding.listener.close(resolve));
  }

  function bind(key, host) {
    if (stopped || bindings.get(key)?.host === host) return;
    remove(key);
    if (!host) return;
    const confirmDirect = key === 'lanHost' && config.followWiredLan ? async () => {
      await watcher.refresh();
      return !stopped && active[key] === listener;
    } : undefined;
    const listener = gateway.createListener({ confirmDirect });
    const binding = { host, listener };
    bindings.set(key, binding);
    const failed = () => { if (bindings.get(key) === binding) remove(key); };
    listener.on('error', failed);
    listener.once('close', failed);
    listener.once('listening', () => {
      if (bindings.get(key) !== binding) { listener.close(); return; }
      active[key] = listener;
      publish();
    });
    try { listener.listen(config.port, host); } catch { failed(); }
  }

  publish();
  let watcher, timer;
  if (optionalLan && config.followWiredLan) {
    watcher = watch(rows => {
      if (stopped) return;
      const matches = wiredCandidates(rows, list()).filter(row => row.trust === config.wiredLanTrust);
      const host = matches.length === 1 ? matches[0].address : undefined;
      bind('lanHost', host !== config.host && host !== config.natHost ? host : undefined);
    });
  }
  if ((optionalLan && !config.followWiredLan) || optionalNat) {
    const refresh = () => {
      const rows = list();
      if (optionalLan && !config.followWiredLan) bind('lanHost', rows.find(row => row.address === config.lanHost)?.address);
      if (optionalNat) bind('natHost', rows.find(row => row.address === config.natHost && /natpierce|皎月/i.test(row.name))?.address);
    };
    refresh();
    timer = setInterval(refresh, 5000).unref();
  }
  return () => {
    stopped = true;
    watcher?.close();
    clearInterval(timer);
    directHosts.length = 0;
    delete connectionAddresses.lan;
    return Promise.all([...bindings.keys()].map(remove));
  };
}
