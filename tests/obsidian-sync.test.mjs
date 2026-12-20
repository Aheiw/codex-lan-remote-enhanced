import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,mkdir,writeFile,readFile,rm,readdir} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {configureVault,liveSyncOptions} from '../scripts/configure-obsidian-sync.mjs';

test('LiveSync tuning retains existing profiles, queues edits and preserves conflict revisions',async t=>{
  const root=await mkdtemp(join(tmpdir(),'sync-options-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const folder=join(root,'.obsidian','plugins','obsidian-livesync');
  await mkdir(folder,{recursive:true});
  const config=join(folder,'data.json');
  await writeFile(config,JSON.stringify({liveSync:true,profile:'keep-me',syncIgnoreRegEx:'^existing',resolveConflictsByNewerFile:true}));
  assert.equal(await configureVault(root),true);
  assert.equal(await configureVault(root),false);
  const saved=JSON.parse(await readFile(config));
  assert.equal(saved.profile,'keep-me');
  assert.equal(saved.resolveConflictsByNewerFile,false);
  assert.equal(saved.writeDocumentsIfConflicted,false);
  assert.equal(saved.batchSaveInLiveSync,true);
  const filters=saved.syncIgnoreRegEx.split('|[]|').map(pattern=>new RegExp(pattern));
  for(const file of ['existing','a.tmp','.obsidian/workspace-mobile.json','sub/.cache/image','notes/a.md~']){
    assert.ok(filters.some(filter=>filter.test(file)));
  }
  assert.ok(!filters.some(filter=>filter.test('sub/笔记.md')));
  const backup=(await readdir(folder)).find(f=>f.endsWith('.bak'));
  assert.doesNotMatch(await readFile(join(folder,backup),'utf8'),/keep-me/);
  assert.throws(()=>liveSyncOptions({liveSync:false}));
});
