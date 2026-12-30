import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdir, readdir, rename, symlink, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {computerFixture} from './computer-fixture.mjs';
import {approveWorkspaceRoot, WorkspaceCreator} from '../server/workspace-creator.mjs';

async function setup(t) {
  const base = await computerFixture(t), root = path.join(base, 'Projects');
  await mkdir(root);
  const grant = await approveWorkspaceRoot(root);
  const calls = [];
  const client = {
    async runSession(_client, _label, perform) {
      return perform(async (method, params) => {
        calls.push({method,params});
        return {project:{id:'native',...params}};
      });
    },
  };
  const creator = new WorkspaceCreator(client, grant);
  const input = {rootId:grant.id, name:'Notes 2026'};
  return {base, root, creator, calls, client, input};
}

test('desktop approval grants one existing local directory, not a path supplied by the phone', async t => {
  const {root,creator,input,calls} = await setup(t);
  assert.deepEqual(creator.root, {id:input.rootId, name:'Projects'});
  await assert.rejects(creator.create(input), {status:403});
  await assert.rejects(creator.create({...input, rootId:root}, () => true), {status:403});
  await assert.rejects(creator.create({...input, path:root}, () => true), {status:400});
  assert.deepEqual(await readdir(root), []);
  assert.deepEqual(await creator.create(input, () => true), {nativeId:'native'});
  assert.deepEqual(await readdir(root), [input.name]);
  assert.equal(calls.length, 1);
  const [{method,params}] = calls;
  assert.equal(method, 'project/create');
  assert.match(params.idempotencyKey, /^[a-f0-9-]{36}$/);
  assert.deepEqual(params, {idempotencyKey:params.idempotencyKey, name:input.name, roots:[{path:path.join(root,input.name)}]});
  await assert.rejects(creator.create(input, () => true), {status:409});
  assert.equal(calls.length, 1);
});

test('only an immutable desktop approval can construct a writer', async t => {
  const {root,client} = await setup(t);
  const grant = await approveWorkspaceRoot(root);
  assert.ok(Object.isFrozen(grant));
  assert.throws(() => new WorkspaceCreator(client, {...grant}), {status:409});
  assert.throws(() => new WorkspaceCreator(client, JSON.parse(JSON.stringify(grant))), {status:409});
});

test('a replacement while registering a project invalidates its receipt', async t => {
  const {root,client,creator,input} = await setup(t);
  const target = path.join(root,input.name);
  client.runSession = (_client, _label, perform) => perform(async (_method, params) => {
    await rename(target, path.join(root, 'original'));
    await mkdir(target);
    return {project:{id:'native',...params}};
  });
  await assert.rejects(creator.create(input, () => true), {status:409, directoryCreated:true});
});

test('workspace names are single portable components and never select existing files or folders', async t => {
  const {root,creator,input,calls} = await setup(t);
  for (const name of [null, 1, true, '', '.', '..', '.hidden', 'a/b', 'b\\c', 'D:dir', 'a:b', ' x', 'x ', 'x.',
    'CoN', 'aux.txt', 'COM1 .notes', 'lpt\u00b2', 'conout$', 'secret', 'AppData', 'CodexLAN', 'private_key',
    'my-tokens.txt', 'a\0b', 'a\nb', 'x\u202ey', '\udc00', 'a'.repeat(81)]) {
    await assert.rejects(creator.create({...input,name}, () => true), {status:400});
  }
  await writeFile(path.join(root, 'existing'), 'unchanged');
  await assert.rejects(creator.create({...input,name:'existing'}, () => true), {status:409});
  assert.deepEqual(await readdir(root), ['existing']);
  assert.deepEqual(calls, []);
});

test('workspace enrollment rejects missing, aliased and replaced roots', async t => {
  const {base,root,creator,input,calls} = await setup(t);
  for (const name of ['.hidden','CodexLAN','AppData','auth','project-credentials']) {
    const directory = path.join(base,name);
    await mkdir(directory);
    await assert.rejects(approveWorkspaceRoot(directory),{status:409});
  }
  const original = path.join(base, 'Original');
  for (const target of ['', 'relative', path.parse(base).root, original, '\\\\host\\share', path.join(base,'.hidden')]) {
    await assert.rejects(approveWorkspaceRoot(target), {status:409});
  }
  await rename(root,original);
  await symlink(original,root,process.platform === 'win32' ? 'junction' : 'dir');
  await assert.rejects(approveWorkspaceRoot(root), {status:409});
  await assert.rejects(creator.create(input, () => true), {status:409});
  await rename(root,path.join(base,'Link'));
  await mkdir(root);
  await assert.rejects(creator.create(input, () => true), {status:409});
  assert.deepEqual(await readdir(original), []);
  assert.deepEqual(await readdir(root), []);
  assert.deepEqual(calls, []);
});

test('revocation during desktop startup stops mkdir and concurrent work cannot start a second session', async t => {
  const {root,client,creator,input,calls} = await setup(t);
  let allowed = true;
  const ready = Promise.withResolvers(), start = client.runSession;
  client.runSession = async (...args) => { await ready.promise; return start(...args); };
  const pending = creator.create(input, () => allowed);
  await assert.rejects(creator.create({...input,name:'other'}, () => allowed), {status:429});
  allowed = false;
  ready.resolve();
  await assert.rejects(pending, {status:403});
  assert.deepEqual(await readdir(root), []);
  assert.deepEqual(calls, []);
});

test('revocation after mkdir retains the directory without registering it', async t => {
  const {root,creator,input,calls} = await setup(t);
  let checks = 0;
  await assert.rejects(creator.create(input, () => ++checks < 3), {status:409, message:/勿重复创建/});
  assert.deepEqual(await readdir(root), [input.name]);
  assert.deepEqual(calls, []);
});

test('unconfirmed project creation never returns desktop details or reuses a partial directory', async t => {
  const {base,root,client,creator,input} = await setup(t);
  let writes = 0;
  for (const kind of ['lost','wrong-root','wrong-name','missing-id','revoked']) {
    let allowed = true;
    client.runSession = async (_client, _label, perform) => perform(async (_method, params) => {
      writes++;
      if (kind === 'lost') throw Error(base);
      if (kind === 'revoked') allowed = false;
      return {project:{id:kind === 'missing-id' ? '' : 'native', name:kind === 'wrong-name' ? 'other' : params.name,
        roots:kind === 'wrong-root' ? [{path:base}] : params.roots}};
    });
    const next = {...input,name:kind};
    await assert.rejects(creator.create(next, () => allowed), error =>
      error.status === 409 && error.message.includes('勿重复创建') && !error.message.includes(base));
    await assert.rejects(creator.create(next, () => true), {status:409, message:/已存在/});
  }
  assert.equal(writes, 5);
  assert.equal((await readdir(root)).length, 5);
});
