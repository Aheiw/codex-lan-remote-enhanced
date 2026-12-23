import { createHash } from 'node:crypto';

const frozenTurnDigests = new WeakMap();

function digestTurn(turn) {
  if (turn && typeof turn === 'object' && Object.isFrozen(turn)) {
    const cached = frozenTurnDigests.get(turn);
    if (cached !== undefined) return cached;
    const digest = createHash('sha256').update(JSON.stringify(turn)).digest('hex');
    frozenTurnDigests.set(turn, digest);
    return digest;
  }
  return createHash('sha256').update(JSON.stringify(turn)).digest('hex');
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
      turns:(thread.turns||[]).slice(-1).map(({id,status,startedAtMs,failureReason})=>({id,status,startedAtMs,failureReason}))
    };
  });
}

// Keep only digests per authorized session, never copies of chat bodies.
export function mobileStateWindow(threads, previous, version, after) {
  const delta = !!previous && String(previous.version) === after;
  const signatures = new Map();
  const taskVersions = new Map();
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
      const digest = digestTurn(turn);
      threadSignatures.set(turn.id, digest);
      if (!delta || prevThreadSignatures?.get(turn.id) !== digest) turns.push(turn);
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
  return { payload: { sync: delta ? 'delta' : 'full', ...(delta ? { baseVersion: previous.version } : {}), threads: rows }, baseline: { version, signatures, taskVersions } };
}
