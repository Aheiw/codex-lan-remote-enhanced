const $ = id => document.getElementById(id);
const token = location.hash.slice(1) || sessionStorage.getItem('codex-lan-admin');
if (token) sessionStorage.setItem('codex-lan-admin', token);
history.replaceState(null, '', location.pathname);
let initialized = false, latest, busy = false, settingsDirty = false;
const deviceRows = new Map();
let devicesEmpty = true;
async function call(path, body) {
  const response = await fetch('/api/' + path, { method: body === undefined ? 'GET' : 'POST',
    headers: { authorization: 'Bearer ' + token, ...(body === undefined ? {} : { 'content-type': 'application/json' }) },
    body: body === undefined ? undefined : JSON.stringify(body) });
  const result = await response.json(); if (!response.ok) throw Error(result.error); return result;
}
function feedback(text, error = false) { $('feedback').textContent = text; $('feedback').className = error ? 'error' : ''; }
function mode() { return document.querySelector('input[name=network]:checked').value === 'lan' ? 'existing' : 'bundled'; }
function modeName(value) { return value === 'bundled' ? '内置 EasyTier' : '局域网 / 已有网络'; }
function clearPairing() { $('pairing').hidden = true; $('pairingJson').value = ''; $('qr').replaceChildren(); }
let parkedLanHost = '';
function showMode() {
  const selected = mode(), lan = selected === 'existing'; clearPairing();
  $('addPeer').hidden = $('etHelp').hidden = lan;
  for (const [id, visible] of [['lanSettings',lan],['etSettings',!lan],['bundled',selected === 'bundled']]) { $(id).hidden = !visible; $(id).disabled = !visible; }
  $('followWiredLanOption').hidden = $('followWiredLan').disabled = lan;
  // A saved adapter anchor must not become a static listener on a different network.
  const direct = $('directLanIp');
  const anchor = latest?.config?.followWiredLan ? latest.config.lanHost : '';
  if (lan && anchor && direct.value.trim() === anchor) {
    parkedLanHost = direct.value;
    direct.value = '';
  } else if (!lan && parkedLanHost) {
    if (anchor !== parkedLanHost.trim()) $('followWiredLan').checked = false;
    else if (!direct.value) direct.value = parkedLanHost;
    parkedLanHost = '';
  }
  $('phoneCidrRow').hidden = selected !== 'bundled'; updatePairButton();
  $('saveStart').textContent = '保存并启用' + modeName(selected);
  $('modeHint').textContent = '当前编辑' + modeName(selected) + '，其他连接方式的设置保持独立。';
  $('pairHint').textContent = selected === 'bundled' ? '扫码后由 DHCP 自动分配手机地址，无需填写手机 IP（需 Android 0.4.13 及以上）。点击下方按钮即可启用内置 ET 并生成入网配对码。二维码含网络密钥，仅向自己的手机展示。' : '选择已有网卡后生成配对码。Wi-Fi 使用局域网直连；已有 ET 请先让手机加入同一网络，不导出外部 ET 密钥。';
}
function populate(config, state) {
  const value = config || { mode:'existing', name:'Codex 电脑', threads:[], easytier:{} }, profiles = value.profiles || {};
  const current = {host:value.host,port:value.port}; if (!profiles[value.mode]) profiles[value.mode] = current;
  const lan = value.mode === 'external' ? (profiles.external || current) : (profiles.existing || {}), bundled = profiles.bundled || {};
  const suggested = state.addresses[0];
  $('lanIp').value = lan.host || suggested?.address || ''; $('lanPort').value = lan.port || 9443;
  $('etPort').value = bundled.port || 9443;
  for (const id of ['name','codexBinary']) $(id).value = value[id] || '';
  for (const id of ['allowSelectedChats','autoStart','lanNoPair','overlayNoPair']) $(id).checked = !!value[id];
  $('directLanIp').value = value.lanHost || '';
  $('followWiredLan').checked = value.mode === 'bundled' && value.followWiredLan === true;
  $('natHost').value = value.natHost || '';
  $('threadIds').value = (value.threads || []).map(row => row.id).join('\n');
  document.querySelector(`input[name=network][value=${value.mode === 'bundled' ? 'easytier' : 'lan'}]`).checked = true;
  const et = value.easytier || {}; $('etName').value = et.name || ''; $('cidr').value = et.cidr || '';
  $('peers').value = (et.peers || []).join('\n'); $('listenPort').value = et.listenPort || 11011; $('rpcPort').value = et.rpcPort || 15899;
  $('networkSecret').placeholder = value.hasSecret ? '已加密保存；留空保留原密钥' : '填写组网密钥'; showMode();
}
let networkKey;
function renderNetwork(config, listeners, port) {
  const following = latest.gateway.followWiredLan === true;
  const address = following ? latest.gateway.lanAddress : null;
  const staticLanHost = following || config.followWiredLan ? '' : config.lanHost;
  const key = JSON.stringify([latest.addresses, listeners, port, config.natHost, staticLanHost, config.host, following, address]);
  if (networkKey === key) return;
  $('wiredLanStatus').hidden = !following;
  $('wiredLanStatus').textContent = !following ? '' : address
    ? '有线直连 · 已跟随 ' + new URL(address).host : '有线直连 · 等待可信有线网络';
  const nat = latest.addresses.filter(row => /natpierce|皎月/i.test(row.name));
  $('natAddresses').replaceChildren(...nat.map(row => new Option(row.name,row.address)));
  const routes = new Map(latest.addresses.map(row => [row.address,row.name]));
  for (const ip of [...listeners,config.natHost,staticLanHost,config.host]) {
    if (ip && !routes.has(ip)) routes.set(ip,'等待网卡');
  }
  $('routes').replaceChildren(...Array.from(routes, ([ip,name]) => {
    const row = document.createElement('div');
    const online = listeners.includes(ip);
    const label = /natpierce|皎月/i.test(name) ? '皎月连' : name === 'codex-lan-et' ? 'EasyTier' : name;
    row.className = online ? 'listening' : '';
    row.textContent = label + ' · ' + (online ? '监听中' : '未监听');
    const value = document.createElement('strong');
    value.textContent = ip + (port ? ':' + port : '');
    row.append(value);
    return row;
  }));
  $('lanAddresses').replaceChildren(...latest.addresses.map(row => Object.assign(document.createElement('option'), {value:row.address, label:row.name})));
  $('lanAdapter').replaceChildren(new Option('手动填写地址',''), ...latest.addresses.map(row => new Option(row.name+' · '+row.address, row.address)));
  networkKey = key;
}
function renderStatus(status) {
  const previous = latest?.events;
  latest = status; const running = latest.gateway.running;
  $('version').textContent = latest.version || '';
  const config = latest.config || {};
  const listeners = latest.gateway.listeners || [];
  renderNetwork(config, listeners, running ? new URL(latest.gateway.address).port || 443 : config.port);
  $('badge').textContent = running ? `已监听 ${listeners.length} 条线路` : '尚未启动'; $('activeMode').textContent = running ? '当前启用 · ' + modeName(latest.gateway.mode || latest.config?.mode) : '当前连接'; $('address').textContent = latest.gateway.address || '尚未启动';
  $('desktopStatus').textContent = running ? window.codexLanChatStatus(latest.gateway.chats) : '选择连接方式，保存并启用';
  if (!running && ['starting','waiting'].includes(latest.recovery?.state)) {
    $('badge').textContent = latest.recovery.state === 'starting' ? '正在恢复连接' : '等待网络就绪';
    $('desktopStatus').textContent = '正在自动恢复已保存的连接，第 ' + latest.recovery.attempts + ' 次尝试；网络就绪后会自动重试，也可点击停止取消。';
  }
  const sync=latest.gateway.obsidian;
  $('syncStatus').hidden=!sync&&!latest.noteGuards?.length;
  $('syncStatus').textContent=syncSummary(latest).join(' ｜ ');
  const et=latest.easytier;
  const peerPaths=(et.paths||[]).map(p=>`${p.ipv4||'公共节点'} ${p.route} ${p.transport} ${p.latencyMs??'?'} ms · 丢包 ${p.lossRate??'?'}%`);
  const probes=(et.probes||[]).map(p=>`${p.peer} ${et.connectedPeers?(et.connectedPeers.includes(p.peer)?'已连接':'未连接'):''} ${p.reachable===null?'未测试':p.reachable?`${p.latencyMs} ms`:'不可达'}${p.tcpFailurePercent!=null?` · TCP 失败 ${p.tcpFailurePercent}%`:''}`);
  if(et.owned&&!et.paths?.some(p=>p.ipv4))peerPaths.unshift('等待组网设备接入');
  $('etStatus').textContent=[`受管实例：${et.state} · 版本 ${et.version}`,et.lastError,...peerPaths,...probes].filter(Boolean).join(' ｜ ');
  if(!running&&et.lastError){
    $('badge').textContent=latest.recovery?.state==='waiting'?'重试中':'启动失败';
    const retryAt=latest.recovery?.nextRetryAt;
    $('desktopStatus').textContent=et.lastError+(retryAt?' · 下次重试 '+new Date(retryAt).toLocaleTimeString():'');
  }
  if (!initialized) { populate(latest.config, latest); initialized = true; }
  $('lanAdapter').value = latest.addresses.some(row=>row.address === $('lanIp').value) ? $('lanIp').value : '';
  renderDevices(latest.gateway.devices);
  updatePairButton();
  if (previous?.length !== latest.events.length || latest.events.some(({at,message}, i) => at !== previous[i].at || message !== previous[i].message)) {
    $('events').replaceChildren(...latest.events.slice().reverse().map(event => {
      const row = document.createElement('div');
      row.className = 'event';
      row.textContent = new Date(event.at).toLocaleTimeString() + ' · ' + event.message;
      return row;
    }));
  }
}
function renderDevices(devices) {
  const container = $('devices');
  if (!devices.length) {
    if (!devicesEmpty) {
      container.replaceChildren();
      container.textContent = '暂无已授权手机，或连接服务尚未启动。';
      deviceRows.clear();
      devicesEmpty = true;
    }
    return;
  }
  if (devicesEmpty) {
    container.textContent = '';
    devicesEmpty = false;
  }

  const focused = container.contains(document.activeElement) ? document.activeElement : null;
  const ids = new Set(devices.map(device => device.id));
  for (const [id, row] of deviceRows) {
    if (!ids.has(id)) {
      row.remove();
      deviceRows.delete(id);
    }
  }
  devices.forEach((device, index) => {
    let row = deviceRows.get(device.id);
    if (!row) {
      row = document.createElement('div');
      row.className = 'device';
      const info = document.createElement('div');
      const name = document.createElement('span');
      const note = document.createElement('small');
      info.append(name, note);
      const button = document.createElement('button');
      button.className = 'secondary';
      button.textContent = '撤销授权';
      button.onclick = () => {
        if (confirm('撤销这台手机的授权？它需要重新配对才能访问电脑。')) {
          action(() => call('revoke', { id: device.id }), '授权已撤销');
        }
      };
      row.append(info, button);
      row.deviceName = name;
      row.deviceNote = note;
      deviceRows.set(device.id, row);
    }
    row.deviceName.textContent = device.name;
    const identity = device.workspaceSession ? '扫码 · ' + device.id.slice(-6) + ' · ' : '';
    row.deviceNote.textContent = (device.direct ? '免授权连接 · ' : identity) + (device.recentlyOnline ? '最近 45 秒内有连接' : '已授权');
    if (device.workspaceSession && !device.direct) {
      if (!row.workspaceAction) {
        row.workspaceAction = document.createElement('button');
        row.workspaceAction.className = 'secondary workspace-action';
        row.append(row.workspaceAction);
      }
      const root = device.workspaceRoot;
      row.workspaceAction.textContent = root ? `撤销新建工作区权限 · ${root.name}` : '授权新建工作区';
      row.workspaceAction.onclick = () => {
        if (root) {
          if (confirm(`撤销这台手机在「${root.name}」下新建工作区的权限？已创建的项目会保留。`))
            action(() => call('workspace-revoke', {id:device.id,rootId:root.id}), '新建工作区权限已撤销');
          return;
        }
        $('workspaceDevice').textContent = device.name + ' · ' + device.id.slice(-6);
        $('workspaceForm').onsubmit = event => {
          event.preventDefault();
          const path = $('workspacePath').value;
          if (!path.trim() || busy) return;
          $('workspaceDialog').close();
          action(() => call('workspace-grant', {id:device.id,session:device.workspaceSession,path,confirm:true}),
            '已授权本次服务中新建工作区');
        };
        $('workspaceDialog').showModal();
      };
    } else if (row.workspaceAction) {
      row.workspaceAction.remove();
      row.workspaceAction = null;
    }
    const current = container.children[index];
    if (current !== row) container.insertBefore(row, current || null);
  });
  if (focused && document.activeElement !== focused && container.contains(focused)) {
    focused.focus({ preventScroll: true });
  }
}
$('workspaceCancel').onclick = () => $('workspaceDialog').close();
$('workspaceDialog').onclose = () => {
  $('workspacePath').value = '';
  $('workspaceForm').onsubmit = null;
};
const refresh = window.codexLanCreateLatestRefresh(() => call('status'), renderStatus);
async function action(fn, success) {
  if (busy) return; busy = true; const controls = Array.from(document.querySelectorAll('button,input,textarea,select')).map(node => [node,node.disabled]); controls.forEach(([node]) => node.disabled = true);
  try { await fn(); feedback(success); await refresh(); } catch (error) { feedback(error.message, true); }
  finally { busy = false; controls.forEach(([node,disabled]) => node.disabled = disabled); }
}
function config() {
  const prior = latest?.config, selected = mode();
  const host = selected === 'existing' ? $('lanIp').value : $('cidr').value.trim().split('/')[0];
  const port = +$(selected === 'existing' ? 'lanPort' : 'etPort').value;
  return { mode:selected, name:$('name').value, host, port, codexBinary:$('codexBinary').value,
    allowSelectedChats:$('allowSelectedChats').checked, autoStart:$('autoStart').checked,
    lanNoPair:$('lanNoPair').checked, lanHost:$('directLanIp').value.trim(),
    followWiredLan:selected === 'bundled' && $('followWiredLan').checked,
    overlayNoPair:$('overlayNoPair').checked, natHost:$('natHost').value.trim(),
    threads:$('threadIds').value.split(/\r?\n/).map(id=>id.trim()).filter(Boolean).map(id=>({id,name:prior?.threads.find(row=>row.id === id)?.name || '桌面聊天'})),
    ...(selected === 'bundled' ? { networkSecret:$('networkSecret').value, clearSecret:$('clearSecret').checked,
      easytier:{name:$('etName').value,cidr:$('cidr').value,peers:$('peers').value.split(/\r?\n/).map(s=>s.trim()).filter(Boolean),listenPort:+$('listenPort').value,rpcPort:+$('rpcPort').value} } : {}) };
}
function saveSettings(start) {
  if (!$('settings').reportValidity()) return;
  const input = config(); clearPairing();
  return action(async () => {
    await call('config',input); settingsDirty = false;
    if (input.mode === 'bundled') { $('networkSecret').value = ''; $('clearSecret').checked = false; }
    if (start) await call('start',{});
  }, start ? modeName(input.mode) + '已启用' : modeName(input.mode) + '设置已保存，当前运行连接未切换');
}
$('settings').onsubmit = event => { event.preventDefault(); saveSettings(true); };
$('saveOnly').onclick = () => saveSettings(false);
$('addPeer').onclick = () => {
  const peers = $('peers');
  const values = peers.value.split(/\r?\n/).map(value => value.trim()).filter(Boolean);
  peers.value = [...new Set([...values,'tcp://dreamlife.indevs.in:11010','tcp://us01.225284.xyz:11010'])].join('\n');
  peers.dispatchEvent(new Event('input'));
  peers.focus();
};
$('start').onclick = () => $('settings').requestSubmit();
$('stop').onclick = () => { if (confirm('停止手机连接？手机将暂时无法远控电脑。')) action(() => call('stop', {}), '连接已停止'); };
$('stopEt').onclick = () => { if (confirm('停止插件拥有的 EasyTier？使用该组网的手机连接也会断开。')) action(() => call('easytier-stop', {}), '受管 EasyTier 已停止'); };
function syncSummary(report){
  const sync=report.gateway.obsidian;
  const lines=(report.noteGuards||[]).map((guard,index)=>{
    const name=report.noteGuards.length===1?'电脑笔记库':`电脑笔记库 ${index+1}`;
    const status=!guard.active?'未收到插件心跳':guard.writeError?'笔记写入或冲突处理失败':!guard.watching?'等待 LiveSync 初始化':
      guard.localRoute?'使用本机数据库':'已启用笔记保护';
    return `${name} · ${status}${guard.lastTransfer?' · 最近传输 '+new Date(guard.lastTransfer).toLocaleString():''}`;
  });
  if(sync){
    lines.push(`手机同步 · ${sync.listeners.length} 条线路`);
    if(sync.lastProbe)lines.push(`最近连通测试 ${new Date(sync.lastProbe.time).toLocaleString()} · HTTP ${sync.lastProbe.status}`);
    lines.push(sync.error?`请求失败 ${sync.error}`:sync.lastResponse?`最近响应 ${new Date(sync.lastResponse).toLocaleString()}`:'等待手机数据库请求');
    lines.push(sync.lastCheckpoint?`最近同步检查点 ${new Date(sync.lastCheckpoint).toLocaleString()}`:'尚未收到手机同步检查点');
  }
  return lines;
}
const summaryButton=document.createElement('button');
summaryButton.type='button';
summaryButton.className='secondary';
summaryButton.textContent='复制诊断摘要';
$('exportLogs').parentNode?.append(summaryButton);
summaryButton.onclick=async()=>{
  try{
    const d=await call('diagnostics');
    await navigator.clipboard.writeText([`Codex LAN ${d.version}`,d.gateway.address||'未监听',
      `EasyTier ${d.easytier.state}`,d.easytier.lastError,`重试 ${d.recovery.attempts} 次`,
      ...syncSummary(d),
      ...d.events.slice(-3).map(e=>e.message)].filter(Boolean).join('\n'));
    feedback('诊断摘要已复制');
  }catch(error){feedback(error.message,true);}
};
$('exportLogs').onclick = async () => {
  try {
    const response = await fetch('/api/diagnostics', { headers: { authorization: 'Bearer ' + token } });
    if (!response.ok) throw Error('诊断日志导出失败');
    const blob = await response.blob();
    const disposition = response.headers.get('content-disposition') || '';
    const filename = /filename="([^"]+)"/.exec(disposition)?.[1] || 'codex-lan-diagnostics.json';
    const link = document.createElement('a');
    link.href = URL.createObjectURL(blob);
    link.download = filename;
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 1000);
    feedback('诊断日志已导出，请把文件发给我');
  } catch (error) { feedback(error.message, true); }
};
$('restartAdmin').onclick = () => { if (confirm('请求 Windows 管理员授权以创建内置虚拟网卡？确认 UAC 后会重启插件后台，并重新打开设置页；手机可能短暂断开。')) action(() => call('elevate', {}), '已请求 Windows 管理员授权；请处理系统 UAC 提示'); };
function pairingNeedsApply() { return settingsDirty || !latest?.gateway.running || mode() !== latest?.gateway.mode || mode() !== latest?.config?.mode; }
function updatePairButton() {
  const bypass = $('lanNoPair').checked && (mode() === 'existing' || $('overlayNoPair').checked);
  $('pairCard').hidden = bypass;
  $('deviceCard').hidden = bypass && !latest?.gateway.devices.some(device => device.workspaceSession);
  for (const link of document.querySelectorAll('[data-section="pair"], [data-section="devices"]'))
    link.hidden = link.dataset.section === 'pair' ? bypass : $('deviceCard').hidden;
  if (bypass) clearPairing();
  $('pair').textContent = pairingNeedsApply() ? '保存启用并生成配对码' : '生成新的配对码';
}
$('pair').onclick = () => {
  const apply = pairingNeedsApply(), selected = mode();
  if (apply && !$('settings').reportValidity()) return;
  const draft = apply ? config() : undefined;
  return action(async () => {
  clearPairing();
  const info = await call('pairing', { rotate:true, mode:selected, apply, ...(apply ? {config:draft} : {}) });
  if (apply) { settingsDirty = false; if (selected === 'bundled') { $('networkSecret').value = ''; $('clearSecret').checked = false; } }
  $('pairing').hidden = false; $('pairingJson').value = JSON.stringify(info, null, 2);
  $('expires').textContent = '有效至 ' + new Date(info.expiresAt).toLocaleTimeString() + ' · 新码不会撤销已配对手机';
  try { if (typeof qrcode === 'undefined') throw Error(); const qr = qrcode(0, 'M'); qr.addData(unescape(encodeURIComponent(JSON.stringify(info)))); qr.make(); $('qr').innerHTML = qr.createSvgTag({ scalable: true }); }
  catch { clearPairing(); throw Error('二维码生成失败，请减少组网参数后重试'); }
  const expires = info.expiresAt; setTimeout(() => { if ($('pairingJson').value.includes(expires)) clearPairing(); }, Math.max(0, Date.parse(expires) - Date.now()));
}, '新的配对码已生成');
};
$('copy').onclick = async () => { try { await navigator.clipboard.writeText($('pairingJson').value); feedback('配对信息已复制'); } catch { $('pairingJson').select(); feedback('请手动复制选中的配对信息'); } };
document.querySelectorAll('input[name=network]').forEach(input => input.onchange = () => { settingsDirty = true; showMode(); });
document.querySelectorAll('#settings input, #settings textarea, #settings select').forEach(input => input.addEventListener('input', () => { settingsDirty = true; updatePairButton(); }));
document.querySelectorAll('#settings input, #settings textarea, #settings select, #phoneCidr').forEach(input => input.addEventListener('input', clearPairing));
$('lanAdapter').onchange = () => { if ($('lanAdapter').value) $('lanIp').value = $('lanAdapter').value; settingsDirty = true; clearPairing(); updatePairButton(); };

document.addEventListener('visibilitychange', () => {
  if (document.hidden) clearPairing();
  else if (!busy) refresh().catch(backendUnavailable);
});
document.querySelectorAll('[data-section]').forEach(button => button.onclick = () => $(button.dataset.section).scrollIntoView({ behavior: 'smooth', block: 'center' }));
$('settingsHelp').onclick = () => feedback('在 Windows 开始菜单搜索“手机连接设置”，或使用桌面同名快捷方式。设置地址的访问凭据会自动获取，不需要保存网址或向聊天发送指令。旧版安装可重新运行新版安装器来创建入口。');
function backendUnavailable(error) {
  $('badge').textContent = '后台连接已中断'; $('activeMode').textContent = '连接状态待确认';
  $('desktopStatus').textContent = '页面上的地址是上次记录，当前运行状态未确认。';
  feedback('无法连接本机设置后台。若刚请求管理员启动，请完成系统授权，并从插件入口重新打开设置。\n' + error.message, true);
}
refresh().catch(backendUnavailable);
setInterval(() => { if (!busy && !document.hidden) refresh().catch(backendUnavailable); }, 5000);
