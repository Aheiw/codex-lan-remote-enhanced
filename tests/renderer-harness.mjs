import fs from 'node:fs';
import vm from 'node:vm';

const base = new URL('../android/app/src/main/assets/renderer/', import.meta.url);
const scripts = ['marked.min.js', 'highlight.min.js', 'highlight-extra.js', 'katex.min.js',
  'stream-reveal.js', 'rich-message.js'];

// A small DOM for the renderer fixtures only. No browser layout, fetching or HTML execution.
export function createRenderer(overrides = {}) {
  const calls = {nodes: 0, replacements: 0, parses: 0, math: 0, highlight: 0, finish: 0, clone: 0};
  const frames = new Map(), timers = new Map(), visibility = [];
  const heights = [], copies = [], pictures = [], ready = [], images = [];
  let clock = 0, id = 0, resize;

  class Node {
    constructor(nodeType, tag = '') {
      calls.nodes++;
      this.nodeType = nodeType;
      this.tagName = tag.toUpperCase();
      this.childNodes = [];
      this.className = '';
      this.dataset = {};
      this.hidden = false;
      this.attributes = new Map();
      this.classList = {
        contains: name => this.className.split(' ').includes(name),
        add: name => { this.className = (this.className + ' ' + name).trim(); },
        toggle: (name, enabled) => {
          const names = new Set(this.className.split(' ').filter(Boolean));
          if (enabled) names.add(name); else names.delete(name);
          this.className = [...names].join(' ');
        },
      };
    }
    get firstChild() { return this.childNodes[0]; }
    get nextSibling() {
      const siblings = this.parentNode.childNodes;
      return siblings[siblings.indexOf(this) + 1];
    }
    get isConnected() { return this === content || !!this.parentNode?.isConnected; }
    get nodeValue() { return this.data; }
    get textContent() { return this.nodeType === 3 ? this.data : this.childNodes.map(n => n.textContent).join(''); }
    set textContent(value) { this.replaceChildren(...(value ? [text(value)] : [])); }
    // Math is atomic; highlighting keeps the original code text.
    set innerHTML(value) { if (this.tagName !== 'CODE') this.textContent = value; }
    appendData(value) { this.data += value; }
    append(...nodes) {
      for (const node of nodes) {
        if (node.nodeType === 11) { this.append(...node.childNodes); continue; }
        node.parentNode = this;
        this.childNodes.push(node);
      }
    }
    prepend(node) { node.parentNode = this; this.childNodes.unshift(node); }
    replaceWith(node) {
      const parent = this.parentNode;
      const nodes = node.nodeType === 11 ? node.childNodes : [node];
      for (const item of nodes) item.parentNode = parent;
      parent.childNodes.splice(parent.childNodes.indexOf(this), 1, ...nodes);
      this.parentNode = null;
    }
    replaceChildren(...nodes) {
      if (this === content) calls.replacements++;
      for (const old of this.childNodes) old.parentNode = null;
      this.childNodes = [];
      this.append(...nodes);
    }
    hasAttribute(key) { return this.getAttribute(key) != null; }
    getAttribute(key) { return key.startsWith('data-') ? this.dataset[key.slice(5)] : this.attributes.get(key); }
    setAttribute(key, value) { this.attributes.set(key, value); }
    addEventListener() {}
    matches(selectors) {
      return selectors.split(',').some(s => {
        if (s === '[hidden]') return this.hidden;
        if (s === 'a[data-picture]') return this.tagName === 'A' && !!this.dataset.picture;
        if (s === 'a.chat-picture[data-picture]') return this.classList.contains('chat-picture') && !!this.dataset.picture;
        return s.startsWith('.') ? this.classList.contains(s.slice(1)) : this.tagName === s.toUpperCase();
      });
    }
    closest(s) { return this.matches(s) ? this : this.parentNode?.closest(s); }
    querySelector(s) { return this.querySelectorAll(s)[0]; }
    querySelectorAll(s) {
      const out = [];
      walk(this, node => { if (node.nodeType === 1 && node.matches(s)) out.push(node); });
      return out;
    }
    getBoundingClientRect() { return {height: this.height ?? 120}; }
  }
  function walk(node, visit) {
    for (const child of node.childNodes) { visit(child); walk(child, visit); }
  }
  function text(data) { const n = new Node(3); n.data = data; return n; }
  const content = new Node(1, 'main');
  content.cloneNode = () => { calls.clone++; return content; };
  function template() {
    return {
      content: new Node(11),
      set innerHTML(html) {
        // Accept only the exact Marked output shapes used by the fixtures.
        const block = /<p>([^<]*)(?:<img src="([^"]+)" alt="([^"]*)">)?<\/p>\n|<pre><code class="language-(\w+)">([^<]*)<\/code><\/pre>\n/y;
        while (block.lastIndex < html.length) {
          const match = block.exec(html);
          if (!match) throw new Error('Unsupported synthetic block');
          const [, prose, path, alt, language, code] = match;
          const node = new Node(1, language ? 'pre' : 'p');
          if (language) {
            const child = new Node(1, 'code');
            child.className = 'language-' + language;
            child.append(text(code.replaceAll('&quot;', '"')));
            node.append(child);
          } else {
            if (prose) node.append(text(prose));
            if (path) {
              const img = new Node(1, 'img');
              img.setAttribute('src', path);
              img.setAttribute('alt', alt);
              node.append(img);
            }
          }
          this.content.append(node, text('\n'));
        }
      },
    };
  }
  const document = {
    hidden: false, documentElement: {dataset: {}},
    addEventListener(type, fn) { if (type === 'visibilitychange') visibility.push(fn); },
    createElement(tag) {
      if (tag === 'template') return template();
      const node = new Node(1, tag);
      if (tag === 'img') images.push(node);
      return node;
    },
    createDocumentFragment: () => new Node(11),
    createTextNode: text,
    createTreeWalker(root) {
      const nodes = [];
      walk(root, n => { if (n.nodeType === 3) nodes.push(n); });
      let i = -1;
      return {get currentNode() { return nodes[i]; }, nextNode() { return ++i < nodes.length; }};
    },
    getElementById: key => key === 'content' ? content : null,
    querySelectorAll: selector => content.querySelectorAll(selector.replace('#content ', '')),
  };
  const box = vm.createContext({
    document, NodeFilter: {SHOW_TEXT: 4}, URL,
    ResizeObserver: class { constructor(fn) { resize = fn; } observe() {} },
    performance: {now: () => clock}, Date: {now: () => clock},
    matchMedia: () => ({matches: false}),
    requestAnimationFrame(fn) { frames.set(++id, fn); return id; },
    cancelAnimationFrame: key => frames.delete(key),
    setTimeout(fn, delay) { timers.set(++id, {at: clock + delay, fn}); return id; },
    clearTimeout: key => timers.delete(key),
    CodexNative: {
      copyCode: value => copies.push(value), heightChanged: (...args) => heights.push(args),
      openChatFile() {}, loadPicture: (...args) => pictures.push(args), pictureReady: (...args) => ready.push(args),
    },
  });
  for (const name of scripts) {
    vm.runInContext(overrides[name] ?? fs.readFileSync(new URL(name, base), 'utf8'), box, {filename: name});
  }
  for (const [lib, method, key] of [[box.marked, 'parse', 'parses'], [box.katex, 'renderToString', 'math'],
    [box.hljs, 'highlight', 'highlight'], [box.CodexStream, 'finish', 'finish']]) {
    const fn = lib[method];
    lib[method] = (...args) => { calls[key]++; return fn.apply(lib, args); };
  }
  function at(time) {
    clock = time;
    for (const [key, timer] of timers) if (timer.at <= clock) { timers.delete(key); timer.fn(); }
  }
  function frame(time) {
    at(time);
    if (!document.hidden) for (const [key, fn] of [...frames]) if (frames.delete(key)) fn(clock);
  }
  function hide(value) { document.hidden = value; for (const fn of visibility) fn(); }
  return {box, content, calls, copies, heights, pictures, ready, images, at, frame, hide, resize, timers, frames,
    rich: box.CodexRich, stream: box.CodexStream};
}
