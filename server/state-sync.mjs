import { createHash, hash } from 'node:crypto';

const fullTurns = new WeakMap(), compactTurns = new WeakMap();
const metadataTurns = new WeakMap();

function backgroundTurn(turn) {
  const cached = metadataTurns.get(turn);
  if (cached) return cached;
  const { id, status, startedAtMs, failureReason } = turn;
  const summary = { id, status, startedAtMs, failureReason };
  if (Object.isFrozen(turn)) metadataTurns.set(turn, Object.freeze(summary));
  return summary;
}

export function prioritizeThreads(threads,selectedId){
  const id=selectedId||threads[0]?.id;
  return [...threads].sort((a,b)=>(b.id===id?1:0)-(a.id===id?1:0)).map(thread=>{
    if(thread.id===id){
      const source=thread.turns||[];
      const turns=source.slice(-5);
      return {
        ...thread,
        metadataOnly:false,
        turns,
        ...(source.length>turns.length ? { historyPartial:true } : {}),
      };
    }
    return {
      ...thread,
      metadataOnly:true,
      tasks:undefined,
      turns:thread.turns?.length ? [backgroundTurn(thread.turns.at(-1))] : []
    };
  });
}

// Only omit the legacy array when every string can be reconstructed verbatim.
function compactReplies(turn) {
  const replies = turn.agentMessages;
  if (!Array.isArray(replies) || !replies.length || !Array.isArray(turn.timeline)) return turn;
  let index = 0;
  for (const item of turn.timeline) {
    if (item?.type !== 'message') continue;
    if (typeof item.text !== 'string' || item.text !== replies[index++]) return turn;
  }
  return index === replies.length ? { ...turn, agentMessages: undefined, repliesFromTimeline: index } : turn;
}

// A fixed boundary also handles edits to the last few characters of a live reply.
// Index UTF-16 code units on both platforms, but only hash complete Unicode text.
function replyTail(turn) {
  if (!turn.repliesFromTimeline || turn.status !== 'inProgress') return;
  const last = turn.timeline.at(-1);
  if (last?.type !== 'message' || typeof last.id !== 'string' || !last.id || last.text.length < 4096
      || last.text.length > 262144 || !last.text.isWellFormed()) return;
  let length = last.text.length - last.text.length % 4096;
  if (last.text.charCodeAt(length - 1) >= 0xd800 && last.text.charCodeAt(length - 1) <= 0xdbff) length--;
  const prefix = last.text.slice(0, length);
  const sha256 = createHash('sha256').update(prefix).digest('hex');
  const timeline = turn.timeline.slice();
  timeline[timeline.length - 1] = { ...last, text: last.text.slice(length) };
  return { ...turn, timeline, replyPrefix: { length, sha256 } };
}

function encodeTurn(turn, timelineReplies) {
  const cache = Object.isFrozen(turn) ? (timelineReplies ? compactTurns : fullTurns) : null;
  const cached = cache?.get(turn);
  if (cached) return cached;
  const value = timelineReplies ? compactReplies(turn) : turn;
  if (cache && value !== turn) Object.freeze(value);
  const tail = value !== turn ? replyTail(value) : undefined;
  const result = { value, tail, digest: hash('sha256', JSON.stringify(tail ?? value), 'hex') };
  cache?.set(turn, result);
  return result;
}

// This proof belongs to one open stream. A reconnect starts with a normal v2 frame.
// Exclude only the new revision and the live body. Any other change (including
// attachments, an edit of a tool row or a new approval) needs the ordinary delta.
export function compactLiveReply(thread, payload, prior) {
  const turn = thread?.turns?.at(-1);
  const item = turn?.timeline?.at(-1);
  if (!thread?.ready || !thread.historyReady || thread.metadataOnly || thread.ownerPending || thread.historyPending
      || thread.approvals?.length || thread.questions?.length || !Number.isSafeInteger(thread.revision)
      || !turn?.id || turn.status !== 'inProgress' || thread.activeTurnId !== turn.id
      || item?.type !== 'message' || typeof item.id !== 'string' || !item.id || typeof item.text !== 'string'
      || !item.text || item.text.length > 262144 || !item.text.isWellFormed()) return;
  const row = payload.threads[0];
  const live = row.turns.at(-1);
  if (live?.id !== turn.id || !live.repliesFromTimeline) return;
  const timeline = live.timeline.slice();
  timeline[timeline.length - 1] = { ...item, text:undefined };
  const shape = hash('sha256', JSON.stringify([
    { ...thread, revision:undefined, turns:thread.turns.map(t => t.id), tasks:thread.tasks?.version ?? thread.tasks },
    { ...live, replyPrefix:undefined, timeline },
  ]), 'hex');
  const text = item.text;
  if (prior?.shape === shape && payload.sync === 'delta' && row.turns.length === 1
      && thread.revision > prior.revision && text.length > prior.length && text.length - prior.length <= 4096
      && hash('sha256', text.slice(0, prior.length), 'hex') === prior.sha256) {
    payload.threads[0] = { id:thread.id, revision:thread.revision, replyAppend:{
      base:prior.revision, turn:turn.id, id:item.id, length:prior.length, sha256:prior.sha256, text:text.slice(prior.length),
    } };
  }
  return {shape, revision:thread.revision, length:text.length, sha256:hash('sha256', text, 'hex')};
}

// Keep only digests per authorized session, never copies of chat bodies.
export function mobileStateWindow(threads, previous, version, after, timelineReplies = false, prefixMin = 0) {
  if (prefixMin === true) prefixMin = 8192;
  const delta = !!previous && String(previous.version) === after;
  const signatures = new Map();
  const taskVersions = new Map();
  let livePrefix;
  const rows = threads.map(thread => {
    const prevThreadSignatures = delta ? previous.signatures.get(thread.id) : undefined;
    let threadSignatures = signatures.get(thread.id);
    if (!threadSignatures) {
      threadSignatures = new Map();
      signatures.set(thread.id, threadSignatures);
    }
    const turns = [];
    const taskVersion=thread.tasks?.version;
    if(taskVersion)taskVersions.set(thread.id,taskVersion);
    const sameTasks=delta && taskVersion && previous.taskVersions?.get(thread.id)===taskVersion;
    const sourceTurns = thread.turns || [];
    for (const turn of sourceTurns) {
      const { value, tail, digest } = encodeTurn(turn, timelineReplies);
      threadSignatures.set(turn.id, digest);
      const live = prefixMin && tail && value.timeline.at(-1).text.length >= prefixMin && !thread.metadataOnly
        && thread === threads[0] && turn === sourceTurns.at(-1) && (thread.activeTurnId ?? turn.id) === turn.id;
      if (live) livePrefix = JSON.stringify([thread.id, turn.id, tail.timeline.at(-1).id, tail.replyPrefix]);
      if (!delta || prevThreadSignatures?.get(turn.id) !== digest) {
        turns.push(live && delta && previous.livePrefix === livePrefix ? tail : value);
      }
    }
    const hasAuthoritativeOrder = !thread.metadataOnly
      && !thread.historyPartial
      && (thread.historyReady || (thread.ready !== false && !('historyReady' in thread)) || (sourceTurns.length > 0 && thread.historyReady !== false));
    return {
      ...thread,
      ...(sameTasks?{tasks:undefined,tasksUnchanged:true}:{}),
      turns,
      ...(thread.historyPartial ? { historyPending:true, recentTurnOrder:sourceTurns.map(turn=>turn.id) } : {}),
      ...(hasAuthoritativeOrder ? { turnOrder: sourceTurns.map(turn => turn.id) } : {})
    };
  });
  return { payload: { sync: delta ? 'delta' : 'full', ...(delta ? { baseVersion: previous.version } : {}), threads: rows }, baseline: { version, signatures, taskVersions, livePrefix } };
}
