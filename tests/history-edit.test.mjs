import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';
import {attachmentInput} from '../server/attachment-input.mjs';

const script = readFileSync(new URL('../integrations/codexpp-live-bridge/renderer.js', import.meta.url), 'utf8');
const user = (id, text, files) => ({id, type:'userMessage', content:attachmentInput(text,files)});
const command = {threadId:'chat', turnId:'t', latestTurnId:'last', messageId:'u', text:'edited'};

test('large-turn fallback describes the last reply without forwarding its content',()=>{
  const context={codexPlus:{extension:register=>register({})}};
  runInNewContext(script.replace('ctx.effect(()=>','globalThis.small=smallResult;return;ctx.effect(()=>'),context);
  const text='x'.repeat(405000);
  const {data}=context.small('thread/turns/list',{data:[{id:'t',status:'completed',items:[
    {id:'first',type:'agentMessage',text:'draft'},{id:'last',type:'agentMessage',text},{id:'tool',type:'commandExecution'},
  ]}]});
  assert.deepEqual(JSON.parse(JSON.stringify(data)),[{id:'t',status:'completed',localItems:true,itemCount:3,replyId:'last',replyLength:text.length}]);
  const [precise]=context.small('thread/turns/list',{data:[{id:'t',status:'completed',startedAt:10,
    turnStartedAtMs:10100,items:[{id:'last',type:'agentMessage',text}]}]}).data;
  assert.equal(precise.turnStartedAtMs,10100);
  assert.equal(precise.items,undefined);
});

function fixture({users=[user('u','old')], cached, busy=false, queued=false, tip='last', failAt}={}) {
  const writes = [];
  const owner = {
    hasLocalHistorySubscription: () => !!cached,
    getLoadedConversationHistory: () => ({turns:[{turnId:'t',params:{input:cached}}]}),
    editLastUserTurn: (id, params) => writes.push(['edit',params]),
    async sendRequest(method, params) {
      assert.equal(params.threadId, 'chat');
      if (method === 'thread/queue/list') return {data:queued ? [{}] : []};
      if (method === 'thread/read') return {thread:{status:{type:busy ? 'active' : 'idle'}}};
      if (method === 'thread/turns/list') return {data:params.limit === 1 ? [{id:tip}] :
        [{id:'last',items:[]},{id:'t',items:users}]};
      writes.push([method,structuredClone(params)]);
      if (method === failAt) throw Error('interrupted');
    },
  };
  // Load the same closure the desktop registers without starting its polling loop.
  const context = {crypto, codexPlus:{extension:register => register({})}};
  runInNewContext(script.replace('ctx.effect(()=>',
    `watched.add('chat');globalThis.edit = editHistory;globalThis.events = outgoing;return;ctx.effect(()=>`),context);
  return {writes, events:context.events, edit:patch => context.edit(owner,{...command,...patch})};
}

test('a cached plain user message uses the native desktop editor with the earlier turn selected',async () => {
  const f=fixture({cached:user('u','old').content});
  assert.equal((await f.edit()).accepted,true);
  assert.equal(f.writes.length,1);
  const [[method,params]]=f.writes;
  assert.equal(method,'edit');
  assert.equal(params.message,'edited');
  assert.equal(params.turnId,'t');
  assert.equal(params.allowEarlierMessages,true);
});

test('long history edits reach both native and reconstructed inputs unchanged', async () => {
  const text = '  ' + '文\u{20000}\n'.repeat(8000) + '尾部\r\n';
  for (const cached of [undefined, user('u','old').content]) {
    const f = fixture({cached});
    await assert.rejects(f.edit({text:' '.repeat(16001)}), /参数无效/);
    assert.equal(f.writes.length,0);
    await f.edit({text});
    assert.equal(cached ? f.writes[0][1].message : f.writes[1][1].input[0].text, text);
  }
});

test('editing attachment requests or a follow-up retains earlier input and original image and folder references',async () => {
  const files=[{kind:'directory',name:'folder',path:'D:/folder'},{kind:'image',name:'a.png',path:'D:/a.png'}];
  const target=user('u','old',files);
  for(const previous of [[],[user('one','prefix')]]) {
    const f=fixture({users:[...previous,target,user('later','drop')],cached:target.content});
    await f.edit();
    assert.deepEqual(f.writes.map(([method])=>method),['thread/revert','turn/start']);
    assert.deepEqual(f.writes[0][1],{threadId:'chat',beforeTurnId:'t'});
    const start=f.writes[1][1];
    assert.equal(start.turnTrigger,'edit_user_message');
    assert.deepEqual(start.input.slice(0,previous.length),previous.flatMap(row=>row.content));
    assert.equal(start.input.at(-2).text,attachmentInput('edited',files)[0].text);
    assert.deepEqual(start.input.at(-1),target.content.at(-1));
    assert.equal(f.events.at(-1).method,'lan/refresh');
    assert.equal(f.events.at(-1).params.historyReplaced,true);
  }
  const quoted=fixture({users:[user('u','sample\n# Files mentioned by the user:\n## My request:\nexample')]});
  await quoted.edit();
  assert.equal(quoted.writes[1][1].input[0].text,'edited');
});

test('busy, queued, changed, stale and unchanged targets are refused before replacement',async () => {
  for (const [options,patch] of [[{busy:true}],[{queued:true}],[{tip:'new'}],[{},{messageId:'gone'}],[{},{text:'old'}]]) {
    const f=fixture(options);
    await assert.rejects(f.edit(patch),/工作|排队|找不到|变化/);
    assert.equal(f.writes.length,0);
  }
});

test('interrupted replacement refreshes the desktop once and never retries a write',async () => {
  for (const failAt of ['thread/revert','turn/start']) {
    const f=fixture({failAt});
    await assert.rejects(f.edit(),failAt==='thread/revert' ? /interrupted/ : /已退回/);
    assert.deepEqual(f.writes.map(([name])=>name),failAt==='thread/revert' ? [failAt] : ['thread/revert',failAt]);
    assert.equal(f.events.length,1);
    assert.equal(f.events[0].method,'lan/refresh');
  }
});
