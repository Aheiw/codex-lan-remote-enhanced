globalThis.codexLanChatStatus = function (chats) {
  const rows = Array.isArray(chats) ? chats : [];
  if (!rows.length) return '暂无可连接的桌面聊天';

  const readyCount = rows.filter(chat => chat.ready && chat.writable).length;
  const pending = rows.filter(chat => (chat.liveSyncStatus || (chat.ready ? 'ready' : 'connecting')) !== 'ready');
  if (!pending.length) return `实时可控聊天 ${readyCount} 个`;

  const active = pending.find(chat => chat.liveSyncStatus !== 'disconnected') || pending[0];
  if (pending.every(chat => chat.liveSyncStatus === 'disconnected')) {
    return `实时可控聊天 ${readyCount} 个 · ${pending.length} 个桌面实时连接已断开，正在重连`;
  }

  const stages = {
    bridge: '连接桌面实时桥',
    owner: '定位桌面会话',
    follow: '建立实时订阅',
    snapshot: '等待桌面状态快照',
  };
  const stage = stages[active.liveSyncStage] || '建立桌面实时连接';
  const attempts = Number.isSafeInteger(active.liveSyncAttempts) ? active.liveSyncAttempts : 0;
  const retry = active.liveSyncStatus === 'retrying'
    ? (attempts > 0 ? ` · 第 ${attempts} 次重试` : ' · 等待自动重试')
    : '';
  const waitMs = active.liveSyncStage === 'snapshot' ? Number(active.liveSyncWaitMs) : -1;
  const waited = Number.isFinite(waitMs) && waitMs >= 1000 ? ` · 已等待 ${Math.floor(waitMs / 1000)} 秒` : '';
  return `实时可控聊天 ${readyCount} 个 · ${pending.length} 个同步未就绪：${stage}${waited}${retry}`;
};

globalThis.codexLanCreateLatestRefresh = function (load, apply) {
  let sequence = 0;
  return async function refresh() {
    const current = ++sequence;
    let value;
    try {
      value = await load();
    } catch (error) {
      if (current !== sequence) return false;
      throw error;
    }
    if (current !== sequence) return false;
    apply(value);
    return true;
  };
};
