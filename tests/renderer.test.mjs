import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const context=vm.createContext({});
vm.runInContext(fs.readFileSync(new URL('../android/app/src/main/assets/renderer/rich-message.js',import.meta.url),'utf8'),context);
const scan=text=>context.CodexMath.scan(text);

test('math delimiters support inline, display, matrices and fenced LaTeX',()=>{
  const value=scan(String.raw`行内 $a_1^2$，以及 \(\frac{1}{2}\)。

$$\begin{bmatrix}1&2\\3&4\end{bmatrix}$$

\[x+y=z\]

`+'```latex\n\\sum_{i=1}^{n} i\n```');
  assert.equal(value.tokens.length,5);
  assert.equal(value.tokens.filter(token=>token.display).length,3);
  assert.match(value.tokens[2].latex,/bmatrix/);
});
test('code, escaped money, and ordinary prices are not parsed as formulas',()=>{
  const text='`$x$` and ``\\(x\\)``\n\n```python\nprice = "$x$"\n```\n\nPrices: $5 and $10, or \\$25.';
  const value=scan(text);assert.equal(value.tokens.length,0);assert.equal(value.text,text);
});
test('Chinese escaped words in display math become text without changing real LaTeX commands',()=>{
 const latex=String.raw`\underbrace{a_2,\ a_3,\ \ldots,\ a_n}_{n-1\text{ 个位置}}\quad\对应\quad 2^0`;
 const normalized=context.CodexMath.normalize(latex);assert.match(normalized,/\\text\{对应\}/);assert.match(normalized,/\\underbrace/);assert.match(normalized,/\\text\{ 个位置\}/);
 const box=vm.createContext({console});vm.runInContext(fs.readFileSync(new URL('../android/app/src/main/assets/renderer/katex.min.js',import.meta.url),'utf8'),box);
 assert.match(box.katex.renderToString(normalized,{throwOnError:true,displayMode:true,strict:'ignore'}),/katex-display/);
});
test('incomplete expressions and code preserve their exact source during streaming',()=>{
  const raw=String.raw`公式 \[\frac{a_1}{b}`;
  const value=scan(raw);assert.equal(value.tokens.length,1);assert.equal(value.tokens[0].pending,true);assert.equal(value.tokens[0].raw,String.raw`\[\frac{a_1}{b}`);
  const partial='```python\nprint("$x$")';assert.equal(scan(partial).text,partial);assert.equal(scan(partial).tokens.length,0);
});
test('completed streaming expressions replace pending tokens without changing code',()=>{
  const prefix=String.raw`\(\sqrt{x_1}`;
  assert.equal(scan(prefix).tokens[0].pending,true);
  assert.equal(scan(prefix+String.raw`\)`).tokens[0].pending,false);
  assert.equal(scan('```js\nconst a = "$x$";\n```').tokens.length,0);
});
test('bundled renderers actually parse math and highlight common languages offline',()=>{
  const sandbox=vm.createContext({console});const base=new URL('../android/app/src/main/assets/renderer/',import.meta.url);
  for(const file of ['marked.min.js','highlight.min.js','highlight-extra.js','katex.min.js'])vm.runInContext(fs.readFileSync(new URL(file,base),'utf8'),sandbox);
  assert.match(sandbox.katex.renderToString(String.raw`\begin{aligned}a&=\frac{1}{2}\\b&=\sqrt{x}\end{aligned}`),/katex/);
  for(const language of ['python','javascript','typescript','java','cpp','sql','go','rust','powershell','latex'])assert.ok(sandbox.hljs.getLanguage(language),language);
  assert.match(sandbox.hljs.highlight('def example(x): return x + 1',{language:'python'}).value,/hljs-keyword/);
  assert.match(sandbox.marked.parse('- one\n  - nested\n\n~~done~~'),/<del>done<\/del>/);
});
