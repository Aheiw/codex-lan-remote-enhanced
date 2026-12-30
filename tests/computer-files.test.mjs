import test from 'node:test';
import assert from 'node:assert/strict';
import { truncateSync } from 'node:fs';
import { mkdir, readFile, readdir, rename, writeFile, rm } from 'node:fs/promises';
import { computerFixture } from './computer-fixture.mjs';
import { join, parse } from 'node:path';
import { ComputerFiles } from '../server/computer-files.mjs';
import { UploadStore } from '../server/upload-store.mjs';
import { attachmentInput } from '../server/attachment-input.mjs';
import { messageFiles, openChatFile } from '../server/chat-files.mjs';

test('computer file picker lists desktop and drive roots, then browses folders with scoped IDs', async t => {
  const root = await computerFixture(t);
  const desktop = join(root, 'Desktop');
  const drive = join(root, 'Drive');
  const folder = join(desktop, '资料');
  await mkdir(folder, { recursive: true });
  await mkdir(drive);
  await mkdir(join(desktop, 'CodexLAN'));
  await writeFile(join(desktop, 'readme.txt'), 'desktop file');
  await writeFile(join(folder, 'report.md'), 'report');
  await writeFile(join(folder, '.hidden'), 'private');

  const files = new ComputerFiles({
    rootProvider: async () => [
      { name: '桌面', path: desktop },
      { name: 'D:', path: drive },
    ],
  });
  const roots = await files.list('phone-a:chat-a');
  assert.deepEqual(roots.entries.map(row => row.name), ['桌面', 'D:']);

  const desktopEntry = roots.entries[0];
  const desktopRows = await files.list('phone-a:chat-a', undefined, desktopEntry.id);
  assert.deepEqual(desktopRows.entries.map(row => row.name), ['资料', 'readme.txt']);
  const folderEntry = desktopRows.entries[0];
  const folderRows = await files.list('phone-a:chat-a', undefined, folderEntry.id);
  assert.deepEqual(folderRows.entries.map(row => row.name), ['report.md']);
  assert.equal((await files.list('phone-a:chat-a',undefined,folderEntry.id,0,'REPORT')).entries.length,1);
  assert.equal((await files.list('phone-a:chat-a',undefined,folderEntry.id,0,'missing')).entries.length,0);
  const entry=folderRows.entries[0];
  assert.equal((await files.download('phone-a:chat-a',entry.id)).name,'report.md');
  await assert.rejects(files.download('phone-b:chat-a',entry.id),{status:403});

  await assert.rejects(files.list('phone-b:chat-a', undefined, folderEntry.id), { status: 403 });
});

test('computer file searches filter private entries before sorting and paging', async t => {
  const root = await computerFixture(t);
  const names = Array.from({ length: 101 }, (_, i) => `Report${i + 1}.md`);
  const excluded = ['.report.md', 'report-auth.txt', 'report.local.json', 'report.bin', 'other.md'];
  await mkdir(join(root, 'Report0'));
  await mkdir(join(root, 'report-secret'));
  await Promise.all([...names, ...excluded].map(name => writeFile(join(root, name), '')));

  const files = new ComputerFiles({ rootProvider: async () => [{ name: '桌面', path: root }] });
  const scope = 'phone-a:chat-a';
  const [folder] = (await files.list(scope)).entries;
  const page = offset => files.list(scope, null, folder.id, offset, '  rEpOrT ', true);
  const first = await page(0);
  assert.equal(first.entries.length, 100);
  assert.equal(first.next, 100);
  const last = await page(first.next);
  assert.equal(last.next, undefined);
  assert.deepEqual([...first.entries, ...last.entries].map(row => row.name), ['Report0', ...names.reverse()]);
  assert.equal((await files.list(scope, null, folder.id, 0, '   ')).entries[1].name, 'other.md');
});

test('computer file attachment cancels its source stream and closes the source file', async t => {
  const root = await computerFixture(t);
  const desktop = join(root, 'Desktop');
  const source = join(desktop, 'large.txt');
  await mkdir(desktop);
  await writeFile(source, Buffer.alloc(1024 * 1024, 42));

  const files = new ComputerFiles({ rootProvider: async () => [{ name: '桌面', path: desktop }] });
  const [desktopEntry] = (await files.list('phone-a:chat-a')).entries;
  const [fileEntry] = (await files.list('phone-a:chat-a', undefined, desktopEntry.id)).entries;
  let cancelStream;
  let releaseReader;
  let bytesRead = 0;
  let signalFirstChunk;
  const firstChunk = new Promise(resolve => { signalFirstChunk = resolve; });
  const store = {
    async receive(stream, options) {
      cancelStream = options.cancelStream;
      let paused = false;
      for await (const chunk of stream) {
        bytesRead += chunk.length;
        if (!paused) {
          paused = true;
          signalFirstChunk();
          await new Promise(resolve => { releaseReader = resolve; });
        }
      }
    },
  };

  const attaching = files.attach('phone-a:chat-a', fileEntry.id, store, {
    session: 'phone-a', threadId: 'chat-a', key: 'computer-file-cancel-operation-001',
  });
  await firstChunk;
  assert.equal(typeof cancelStream, 'function');
  assert.ok(bytesRead < 1024 * 1024);
  const cancelled = assert.rejects(attaching, error => error.status === 409 || error.code === 'ERR_STREAM_PREMATURE_CLOSE');
  cancelStream();
  releaseReader();
  await cancelled;

  await rm(source);
});

async function attachmentFixture(t, bytes) {
  const root = await computerFixture(t);
  const source = join(root, 'snapshot.zip');
  await writeFile(source, bytes);
  const files = new ComputerFiles({ rootProvider: async () => [{ name: '桌面', path: root }] });
  const scope = 'phone-a:chat-a';
  const [folder] = (await files.list(scope)).entries;
  const [file] = (await files.list(scope, null, folder.id)).entries;
  const store = new UploadStore(join(root, 'uploads'));
  const attach = authorized => files.attach(scope, file.id, store, {
    session: 'phone-a', threadId: 'chat-a', key: 'computer-file-snapshot-001', authorized,
  });
  return { source, store, attach };
}

test('computer file copies preserve a short tail and verify the content again on retry', async t => {
  const bytes = Buffer.concat([Buffer.alloc(512 * 1024, 1), Buffer.alloc(512 * 1024, 2), Buffer.from('tail')]);
  const { source, store, attach } = await attachmentFixture(t, bytes);
  const draft = await attach();
  assert.equal(draft.size, bytes.length);
  assert.deepEqual(await attach(), draft);
  await writeFile(source, Buffer.alloc(bytes.length, 3));
  await assert.rejects(attach(), { status: 409 });
  assert.equal(store.records.size, 1);
  assert.deepEqual(await readFile(store.records.get(draft.id).path), bytes);
});

test('revoked and truncated computer file copies release the slot and allow an empty retry', async t => {
  const { source, store, attach } = await attachmentFixture(t, Buffer.alloc(2 * 1024 * 1024, 7));
  let checks = 0;
  await assert.rejects(attach(() => ++checks === 1), { status: 401 });
  await assert.rejects(attach(() => {
    truncateSync(source);
    return true;
  }), { status: 409 });
  await assert.rejects(attach(() => false), { status: 401 });
  assert.equal(store.activeUploads, 0);
  assert.equal(store.inflight.size, 0);
  assert.equal(store.records.size, 0);
  assert.deepEqual(await readdir(store.root), []);
  const empty = await attach();
  assert.equal(empty.size, 0);
  assert.equal((await readFile(store.records.get(empty.id).path)).length, 0);
});

test('folder references survive restarts, remain scoped and never copy or remove source content', async t => {
  const root = await computerFixture(t);
  const desktop = join(root, 'Desktop');
  const target = join(desktop, '测试 100%.png');
  await mkdir(target, {recursive:true});
  await writeFile(join(target,'original.md'), 'kept');
  const files = new ComputerFiles({rootProvider:async () => [
    {name:'桌面',path:desktop}, {name:'父目录',path:root}, {name:'磁盘',path:parse(root).root},
  ]});
  const scope = 'phone-a:chat-a';
  const options = {session:'phone-a', threadId:'chat-a', key:'computer-folder-key-001'};
  const store = new UploadStore(join(root,'uploads'));
  const [shortcut, parent, drive] = (await files.list(scope)).entries;
  assert.equal(shortcut.selectable,true);
  assert.equal(drive.selectable,false);
  await assert.rejects(files.attach(scope,drive.id,store,options), {status:403});
  const alias = (await files.list(scope,null,parent.id)).entries.find(row=>row.name==='Desktop');
  assert.equal(alias.id,shortcut.id);
  const [folder] = (await files.list(scope,null,shortcut.id)).entries;
  assert.equal(folder.selectable,true);
  await assert.rejects(files.attach('phone-b:chat-a',folder.id,store,options),{status:403});
  await assert.rejects(files.attach(scope,folder.id,store,{...options,authorized:()=>false}),{status:401});
  const draft = await files.attach(scope,folder.id,store,options);
  assert.deepEqual(await files.attach(scope,folder.id,store,options),draft);
  await assert.rejects(files.attach(scope,shortcut.id,store,options),{status:409});
  assert.equal(draft.path,undefined);
  assert.equal(draft.kind,'directory');
  assert.deepEqual(await readdir(join(store.root,draft.id)),['metadata.json']);
  const restored = new UploadStore(store.root);
  await assert.rejects(restored.resolve([draft.id],'phone-b','chat-a'),{status:403});
  await assert.rejects(restored.resolve([draft.id],'phone-a','chat-b'),{status:403});
  const resolve = () => restored.resolve([draft.id],'phone-a','chat-a');
  await writeFile(join(target,'added.md'),'new');
  const input = attachmentInput('看一下',await resolve());
  assert.equal(input.length,1);
  const refs = messageFiles(input[0].text,input);
  assert.equal(refs.length,1);
  assert.equal(refs[0].kind,'directory');
  assert.equal(refs[0].path,target);
  await assert.rejects(openChatFile(refs[0]),{status:403});
  const moved = join(desktop,'新位置');
  await rename(target,moved);
  await assert.rejects(resolve(),{status:409});
  await mkdir(target);
  await assert.rejects(resolve(),{status:409});
  assert.deepEqual(await restored.discard(draft.id,'phone-a','chat-a'),{removed:true});
  assert.equal(await readFile(join(moved,'original.md'),'utf8'),'kept');
  assert.deepEqual(await readdir(target),[]);
  const fresh = await files.attach(scope,folder.id,restored,options);
  const metadata = join(store.root,fresh.id,'metadata.json');
  await writeFile(metadata,JSON.stringify({...JSON.parse(await readFile(metadata,'utf8')),createdAt:0}));
  const expired = new UploadStore(store.root);
  await assert.rejects(expired.resolve([fresh.id],'phone-a','chat-a'),{status:403});
  assert.deepEqual(await readdir(target),[]);
});
