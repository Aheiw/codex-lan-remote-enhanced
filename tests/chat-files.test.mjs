import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, mkdir, rm, symlink } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileReference, messageFiles, findChatFile, readChatFile, openChatFile } from '../server/chat-files.mjs';
import { turnTimeline } from '../server/turn-timeline.mjs';

test('desktop download links, escaped paths and line links resolve to the same scoped Windows file',()=>{
  const files=messageFiles('[下载](</C:/我的 目录/build+15.apk>) [同一个](/C%3A/我的%20目录/build+15.apk)');
  assert.equal(files.length,1);
  assert.equal(files[0].path,'C:\\我的 目录\\build+15.apk');
  assert.equal(files[0].id,fileReference('C:/我的 目录/build+15.apk').id);
  assert.equal(fileReference('/D:/app/test.java:12:2').id,fileReference('D:/app/test.java').id);
  assert.equal(fileReference('file:///C:/a%20b/test.apk').id,fileReference('C:/a b/test.apk').id);
  for(const target of ['/C:/secrets/private.txt','/C:/a:extra.txt','/C:%2F.ssh%2Fkey.txt','/%5Cserver/share/a.apk','//C:/a.apk'])assert.equal(fileReference(target),null);
});

test('Codex file citations become deduplicated file cards and retain path restrictions',()=>{
  const text=String.raw`已处理完成。 :codex-file-citation{path="C:\Temp\报告.docx" purpose="output"} [报告](C:/Temp/报告.docx)`;
  const files=messageFiles(text);assert.equal(files.length,1);assert.equal(files[0].name,'报告.docx');
  assert.equal(messageFiles(':codex-file-citation{path="C:/Temp/.env" purpose="output"}').length,0);
  assert.equal(messageFiles(':codex-file-citation{path="https://example.com/report.xlsx"}').length,0);
  for(const name of ['book.xlsx','slides.pptx','notes.odt','table.ods','slides.odp','note.rtf'])assert.ok(fileReference('C:/Temp/'+name));
});

test('only explicit local file links and image attachments become capabilities',()=>{
  const rows=turnTimeline([{type:'userMessage',content:[{type:'localImage',path:'/tmp/photo.png'}]},
    {type:'agentMessage',text:'[report](</tmp/a report.pdf>) and [code](/tmp/app.py:12)'},
    {type:'fileChange',changes:[{path:'app.py',diff:'-old\n+new'}]}]);
  assert.equal(rows[0].files[0].kind,'image');assert.equal(rows[1].files[0].name,'a report.pdf');assert.equal(rows[1].files[1].name,'app.py');assert.equal(rows[2].files[0].diff,'-old\n+new');
  assert.equal(messageFiles('# Files mentioned by the user:\n\n## photo.png: C:/Temp/photo.png',[{type:'localImage',path:'c:\\TEMP\\photo.png'}]).length,1);
  assert.equal(messageFiles('[web](https://example.com/photo.png) /tmp/implicit.png').length,0);
  assert.equal(messageFiles('# Files mentioned by the user:\n\n## photo.png: C:/Temp/photo.png')[0].name,'photo.png');
  for(const target of ['C:/x/.env.json','C:/x/secrets/key.txt','C:/x/token.local.json','C:/x/test.pem','//server/share/report.pdf','data:image/png;base64,a','/tmp/test.exe'])assert.equal(fileReference(target),null,target);
  assert.equal(findChatFile({turns:[{timeline:rows}]},rows[0].files[0].id).name,'photo.png');assert.equal(findChatFile({turns:[]},rows[0].files[0].id),undefined);
});

test('file handles and reads are scoped to references and recheck resolved private paths',async t=>{
  const root=await mkdtemp(join(tmpdir(),'chat-files-'));t.after(()=>rm(root,{recursive:true,force:true}));
  await writeFile(join(root,'report.txt'),'hello');const ref=fileReference('report.txt');
  assert.equal((await readChatFile(ref,root)).toString(),'hello');
  await assert.rejects(readChatFile(undefined,root),{status:403});
  await assert.rejects(readChatFile(ref,undefined),{status:409});
  const opened=await openChatFile(ref,root);assert.equal(opened.size,5);await opened.handle.close();
  await assert.rejects(readChatFile(fileReference('gone.txt'),root),{status:404});
  await mkdir(join(root,'secrets'));await writeFile(join(root,'secrets','private.txt'),'secret');
  try{await symlink(join(root,'secrets'),join(root,'public'),process.platform==='win32'?'junction':'dir');}catch(e){if(['EPERM','EACCES'].includes(e.code))return;throw e;}
  await assert.rejects(readChatFile(fileReference('public/private.txt'),root),{status:403});
});


test('inline visualize directives become HTML visual file references while respecting path safety',()=>{
  const text='先看图示：\n\uE200visualize\uE202{"path":"D:/Program Files/Codex/visualizations/2026/12/07/demo/event-ops-and-exclusion.html","mode":"wide","title":"事件关系"}\uE201\n后续说明。';
  const files=messageFiles(text);
  assert.equal(files.length,1);
  assert.equal(files[0].name,'event-ops-and-exclusion.html');
  assert.equal(files[0].kind,'text');
  assert.deepEqual(files[0].visual,{title:'事件关系',mode:'wide'});

  const deduped=messageFiles(`[chart](C:/Temp/chart.htm)\n\uE200visualize\uE202{"path":"C:/Temp/chart.htm","mode":"wide"}\uE201`);
  assert.equal(deduped.length,1);
  assert.deepEqual(deduped[0].visual,{mode:'wide'});

  assert.equal(messageFiles('\uE200visualize\uE202{"path":"C:/Temp/.env.html"}\uE201').length,0);
  assert.equal(messageFiles('\uE200visualize\uE202{"path":"C:/Temp/secrets/card.html"}\uE201').length,0);
  assert.equal(messageFiles('\uE200visualize\uE202{"path":"C:/Temp/script.js"}\uE201').length,0);
  assert.equal(messageFiles('\uE200visualize\uE202not-json\uE201').length,0);

  const rows=turnTimeline([{type:'agentMessage',phase:'commentary',text}]);
  assert.equal(rows[0].files.length,1);
  assert.deepEqual(rows[0].files[0].visual,{title:'事件关系',mode:'wide'});
});

test('a closed interval inside an image label preserves the scoped SVG reference', () => {
  const label = 'y = sin t 在 [-π/6, 4π/3] 上的取值范围';
  const files = messageFiles(`![${label}](D:/数学/sin-t-range-ex1.svg) [说明](D:/数学/note.md)`);
  assert.deepEqual(files.map(file => file.name), ['sin-t-range-ex1.svg', 'note.md']);
  assert.equal(files[0].label, label);
  assert.equal(messageFiles(`![${label}](D:/secrets/hidden.svg)`).length, 0);
});
