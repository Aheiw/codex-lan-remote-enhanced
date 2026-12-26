import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const context=vm.createContext({});
vm.runInContext(fs.readFileSync(new URL('../android/app/src/main/assets/renderer/rich-message.js',import.meta.url),'utf8'),context);
const scan=text=>context.CodexMath.scan(text);

test('Chinese bold phrases beside punctuation render without altering code, escapes, or the source', () => {
  const sandbox = vm.createContext({});
  const base = new URL('../android/app/src/main/assets/renderer/', import.meta.url);
  for (const file of ['marked.min.js', 'rich-message.js']) {
    vm.runInContext(fs.readFileSync(new URL(file, base), 'utf8'), sandbox);
  }
  const render = text => sandbox.marked.parseInline(text, {gfm:true, breaks:true});
  const phrase = '她一个人独自待在院子和窗边，从白天熬到黄昏的一场“窒息式独处”';
  assert.equal(render(`就是**${phrase}**喵。`), `就是<strong>${phrase}</strong>喵。`);
  assert.equal(render('**这是示例**'), '<strong>这是示例</strong>');
  assert.equal(render('前**“引用”**后，**说明：**正文'), '前<strong>“引用”</strong>后，<strong>说明：</strong>正文');
  assert.equal(render('她**测试。**然后**下一个**呀。'), '她<strong>测试。</strong>然后<strong>下一个</strong>呀。');
  assert.equal(render('甲**A**，**B**乙'), '甲<strong>A</strong>，<strong>B</strong>乙');
  assert.equal(render('好**开心🙂**喵'), '好<strong>开心🙂</strong>喵');
  assert.equal(render('看**「[链接](https://example.com)」**喵'), '看<strong>「<a href="https://example.com">链接</a>」</strong>喵');
  assert.equal(render('**前缀 `x**y` 和 *斜体*。**后面'), '<strong>前缀 <code>x**y</code> 和 <em>斜体</em>。</strong>后面');
  assert.equal(render('`**示例**`'), '<code>**示例**</code>');
  assert.equal(render(String.raw`\*\*示例\*\*`), '**示例**');
  assert.equal(render('**未写完'), '**未写完');
  assert.match(sandbox.marked.parse('```txt\n**示例**\n```'), /<code[^>]*>\*\*示例\*\*/);
});

test('math delimiters support inline, display, matrices and fenced LaTeX',()=>{
  const value=scan(String.raw`行内 $a_1^2$，以及 \(\frac{1}{2}\)。

$$\begin{bmatrix}1&2\\3&4\end{bmatrix}$$

\[x+y=z\]

`+'```latex\n\\sum_{i=1}^{n} i\n```');
  assert.equal(value.tokens.length,5);
  assert.equal(value.tokens.filter(token=>token.display).length,3);
  assert.match(value.tokens[2].latex,/bmatrix/);
});
test('unmatched emoticon backtick cannot hide math before a later inline path',()=>{
  const result=scan('(つД`)ノ\n\n### 系数 $2$\n$$2\\sin x$$\n\n文件 `D:/notes.md`');
  assert.deepEqual(Array.from(result.tokens,t=>t.latex),['2','2\\sin x']);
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
test('streaming rich rendering rate-limits full parses and flushes the latest text before copying',()=>{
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
  const copied=[],heights=[],timers=new Map();let katexCalls=0,hljsCalls=0,streamFinishCalls=0,cloneCalls=0,markdownCalls=0,clock=0,timerId=0;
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
  const runTimers=()=>{for(const [id,timer] of [...timers])if(timer.at<=clock){timers.delete(id);timer.callback();}};
  const sandbox=vm.createContext({
    document:doc,
    NodeFilter:{SHOW_TEXT:4},
    ResizeObserver:class{observe(){}},
    requestAnimationFrame:()=>{},
    setTimeout:(callback,delay)=>{const id=++timerId;timers.set(id,{callback,at:clock+delay});return id;},
    clearTimeout:id=>timers.delete(id),
    Date:{now:()=>clock},
    URL,
    marked:{use(){},parse:text=>{markdownCalls++;return '<p>'+text+'</p>';}},
    katex:{renderToString(l){katexCalls++;return '<span>'+l+'</span>';},render(){}},
    hljs:{getLanguage:l=>l==='python',highlight(c){hljsCalls++;return {value:'<b>'+c+'</b>'};}},
    CodexStream:{update(){},finish(){streamFinishCalls++;}},
    CodexNative:{copyCode:v=>copied.push(v),heightChanged:(h,v)=>heights.push([h,v])}
  });
  vm.runInContext(fs.readFileSync(new URL('../android/app/src/main/assets/renderer/rich-message.js',import.meta.url),'utf8'),sandbox);
  sandbox.CodexRich.update('Hello $x^2$',true,1,false,true);
  clock=40;
  sandbox.CodexRich.update('Hello $x^2$ more',true,2,false,true);
  clock=80;
  sandbox.CodexRich.update('Hello $x^2$ latest',true,3,false,true);
  assert.equal(markdownCalls,1);
  clock=120;
  runTimers();
  assert.equal(markdownCalls,2);
  assert.equal(cloneCalls,0);
  assert.equal(katexCalls,1);
  assert.equal(hljsCalls,1);
  assert.equal(heights.length,2);
  assert.ok(!content.childNodes.some(child=>child.className==='message-copy'));
  clock=130;
  sandbox.CodexRich.update('Hello $x^2$ copy latest',true,4,false,true);
  sandbox.CodexRich.copyBody();
  assert.equal(markdownCalls,3);
  assert.equal(streamFinishCalls,1);
  assert.match(copied[0],/x\^2/);
  assert.match(copied[0],/copy latest/);
  assert.doesNotMatch(copied[0],/复制正文|python/);
});

test('SVG picture preview uses a decodable data URL and signals the loaded image', () => {
  const makeNode = tag => {
    const node = {
      tagName: tag.toUpperCase(),
      childNodes: [],
      className: '',
      dataset: {},
      classList: {
        contains(name) { return node.className.split(/\s+/).includes(name); },
        toggle(name, enabled) {
          const classes = new Set(node.className.split(/\s+/).filter(Boolean));
          if (enabled) classes.add(name); else classes.delete(name);
          node.className = [...classes].join(' ');
        },
      },
      append(...items) {
        for (const item of items) {
          item.parentNode = node;
          node.childNodes.push(item);
        }
      },
      prepend(...items) {
        for (const item of items) item.parentNode = node;
        node.childNodes.unshift(...items);
      },
      replaceChildren(...items) { node.childNodes = []; node.append(...items); },
      replaceWith(item) {
        const parent = node.parentNode;
        parent.childNodes[parent.childNodes.indexOf(node)] = item;
        item.parentNode = parent;
        node.parentNode = null;
      },
      addEventListener() {},
      setAttribute() {},
    };
    return node;
  };
  const path = 'C:/chat/图表.svg';
  const link = makeNode('a');
  link.dataset.picture = path;
  link.textContent = '查看图片：图表.svg';
  link.isConnected = true;
  const parent = makeNode('div');
  parent.append(link);
  const ready = [];
  const images = [];
  const sandbox = vm.createContext({
    document: {
      body: {},
      querySelectorAll: () => [link],
      getElementById: () => ({ addEventListener() {}, querySelectorAll: () => [], getBoundingClientRect: () => ({ height: 80 }) }),
      createElement: tag => {
        const node = makeNode(tag);
        if (tag === 'img') images.push(node);
        return node;
      },
    },
    ResizeObserver: class { observe() {} },
    marked: { use() {} },
    atob,
    TextDecoder,
    CodexVisual: { safeSvg: value => value },
    CodexNative: { pictureReady: (...args) => ready.push(args), heightChanged() {} },
  });
  vm.runInContext(fs.readFileSync(new URL('../android/app/src/main/assets/renderer/rich-message.js', import.meta.url), 'utf8'), sandbox);
  const svg = '<svg xmlns="http://www.w3.org/2000/svg"><text>图表</text></svg>';
  sandbox.CodexRich.showPicture(path, 0, 'image/svg+xml', Buffer.from(svg).toString('base64'));

  const image = images[0];
  assert.match(image.src, /^data:image\/svg\+xml;charset=utf-8,/);
  assert.equal(decodeURIComponent(image.src.split(',').slice(1).join(',')), svg);
  image.onload();
  const frame = parent.childNodes[0];
  assert.equal(frame.className, 'picture-frame');
  assert.equal(frame.childNodes[1], link);
  assert.equal(ready.length, 1);
  assert.deepEqual(ready[0], [path, 0]);
  sandbox.CodexRich.showPicture(path, 0, 'image/svg+xml', Buffer.from(svg).toString('base64'));
  assert.equal(images.length, 1);
  assert.equal(parent.childNodes[0], frame);
});

test('HTML preview recovery retries only failed adjacent images on return to the foreground', () => {
  const origin = 'https://appassets.androidplatform.net';
  const retried = [];
  const image = (src, complete, naturalWidth) => ({
    complete, naturalWidth, get src() { return src; }, set src(value) { retried.push(value); },
  });
  const images = [
    image(origin+'/chart.svg', true, 0), image(origin+'/visible.png', true, 12),
    image(origin+'/loading.png', false, 0), image('https://example.org/image.png', true, 0),
  ];
  let visibilityChanged;
  const document = {
    readyState:'loading', hidden:true, documentElement:{dataset:{},style:{}},
    querySelector:()=>null,
    getElementById:()=>({querySelectorAll:()=>images}),
    addEventListener(type, callback) { if (type === 'visibilitychange') visibilityChanged = callback; },
  };
  const sandbox = vm.createContext({document, location:{origin}, window:{addEventListener(){},requestAnimationFrame:()=>1}});
  vm.runInContext(fs.readFileSync(new URL('../android/app/src/main/assets/visualize/visualize-host.js',import.meta.url),'utf8'),sandbox);
  assert.equal(sandbox.window.matchMedia('(prefers-color-scheme: light)').matches,true);
  assert.equal(sandbox.window.matchMedia('(prefers-color-scheme: dark)').matches,false);
  assert.equal(sandbox.window.matchMedia('print').dispatchEvent({}),false);
  visibilityChanged();
  assert.deepEqual(retried, []);
  document.hidden = false;
  visibilityChanged();
  assert.deepEqual(retried, [origin+'/chart.svg']);
  images[0].naturalWidth = 10;
  sandbox.window.restoreCodexVisual();
  assert.deepEqual(retried, [origin+'/chart.svg']);
});

test('display math only enables horizontal scrolling when overflowing and unwraps standalone paragraphs', () => {
  const css = fs.readFileSync(new URL('../android/app/src/main/assets/renderer/rich-message.css', import.meta.url), 'utf8');
  const mathBlockRules = [...css.matchAll(/\.math-block\{([^}]*)\}/g)].map(match => match[1]).join(';');
  const scrollActiveRule = css.match(/\.math-scroll\.is-scrollable\{([^}]*)\}/)?.[1] || '';
  assert.doesNotMatch(mathBlockRules, /overflow-x\s*:\s*auto/);
  assert.doesNotMatch(mathBlockRules, /overscroll-behavior-x\s*:\s*contain/);
  assert.match(scrollActiveRule, /overflow-x\s*:\s*auto/);
  assert.match(scrollActiveRule, /overscroll-behavior-x\s*:\s*contain/);

  const makeText = value => { const text = makeNode(3); text.nodeValue = String(value); return text; };
  const makeNode = (type, tag = '') => {
    const attrs = new Map();
    const node = {
      nodeType: type,
      tagName: tag.toUpperCase(),
      childNodes: [],
      parentNode: null,
      className: '',
      clientWidth: 0,
      scrollWidth: 0,
      dataset: new Proxy({}, {
        get: (_, key) => attrs.get('data-' + key),
        set: (_, key, value) => { attrs.set('data-' + key, String(value)); return true; },
      }),
      classList: {
        contains: name => node.className.split(/\s+/).filter(Boolean).includes(name),
        add: name => { if (!node.classList.contains(name)) node.className = (node.className ? node.className + ' ' : '') + name; },
        toggle: (name, enabled) => {
          const classes = new Set(node.className.split(/\s+/).filter(Boolean));
          if (enabled) classes.add(name); else classes.delete(name);
          node.className = [...classes].join(' ');
        },
      },
      get firstChild() { return node.childNodes[0] || null; },
      get nextSibling() {
        const siblings = node.parentNode?.childNodes || [];
        const index = siblings.indexOf(node);
        return index >= 0 ? siblings[index + 1] || null : null;
      },
      get textContent() { return type === 3 ? node.nodeValue : node.childNodes.map(child => child.textContent).join(''); },
      set textContent(value) { node.childNodes = []; if (type === 3) node.nodeValue = String(value); else if (value) node.append(makeText(value)); },
      set innerHTML(value) { node.childNodes = []; if (value) node.append(makeText(value)); },
      append(...items) {
        for (const item of items) {
          if (typeof item === 'string') { node.append(makeText(item)); continue; }
          if (item.nodeType === 11) { for (const child of [...item.childNodes]) node.append(child); continue; }
          if (item.parentNode) item.parentNode.childNodes = item.parentNode.childNodes.filter(child => child !== item);
          item.parentNode = node;
          node.childNodes.push(item);
        }
      },
      replaceChildren(...items) { node.childNodes = []; node.append(...items); },
      replaceWith(replacement) {
        const parent = node.parentNode;
        if (!parent) return;
        const index = parent.childNodes.indexOf(node);
        const list = replacement.nodeType === 11 ? [...replacement.childNodes] : [replacement];
        for (const item of list) item.parentNode = parent;
        parent.childNodes.splice(index, 1, ...list);
        node.parentNode = null;
      },
      hasAttribute: key => attrs.has(key),
      getAttribute: key => attrs.get(key) ?? null,
      setAttribute: (key, value) => attrs.set(key, String(value)),
      addEventListener() {},
      closest(selector) {
        let cur = node;
        while (cur) {
          if (selector === '[hidden]' && cur.hasAttribute?.('hidden')) return cur;
          cur = cur.parentNode;
        }
        return null;
      },
      querySelector(selector) { return node.querySelectorAll(selector)[0] || null; },
      querySelectorAll(selector) {
        const out = [];
        const match = candidate => {
          if (candidate.nodeType !== 1) return false;
          if (selector.startsWith('.')) return candidate.classList.contains(selector.slice(1));
          return candidate.tagName === selector.toUpperCase();
        };
        const walk = current => {
          for (const child of current.childNodes) {
            if (match(child)) out.push(child);
            walk(child);
          }
        };
        walk(node);
        return out;
      },
      getBoundingClientRect: () => ({ height: 140 }),
    };
    return node;
  };
  const content = makeNode(1, 'div');
  content.id = 'content';
  let resizeCallback = null;
  const doc = {
    hidden: false,
    documentElement: { dataset: {} },
    createElement: tag => {
      if (tag === 'template') {
        const tpl = { content: makeNode(11) };
        Object.defineProperty(tpl, 'innerHTML', {
          set(html) {
            tpl.content.childNodes = [];
            const p = makeNode(1, 'p');
            p.append(makeText(html.replace(/<\/?p>/g, '')));
            tpl.content.append(p);
          },
        });
        return tpl;
      }
      return makeNode(1, tag);
    },
    createDocumentFragment: () => makeNode(11),
    createTextNode: makeText,
    createTreeWalker(rootNode) {
      const flat = [];
      const walk = current => { for (const child of current.childNodes) { if (child.nodeType === 3) flat.push(child); else walk(child); } };
      walk(rootNode);
      let index = -1;
      return { get currentNode() { return flat[index]; }, nextNode() { index++; return index < flat.length; } };
    },
    getElementById: id => (id === 'content' ? content : null),
  };
  const sandbox = vm.createContext({
    document: doc,
    NodeFilter: { SHOW_TEXT: 4 },
    ResizeObserver: class { constructor(cb) { resizeCallback = cb; } observe() {} },
    requestAnimationFrame: () => {},
    URL,
    marked: { use() {}, parse: text => '<p>' + text + '</p>' },
    katex: { renderToString: latex => '<span class="katex-display">' + latex + '</span>', render() {} },
    CodexNative: { copyCode() {}, heightChanged() {} },
  });
  vm.runInContext(fs.readFileSync(new URL('../android/app/src/main/assets/renderer/rich-message.js', import.meta.url), 'utf8'), sandbox);

  sandbox.CodexRich.update('$$x^2 + 1$$', false, 1, false, false);
  assert.equal(content.querySelectorAll('p').length, 0);
  const block = content.querySelector('.math-block');
  assert.ok(block);
  assert.equal(block.childNodes.length, 2);
  const scroller = block.childNodes[0];
  const copyButton = block.childNodes[1];
  assert.equal(scroller.className, 'math-scroll');
  assert.equal(copyButton.tagName, 'BUTTON');
  assert.equal(copyButton.textContent, '复制公式');

  scroller.clientWidth = 300;
  scroller.scrollWidth = 300;
  resizeCallback();
  assert.equal(scroller.classList.contains('is-scrollable'), false);

  scroller.scrollWidth = 420;
  resizeCallback();
  assert.equal(scroller.classList.contains('is-scrollable'), true);

  // Hidden ancestors should preserve the previous scrollable state instead of clearing it.
  block.setAttribute('hidden', '');
  scroller.clientWidth = 0;
  scroller.scrollWidth = 0;
  resizeCallback();
  assert.equal(scroller.classList.contains('is-scrollable'), true);

  block.hasAttribute = () => false;
  scroller.clientWidth = 500;
  scroller.scrollWidth = 500;
  resizeCallback();
  assert.equal(scroller.classList.contains('is-scrollable'), false);
});
