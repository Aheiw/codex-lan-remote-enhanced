import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import {createRenderer} from './renderer-harness.mjs';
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
test('long prose preserves Markdown boundaries, indented math fences and escaped delimiters', () => {
  const plain = 'text \u{1f310} e\u0301 ~ **bold**\r\n'.repeat(500);
  assert.equal(scan(plain).text, plain);
  for (const fence of ['~~~', '````']) {
    const raw = `   ${fence}tex\nx+1\n  ${fence}\n`;
    const before = plain + '`$code$` and \\$4\n';
    const after = 'suffix \\(z\\)';
    const value = scan(before + raw + after);
    assert.equal(value.text, before + '\n\n\uE000CODEXMATH0\uE001\n\nsuffix \uE000CODEXMATH1\uE001');
    assert.deepEqual(Array.from(value.tokens, t => [t.raw, t.latex, t.display, t.pending]),
      [[raw, 'x+1', true, false], ['\\(z\\)', 'z', false, false]]);
    assert.equal(scan(plain + fence + 'math\nx\n' + fence).tokens[0].latex, 'x');
  }
});

test('sanitizing allowed blocks allocates only the output fragment and still filters other nodes', () => {
  const {box: {document}, rich} = createRenderer();
  const fragment = document.createDocumentFragment;
  let fragments = 0;
  document.createDocumentFragment = () => { fragments++; return fragment(); };
  const result = rich.sanitize('<p>text</p>\n<pre><code class="language-js">value</code></pre>\n');
  assert.equal(result.textContent, 'text\nvalue\n');
  assert.equal(result.querySelector('code').className, 'language-js');
  assert.equal(fragments, 1);

  const element = document.createElement;
  document.createElement = tag => {
    if (tag !== 'template') return element(tag);
    const wrapper = element('article'), keep = element('strong'), drop = element('script');
    keep.textContent = 'keep';
    drop.textContent = 'drop';
    const check = element('input'), other = element('input');
    check.setAttribute('type', 'checkbox');
    check.setAttribute('checked', '');
    other.setAttribute('type', 'text');
    wrapper.append(keep, drop, check, other);
    const content = fragment();
    content.append(wrapper);
    return {content};
  };
  const filtered = rich.sanitize('');
  assert.equal(filtered.textContent, 'keep');
  assert.equal(filtered.querySelectorAll('input').length, 1);
  assert.ok(filtered.querySelector('input').disabled && filtered.querySelector('input').checked);
  assert.equal(filtered.querySelector('article'), undefined);
});

test('plain streaming updates skip math traversal and still report late heights', () => {
  const {box: {document}, rich, at, frame, resize, content, calls, copies, heights} = createRenderer();
  const walk = document.createTreeWalker;
  let walks = 0;
  document.createTreeWalker = (...args) => { walks++; return walk(...args); };
  const text = 'first\n\n```python\nprint("$x$")\n```\n\nlast';
  rich.update(text, false, 1, false, true);
  frame(16);
  at(128);
  rich.update(text + ' part', false, 2, false, true);
  rich.copyBody();
  assert.equal(copies.at(-1), 'first\nprint("$x$")\nlast part');
  assert.equal(calls.highlight, 1);
  assert.equal(calls.math, 0);
  content.height = 170;
  resize();
  assert.deepEqual(heights.at(-1), [170, 2]);
  assert.equal(walks, 0);
});

test('diagram lookup is lazy and restores repeated blocks in order', () => {
  const {box, content, rich} = createRenderer();
  const {document} = box;
  const query = content.querySelectorAll.bind(content);
  let lookups = 0, created = 0;
  content.querySelectorAll = selector => {
    if (selector === '.visual-block') lookups++;
    return query(selector);
  };
  document.createComment = () => document.createTextNode('');
  box.CodexVisual = {create() {
    created++;
    const section = document.createElement('section');
    section.className = 'visual-block';
    return section;
  }};
  const code = '```python\nx=1\n```';
  const diagram = '```mermaid\ngraph LR\n```';
  rich.update(code, false, 1, false, false);
  assert.equal(lookups, 0);
  const source = [code, diagram, diagram].join('\n\n');
  rich.update(source, false, 2, false, false);
  const [first, second] = query('.visual-block');
  assert.notEqual(first, second);
  second.hidden = true;
  rich.update(source + '\n\n' + diagram, false, 3, false, false);
  const blocks = query('.visual-block');
  assert.equal(blocks.length, 3);
  assert.equal(blocks[0], first);
  assert.equal(blocks[1], second);
  assert.equal(second.hidden, false);
  assert.equal(lookups, 2);
  assert.equal(created, 3);
});

test('sanitized tables and code blocks are decorated in order without rescanning the fragment', () => {
  const {rich, box: {document}, content, calls} = createRenderer();
  const element = document.createElement;
  const proto = Object.getPrototypeOf(content), query = proto.querySelectorAll;
  const lookups = [];
  proto.querySelectorAll = function(selector) {
    if (this.nodeType === 11 || this === content) lookups.push(selector);
    return query.call(this, selector);
  };
  document.createElement = tag => {
    if (tag !== 'template') return element(tag);
    const tree = document.createDocumentFragment();
    const wrapper = element('article'), table = element('table'), cell = element('td');
    const pre = element('pre'), code = element('code'), blocked = element('form');
    cell.textContent = 'cell';
    table.append(cell);
    code.className = 'language-python';
    code.textContent = 'x=1';
    pre.append(code);
    blocked.append(element('table'));
    wrapper.append(table, blocked, pre);
    tree.append(wrapper);
    return {content: tree};
  };
  rich.update('first', false, 1, false, true);
  rich.update('second', false, 2, false, false);
  assert.deepEqual(content.childNodes.map(n => n.className), ['wide', '', 'code-block']);
  assert.equal(content.childNodes[1].textContent, '');
  assert.deepEqual(lookups.filter(s => ['table', 'pre', 'a.chat-picture[data-picture]'].includes(s)), []);
  assert.equal(content.querySelector('table').textContent, 'cell');
  assert.equal(content.querySelector('code').textContent, 'x=1');
  assert.equal(calls.highlight, 1);
});

test('an already loaded local picture survives updates only within its file scope', () => {
  const {rich, content, ready, images, pictures} = createRenderer();
  const text = 'image ![sample](file.png)';
  const update = (version, scope) => rich.update(text, false, version, false, false, false, false, scope);
  update(1, 7);
  rich.showPicture('file.png', 1, 'image/png', 'AA==');
  images[0].onload();
  const frame = content.querySelector('.picture-frame');
  assert.ok(frame);
  update(2, 7);
  assert.equal(content.querySelector('.picture-frame'), frame);
  assert.deepEqual(ready, [['file.png', 1], ['file.png', 2]]);
  update(3, 8);
  assert.equal(frame.isConnected, false);
  assert.equal(content.querySelector('.picture-frame'), undefined);
  assert.deepEqual(pictures, [['file.png', 1], ['file.png', 3]]);
});

test('height checks follow display math across completion, correction and failed renders', () => {
  const {box, content, rich, resize, frame, heights, hide} = createRenderer();
  const query = content.querySelectorAll.bind(content);
  let scrollChecks = 0;
  content.querySelectorAll = selector => {
    if (selector === '.math-scroll') scrollChecks++;
    return query(selector);
  };
  rich.update('inline $x$', false, 1, false, false);
  assert.ok(content.querySelector('.math-inline'));
  resize();
  assert.equal(scrollChecks, 0);
  rich.update('$$y$$', false, 2, false, true);
  const scroller = content.querySelector('.math-scroll');
  scroller.clientWidth = 100;
  scroller.scrollWidth = 150;
  rich.update('$$y$$', false, 3, false, false);
  assert.ok(scroller.classList.contains('is-scrollable'));
  hide(true);
  scroller.scrollWidth = 50;
  resize();
  assert.ok(scroller.classList.contains('is-scrollable'));
  hide(false);
  assert.equal(scroller.classList.contains('is-scrollable'), false);
  const checked = scrollChecks;
  rich.update('plain', false, 4, false, false);
  frame(32);
  assert.equal(scrollChecks, checked);
  rich.update('$$z$$', false, 5, false, false);
  const beforeFailure = scrollChecks;
  box.marked.parse = () => { throw Error('synthetic parse error'); };
  rich.update('fallback', false, 6, false, false);
  resize();
  assert.equal(content.textContent, 'fallback');
  assert.equal(scrollChecks, beforeFailure);
  assert.deepEqual(heights.at(-1), [120, 6]);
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
  const {rich, calls, at, heights, copies, content, timers, stream} = createRenderer();
  const prefix = 'Hello $x^2$\n\n```python\nx=1\n```\n\n';
  rich.update(prefix,true,1,false,true);
  at(40);
  rich.update(prefix+'more',true,2,false,true);
  at(80);
  rich.update(prefix+'latest',true,3,false,true);
  assert.equal(calls.parses,1);
  at(120);
  assert.equal(calls.parses,2);
  assert.equal(calls.clone,0);
  assert.equal(calls.math,1);
  assert.equal(calls.highlight,1);
  assert.equal(heights.length,2);
  assert.ok(!content.childNodes.some(child=>child.className==='message-copy'));
  at(130);
  rich.update(prefix+'copy latest',true,4,false,true);
  rich.copyBody();
  assert.equal(calls.parses,3);
  assert.equal(calls.finish,1);
  assert.equal(copies[0], 'Hello x^2\nx=1\ncopy latest');
  assert.equal(timers.size, 0);
  rich.update(prefix+'copy latest',true,5,false,false);
  assert.equal(calls.parses, 3);
  assert.equal(stream.state().animating, false);
  assert.equal(stream.state().live, false);
});

test('copying a queued formula update preserves digits, adjacent expressions and unknown markers', () => {
  const {rich, at, copies, content, timers} = createRenderer();
  const unknown = '\uE000CODEXMATH0099\uE001';
  const prefix = String.raw`0\(x\)\(y\)1`;
  rich.update(prefix, false, 1, false, true);
  at(40);
  rich.update(`${prefix} ${unknown} $a+b$`, false, 2, false, true);
  assert.equal(timers.size, 1);
  rich.copyBody();
  assert.equal(timers.size, 0);
  assert.equal(copies.at(-1), `0xy1 ${unknown} a+b`);
  assert.deepEqual(content.querySelectorAll('.math-inline').map(n => n.dataset.latex), ['x', 'y', 'a+b']);
});

test('unchanged completion keeps the Unicode prefix, atoms and code nodes while the tail drains', () => {
  const {rich, stream, content, calls, at, frame, heights, copies, resize} = createRenderer();
  const source = '甲乙丙\u{1f310}正文 $x^2$ 结尾\n\n```python\nprint("$z$")\n```';
  rich.update(source, false, 1, false, true);
  const first = content.firstChild, code = content.querySelector('code');
  assert.equal(first.textContent.slice(0, 5), '甲乙丙\u{1f310}');
  assert.ok(content.querySelector('.math-inline').hidden);
  assert.equal(code.textContent, '');
  frame(32);
  const before = stream.state();
  at(40);
  rich.update(source, false, 2, false, false);
  assert.equal(calls.parses, 1);
  assert.equal(calls.replacements, 1);
  assert.equal(content.firstChild, first);
  assert.equal(content.querySelector('code'), code);
  assert.equal(stream.state().live, false);
  assert.equal(stream.state().shown, before.shown);
  assert.equal(stream.state().total, before.total);
  assert.deepEqual(heights, [[120, 1], [120, 2]]);
  frame(56);
  assert.ok(stream.state().shown > before.shown && stream.state().shown < before.total);
  for (let time = 72; time <= 648; time += 16) frame(time);
  assert.equal(stream.state().shown, before.total);
  assert.equal(stream.state().animating, false);
  assert.equal(content.querySelector('.math-inline').hidden, false);
  assert.equal(code.textContent, 'print("$z$")\n');
  content.height = 161;
  resize();
  assert.deepEqual(heights.at(-1), [161, 2]);
  rich.copyBody();
  assert.deepEqual(copies, ['甲乙丙\u{1f310}正文 x^2 结尾\nprint("$z$")']);
});

test('a hidden completion resumes once, drops superseded queued text and can become live again', () => {
  const {rich, stream, calls, at, hide, frame, timers, frames, copies} = createRenderer();
  const source = 'visible start and a long hidden tail';
  rich.update(source, false, 1, false, true);
  at(20);
  rich.update(source + ' stale', false, 2, false, true);
  hide(true);
  at(40);
  rich.update(source, false, 3, false, false);
  assert.equal(calls.parses, 1);
  assert.equal(timers.size, 0);
  assert.equal(stream.state().live, false);
  assert.equal(stream.state().animating, false);
  assert.equal(stream.state().shown, 4);
  at(80);
  hide(false);
  hide(false);
  frame(96);
  assert.equal(frames.size, 1);
  assert.ok(stream.state().shown > 4 && stream.state().shown < stream.state().total);
  frame(640);
  assert.equal(frames.size, 0);
  rich.copyBody();
  assert.equal(copies[0], source);
  const end = stream.state().total;
  rich.update(source + ' more', false, 4, false, true);
  assert.equal(stream.state().shown, end);
  assert.equal(stream.state().live, true);
  rich.copyBody();
  assert.equal(copies[1], source + ' more');
});

test('changed or queued final text reparses incomplete math and fences, including same-length corrections', () => {
  for (const [partial, final, expected] of [
    ['prefix \\[x+y', 'prefix \\[x+y\\]', 'prefix \nx+y'],
    ['prefix\n\n```python\nprint("$x$', 'prefix\n\n```python\nprint("$x$")\n```', 'prefix\nprint("$x$")'],
    ['alpha text', 'omega text', 'omega text'],
  ]) {
    const {rich, content, calls, copies, timers, at} = createRenderer();
    rich.update(partial, false, 1, false, true);
    if (partial.includes('\\[')) assert.ok(content.querySelector('.math-pending'));
    at(20);
    rich.update(final, false, 2, false, true);
    at(30);
    rich.update(final, false, 3, false, false);
    assert.equal(timers.size, 0);
    assert.equal(calls.parses, 2);
    assert.equal(content.querySelector('.math-pending'), undefined);
    rich.copyBody();
    assert.equal(copies[0], expected);
  }
});

test('completion enables pictures at the new revision and a changed file scope detaches old links', () => {
  const {rich, content, calls, pictures, ready, images, heights, at} = createRenderer();
  const source = 'image ![diagram](file.png)';
  rich.update(source, false, 1, false, true, false, false, 7);
  const link = content.querySelector('a[data-picture]');
  assert.ok(link);
  assert.deepEqual(pictures, []);
  rich.update(source, false, 2, false, false, false, false, 7);
  assert.equal(calls.parses, 1);
  assert.deepEqual(pictures, [['file.png', 2]]);
  rich.showPicture('file.png', 1, 'image/png', 'AA==');
  assert.equal(images.length, 0);
  rich.showPicture('file.png', 2, 'image/png', 'AA==');
  at(140);
  rich.update(source, false, 3, false, true, false, false, 7);
  const liveLink = content.querySelector('a[data-picture]');
  rich.update(source, false, 4, false, false, false, false, 8);
  assert.equal(calls.parses, 3);
  assert.equal(link.isConnected, false);
  assert.equal(liveLink.isConnected, false);
  images[0].onload();
  assert.deepEqual(ready, []);
  assert.deepEqual(pictures.at(-1), ['file.png', 4]);
  rich.showPicture('file.png', 4, 'image/png', 'AA==');
  images[1].onload();
  assert.deepEqual(ready, [['file.png', 4]]);
  assert.deepEqual(heights.at(-1), [120, 4]);
});

test('changed display modes, reduced motion and a failed render cannot reuse the old live DOM', () => {
  for (const mode of ['dark', 'preview', 'fullscreen', 'motion', 'failure']) {
    const {rich, box, content, calls, stream, at} = createRenderer();
    const source = 'first long visible value';
    rich.update(source, false, 1, false, true);
    if (mode === 'motion') box.matchMedia = () => ({matches: true});
    if (mode === 'failure') {
      const parse = box.marked.parse;
      box.marked.parse = () => { throw new Error('synthetic failure'); };
      at(140);
      rich.update('failed update', false, 2, false, true);
      box.marked.parse = parse;
    }
    rich.update(source, mode === 'dark', 3, mode === 'preview', false, mode === 'fullscreen');
    assert.equal(calls.parses, 2, mode);
    if (mode === 'preview') assert.ok(content.querySelector('.message-copy'));
    if (mode === 'motion') assert.equal(stream.state().shown, stream.state().total);
    rich.copyBody();
    assert.equal(content.firstChild.textContent, source);
  }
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
