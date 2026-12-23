import { messageFiles, fileReference } from './chat-files.mjs';
// Shared projection for live IPC and stored history. Never forward raw items,
// hidden reasoning, encrypted content, media payloads or tool-private metadata.
const toolTypes = new Set(['commandExecution', 'fileChange', 'mcpToolCall', 'dynamicToolCall', 'functionCallOutput', 'webSearch', 'imageView', 'imageGeneration', 'collabAgentToolCall']);
export function userText(input) {
  return (Array.isArray(input) ? input : []).filter(part => ['text','input_text','inputText'].includes(part?.type) && typeof part.text === 'string').map(part => part.text).join('\n');
}
export function turnInput(turn) {
  const messages = turnTimeline(turn.items || []).filter(item => item.type === 'user').map(item => item.text).filter(Boolean);
  return messages.length ? messages.join('\n\n') : userText(turn.params?.input);
}

export function projectTurnItems(turn, { includeChangeCount = false } = {}) {
  const items = turn.items || [];
  const timeline = turnTimeline(items);
  const userMessages = [];
  for (const item of timeline) {
    if (item.type === 'user' && item.text) userMessages.push(item.text);
  }
  const input = userMessages.length ? userMessages.join('\n\n') : userText(turn.params?.input);
  const agentMessages = [];
  const itemTypes = [];
  const toolResults = [];
  for (const item of items) {
    itemTypes.push(item.type);
    if (item.type === 'agentMessage') {
      agentMessages.push(item.text);
    } else if (item.type === 'commandExecution' || item.type === 'fileChange') {
      toolResults.push({
        id: item.id,
        type: item.type,
        status: item.status,
        exitCode: item.exitCode,
        ...(includeChangeCount && item.type === 'fileChange' ? { changeCount: item.changes?.length ?? 0 } : {}),
      });
    }
  }
  return { input, agentMessages, timeline, itemTypes, toolResults };
}
// Only the desktop's display summary belongs in the phone timeline.
export function visibleSummary(item) {
  const parts = Array.isArray(item.summary) ? item.summary : [item.summary];
  return parts.map(part => typeof part === 'string' ? part : part?.text)
    .filter(text => typeof text === 'string' && text.trim()).join('\n');
}

function lineCounts(change) {
  const diff = change.diff;
  if (typeof diff !== 'string' || !diff) return { added: 0, removed: 0 };
  // Added/deleted files arrive as plain contents. Updates carry unified hunks.
  const kind = change.kind?.type ?? change.kind;
  if (kind === 'add' || kind === 'delete') {
    const lines = diff.split('\n').length - Number(diff.endsWith('\n'));
    return { added: kind === 'add' ? lines : 0, removed: kind === 'delete' ? lines : 0 };
  }
  let added = 0, removed = 0, inHunk = false;
  for (const line of diff.split('\n')) {
    if (line.startsWith('@@')) inHunk = true;
    if (!inHunk && /^(?:\+\+\+|---)\s/.test(line)) continue;
    if (line.startsWith('+')) added++;
    if (line.startsWith('-')) removed++;
  }
  return { added, removed };
}

function describeChanges(row, changes, clip, limit) {
  row.changeCount = changes.length;
  row.added = 0;
  row.removed = 0;
  row.files = [];
  for (const change of changes) {
    const counts = lineCounts(change);
    row.added += counts.added;
    row.removed += counts.removed;
    const ref = fileReference(change.path);
    if (ref && row.files.length < 24) {
      row.files.push({ ...ref, ...counts, diff: clip(change.diff, limit, row) });
    }
  }
  if (changes.length === 1) row.fileName = String(changes[0].path || '').split(/[\\/]/).pop().slice(0, 255);
  if (changes.length > 24) row.truncated = true;
}

export function turnTimeline(items = [], { detail = false } = {}) {
  // Desktop keeps accepted steering text in a separate item, with input rather
  // than content. A later canonical user item may replace the optimistic one.
  const canonicalUsers = items.filter(item => item?.type === 'userMessage');
  let budget = detail ? 128000 : 24000;
  const limit = detail ? 96000 : 6000;
  const clip = (value, limit, row) => {
    if (value == null) return '';
    if (budget <= 0) { row.truncated = true; return ''; }
    const string = typeof value === 'string' ? value : JSON.stringify(value);
    const count = Math.min(limit, Math.max(0, budget)); budget -= Math.min(string.length, count);
    if (string.length > count) row.truncated = true;
    return string.slice(0, count);
  };
  const textContent = value => typeof value === 'string' ? value : Array.isArray(value)
    ? value.filter(block => ['text','input_text','inputText'].includes(block?.type) && typeof block.text === 'string').map(block => block.text).join('\n') : '';
  return items.flatMap((item, index) => {
    if (!item || typeof item !== 'object') return [];
    if (item.type === 'userMessage' || item.type === 'steeringUserMessage') {
      const steering = item.type === 'steeringUserMessage';
      if (steering && canonicalUsers.some(user =>
        (item.serverUserMessageId && user.id === item.serverUserMessageId) ||
        (item.clientUserMessageId && user.clientId === item.clientUserMessageId) ||
        (item.serverClientUserMessageId && user.clientId === item.serverClientUserMessageId))) return [];
      const input = steering ? item.input : item.content;
      const text = userText(input);
      const clientMessageId = steering ? item.serverClientUserMessageId || item.clientUserMessageId : item.clientId;
      const timestamp = item.startedAtMs || item.completedAtMs;
      return [{
        id: item.id || `${steering ? 'steer' : 'user'}:${index}`, type: 'user', text, files: messageFiles(text, input),
        ...(clientMessageId ? {clientMessageId} : {}),
        ...(Number.isSafeInteger(timestamp) && timestamp > 0 ? {startedAtMs:timestamp} : {}),
        ...(!steering && item.id && text.trim() && !text.trimStart().startsWith('<send_user_message_question_reply>') ? {editable:true} : {}),
      }];
    }
    if (item.type === 'agentMessage') {const text=item.text || (item.questions || []).map(q => q.title).join('\n\n');return [{ id: item.id || `message:${index}`, type: 'message', text, phase: item.phase, files:messageFiles(text) }];}
    if (item.type === 'plan' && typeof item.text==='string' && item.text.trim()) {
      return [{id:item.id||`plan:${index}`,type:'plan',text:item.text}];
    }
    if (item.type === 'reasoning') {
      const text = visibleSummary(item);
      return text ? [{id: item.id || 'summary:' + index, type: 'reasoningSummary', text}] : [];
    }
    if (item.type === 'contextCompaction' && (item.status === 'completed' || (!item.status && item.completedAtMs > 0))) {
      return [{id: item.id || 'compaction:' + index, type: 'contextCompaction'}];
    }
    if (!toolTypes.has(item.type)) return [];
    const row = { id: item.id || `tool:${index}`, type: 'tool', toolType: item.type,
      status: item.status || (item.type === 'functionCallOutput' ? 'completed' : ''),
      title: String(item.tool || item.name || ({ commandExecution: '执行命令', fileChange: '修改文件', webSearch: '搜索网页', imageView: '查看图片', imageGeneration: '生成图片' }[item.type]) || '工具调用').slice(0,120) };
    let input = item.command || item.arguments || item.query || item.path || '';
    if (item.type === 'imageView' && item.status !== 'failed' && item.status !== 'declined') {
      const image = fileReference(item.path);
      if (image?.kind === 'image') {
        row.files = [image];
        input = item.path;
      }
    }
    if (item.type === 'fileChange') {
      const changes = Array.isArray(item.changes) ? item.changes.filter(Boolean) : [];
      describeChanges(row, changes, clip, limit);
      input = changes.slice(0, 24).map(change => change.path).join('\n');
    }
    if (item.type === 'commandExecution' && typeof input === 'string') {
      row.command = input.replace(/^"?[^\r\n"]*\b(?:pwsh|powershell)(?:\.exe)?"?\s+(?:-\w+\s+)*?-Command\s+/i, '')
        .trim().replace(/^(['"])([\s\S]*)\1$/, '$2').slice(0, 180).replace(/\s+/g, ' ');
    }
    if (Number.isFinite(item.durationMs) && item.durationMs >= 0) row.durationMs = item.durationMs;
    row.input = clip(input, limit, row);
    const output = item.aggregatedOutput ?? textContent(item.contentItems);
    row.output = clip(output || textContent(item.output) || textContent(item.result?.content) || item.error?.message || '', limit, row);
    if (Number.isInteger(item.exitCode)) row.exitCode = item.exitCode;
    return [row];
  });
}
