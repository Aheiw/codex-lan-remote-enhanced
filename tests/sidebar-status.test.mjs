import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp, writeFile, rm} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {setTimeout as delay} from 'node:timers/promises';
import createBridge from '../integrations/codexpp-live-bridge/backend.mjs';
import {ModernDesktopClient} from '../server/modern-desktop.mjs';

test('slow status-only reads survive one sidebar refresh and cannot cross sessions',async t=>{
  const client = new ModernDesktopClient();
  t.after(()=>client.close());
  client.initialized=client.statusOnlyAvailable=true;
  const requests=[];
  client.http=async (path,body,options)=>{
    assert.equal(path,'/rpc');
    assert.equal(body.statusOnly,true);
    assert.ok(options.timeoutMs>5000);
    return new Promise(resolve=>requests.push(type=>resolve({result:{thread:{id:body.params.threadId,status:{type}}}})));
  };
  assert.equal(await client.threadStatus('slow'),undefined);
  requests[0]('active');
  await delay(0);
  assert.equal(await client.threadStatus('slow'),true);
  assert.equal(requests.length,1);
  const second=client.threadStatus('slow'),concurrent=client.threadStatus('slow');
  assert.equal(requests.length,2);
  requests[1]('idle');
  assert.deepEqual(await Promise.all([second,concurrent]),[false,false]);
  const gone=client.threadStatus('gone');
  client.close();
  requests[2]('active');
  assert.equal(await gone,undefined);
  assert.equal(client.statusReads.size,0);
});

test('status-only bridge reads require authorization, omit bodies and never grant commands', async t => {
  const root = await mkdtemp(join(tmpdir(),'codex-lan-sidebar-'));
  await writeFile(join(root,'config.local.json'),JSON.stringify({threads:[{id:'allowed'}]}));
  const bridge = await createBridge({root});
  const client = new ModernDesktopClient({descriptorPath:join(root,'secrets','live-bridge.local.json')});
  t.after(async () => {
    client.close();
    await bridge.dispose();
    await rm(root,{recursive:true,force:true});
  });
  bridge.exchange({ready:true});
  await client.connect();
  assert.equal(client.statusOnlyAvailable,true);
  const read = (threadId,method='thread/read') => client.http('/rpc',{
    method,statusOnly:true,params:{threadId,includeTurns:true,other:'not allowed'}
  },{timeoutMs:2000,extraTimeoutMs:0});
  await assert.rejects(read('private'),{status:409});
  await assert.rejects(read('allowed','thread/resume'),{status:409});
  const response = read('allowed');
  let work;
  for (let i=0; i<100; i++) {
    await delay(5);
    work = bridge.exchange({ready:true});
    if (work.commands.length) break;
  }
  assert.deepEqual(work.watched,[]);
  assert.equal(work.commands.length,1);
  const [command] = work.commands;
  assert.equal(command.method,'thread/read');
  assert.deepEqual(command.params,{threadId:'allowed',includeTurns:false});
  bridge.exchange({ready:true,results:[{id:command.id,result:{
    thread:{id:'allowed',status:{type:'active',extra:'hidden'},turns:['hidden']},model:'hidden'
  }}]});
  assert.deepEqual(await response,{result:{thread:{id:'allowed',status:{type:'active'}}}});
  await assert.rejects(client.rpc('thread/read',{threadId:'allowed'}),{status:409});
});
