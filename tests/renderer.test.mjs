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
test('streaming updates reuse math/code caches, deduplicate height notifications, and compute plain text lazily on click',()=>{
  const makeNode=(type,tag='')=>{
    const attrs=new Map(),listeners=new Map(),style={};
    const node={
      nodeType:type,tagName:tag.toUpperCase(),childNodes:[],parentNode:null,hidden:false,style,
      dataset:new Proxy({},{get:(_,k)=>attrs.get('data-'+k),set:(_,k,v)=>{attrs.set('data-'+k,String(v));return true;}}),
      classList:{contains:name=>String(node.className||'').split(/\s+/).includes(name),add:name=>{if(!node.classList.contains(name))node.className=(node.className?node.className+' ':'')+name;}},
      get firstChild(){return node.childNodes[0]||null;},
      get nextSibling(){const s=node.parentNode?.childNodes||[];const idx=s.indexOf(node);return idx>=0?s[idx+1]||null:null;},
      get textContent(){return type===3?node.nodeValue:node.childNodes.map(c=>c.textContent).join('');},
      set textContent(v){node.childNodes=[];if(type===3)node.nodeValue=String(v);else if(v)node.append(makeText(String(v)));},
      set innerHTML(v){node.childNodes=[];if(v)node.append(makeText(String(v)));},
      append(...items){for(const item of items){if(typeof item==='string')node.append(makeText(item));else if(item.nodeType===11){for(const c of [...item.childNodes])node.append(c);}else{if(item.parentNode)item.parentNode.childNodes=item.parentNode.childNodes.filter(x=>x!==item);item.parentNode=node;node.childNodes.push(item);}}},
      replaceChildren(...items){node.childNodes=[];node.append(...items);},
      replaceWith(rep){const p=node.parentNode;if(!p)return;const idx=p.childNodes.indexOf(node);const list=rep.nodeType===11?[...rep.childNodes]:[rep];for(const x of list)x.parentNode=p;p.childNodes.splice(idx,1,...list);node.parentNode=null;},
      hasAttribute:k=>attrs.has(k),getAttribute:k=>attrs.get(k)??null,setAttribute:(k,v)=>attrs.set(k,String(v)),
      addEventListener:(ev,fn)=>{if(!listeners.has(ev))listeners.set(ev,[]);listeners.get(ev).push(fn);},
      click(){for(const fn of listeners.get('click')||[])fn({preventDefault(){}});},
      querySelector(sel){return node.querySelectorAll(sel)[0]||null;},
      querySelectorAll(sel){
        const out=[],match=n=>n.nodeType===1&&(sel==='table'?n.tagName==='TABLE':sel==='pre'?n.tagName==='PRE':sel==='code'?n.tagName==='CODE':false);
        const walk=n=>{for(const c of n.childNodes){if(match(c))out.push(c);walk(c);}};walk(node);return out;
      },
      getBoundingClientRect:()=>({height:120})
    };
    return node;
  };
  const makeText=v=>{const t=makeNode(3);t.nodeValue=String(v);return t;};
  const content=makeNode(1,'div');content.id='content';
  const copied=[],heights=[];let katexCalls=0,hljsCalls=0,streamFinishCalls=0,cloneCalls=0;
  content.cloneNode=()=>{cloneCalls++;return content;};
  const doc={
    documentElement:{dataset:{}},
    createElement:tag=>{
      if(tag==='template'){
        const tpl={content:makeNode(11)};
        Object.defineProperty(tpl,'innerHTML',{set(html){
          tpl.content.childNodes=[];
          const p=makeNode(1,'p');p.append(makeText(html.replace(/<\/?p>/g,'')));
          const pre=makeNode(1,'pre'),code=makeNode(1,'code');code.className='language-python';code.append(makeText('x=1'));pre.append(code);
          tpl.content.append(p,pre);
        }});
        return tpl;
      }
      return makeNode(1,tag);
    },
    createDocumentFragment:()=>makeNode(11),
    createTextNode:makeText,
    createTreeWalker(rootNode){
      const flat=[];const walk=n=>{for(const c of n.childNodes){if(c.nodeType===3)flat.push(c);else walk(c);}};walk(rootNode);
      let idx=-1;return {get currentNode(){return flat[idx];},nextNode(){idx++;return idx<flat.length;}};
    },
    getElementById:id=>id==='content'?content:null
  };
  const sandbox=vm.createContext({
    document:doc,
    NodeFilter:{SHOW_TEXT:4},
    ResizeObserver:class{observe(){}},
    requestAnimationFrame:()=>{},
    setTimeout:()=>{},
    URL,
    marked:{use(){},parse:text=>'<p>'+text+'</p>'},
    katex:{renderToString(l){katexCalls++;return '<span>'+l+'</span>';},render(){}},
    hljs:{getLanguage:l=>l==='python',highlight(c){hljsCalls++;return {value:'<b>'+c+'</b>'};}},
    CodexStream:{update(){},finish(){streamFinishCalls++;}},
    CodexNative:{copyCode:v=>copied.push(v),heightChanged:(h,v)=>heights.push([h,v])}
  });
  vm.runInContext(fs.readFileSync(new URL('../android/app/src/main/assets/renderer/rich-message.js',import.meta.url),'utf8'),sandbox);
  sandbox.CodexRich.update('Hello $x^2$',true,1,false,true);
  sandbox.CodexRich.update('Hello $x^2$ more',true,2,false,true);
  sandbox.CodexRich.update('Hello $x^2$ more',true,2,false,true);
  assert.equal(cloneCalls,0);
  assert.equal(katexCalls,1);
  assert.equal(hljsCalls,1);
  assert.equal(heights.length,2);
  const copyPlainBtn=content.childNodes.at(-1).childNodes[0];
  copyPlainBtn.click();
  assert.equal(streamFinishCalls,1);
  assert.match(copied[0],/x\^2/);
  assert.doesNotMatch(copied[0],/复制正文|python/);
});
