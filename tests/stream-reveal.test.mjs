import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const box=vm.createContext({});vm.runInContext(fs.readFileSync(new URL('../android/app/src/main/assets/renderer/stream-reveal.js',import.meta.url),'utf8'),box);
const next=box.CodexStreamTiming.nextCount;
test('short bursts advance fast and never exceed received content',()=>{
 assert.equal(next(10,10,16,120),10);assert.ok(next(10,50,16,120)>=17);assert.equal(next(48,50,16,1),50);
});
test('large bursts accelerate to catch up within the bounded smoothing window',()=>{
 for(const total of [30,500,20000]){let shown=0;for(let elapsed=0;elapsed<120;elapsed+=16)shown=next(shown,total,16,120-elapsed);assert.equal(shown,total);}
});
