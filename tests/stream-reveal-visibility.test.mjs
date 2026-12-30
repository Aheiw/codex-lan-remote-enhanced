import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

class TextNode {
  constructor(data, document) {
    this.nodeType = 3;
    this.data = data;
    this.document = document;
    this.parent = null;
    this.hidden = false;
  }
  replaceWith(node) {
    const index = this.parent.childNodes.indexOf(this);
    node.parent = this.parent;
    this.parent.childNodes[index] = node;
  }
  appendData(text) { this.data += text; }
}

class Element {
  constructor(childNodes = [], selector = '') {
    this.nodeType = 1;
    this.childNodes = childNodes;
    this.hidden = false;
    this.selector = selector;
    for (const child of childNodes) child.parent = this;
  }
  matches(selectors) {
    return selectors.split(',').some(s => s === this.selector || (s === '[hidden]' && this.hidden));
  }
}

function createHarness() {
  let frameId = 0;
  const frames = new Map();
  const listeners = new Map();
  const document = {
    hidden: false,
    addEventListener(name, listener) { listeners.set(name, listener); },
    createTextNode(data) { return new TextNode(data, document); }
  };
  const box = vm.createContext({
    document,
    performance: { now: () => 1000 },
    requestAnimationFrame(callback) {
      const id = ++frameId;
      frames.set(id, callback);
      return id;
    },
    cancelAnimationFrame(id) { frames.delete(id); },
    matchMedia: () => ({ matches: false })
  });
  const source = fs.readFileSync(
    new URL('../android/app/src/main/assets/renderer/stream-reveal.js', import.meta.url),
    'utf8'
  );
  vm.runInContext(source, box);
  return {
    box,
    document,
    frames,
    visibilityChanged() { listeners.get('visibilitychange')?.(); },
    runFrame(time) {
      const next = frames.entries().next().value;
      if (!next) return false;
      frames.delete(next[0]);
      next[1](time);
      return true;
    }
  };
}

function visibleText(node) {
  if (node.hidden) return '';
  if (node.nodeType === 3) return node.data;
  return node.childNodes.map(visibleText).join('');
}

test('restoring a live reply in a new WebView skips the old text and paces the next delta', () => {
  const { box, document, frames } = createHarness();
  const source = 'already shown';
  const old = new Element([document.createTextNode(source)]);
  box.CodexStream.update(old, source, true, () => {}, true);
  assert.equal(visibleText(old), source);
  assert.equal(frames.size, 0);
  const next = new Element([document.createTextNode(source + ' more')]);
  box.CodexStream.update(next, source + ' more', true, () => {});
  assert.equal(visibleText(next), source);
  assert.equal(frames.size, 1);
});

test('an offline history row returning to live mode keeps the visible Unicode prefix', () => {
  const { box, document, frames } = createHarness();
  const source = '已经显示的文字\u{1f310}';
  for (const streaming of [false, true, false, true]) {
    const content = new Element([document.createTextNode(source)]);
    box.CodexStream.update(content, source, streaming, () => {});
    assert.equal(visibleText(content), source);
    assert.equal(frames.size, 0);
  }
});

test('a live stream continues revealing new text after a hidden-page update', () => {
  const { box, document, visibilityChanged, runFrame } = createHarness();
  const firstContent = new Element([document.createTextNode('hello')]);

  box.CodexStream.update(firstContent, 'hello', true, () => {});
  assert.equal(box.CodexStream.state().total, 5);
  assert.equal(visibleText(firstContent), 'hell');

  document.hidden = true;
  visibilityChanged();
  assert.equal(box.CodexStream.state().shown, 4, 'hiding the page should pause, not finish, the current reveal');

  const nextContent = new Element([document.createTextNode('hello world')]);
  box.CodexStream.update(nextContent, 'hello world', true, () => {});

  const state = box.CodexStream.state();
  assert.equal(state.total, 11);
  assert.ok(state.shown < state.total, 'background updates should remain paced, not jump to the full text');
  assert.equal(visibleText(nextContent), 'hell');
  assert.equal(state.animating, false, 'hidden pages should not keep scheduling reveal frames');

  document.hidden = false;
  visibilityChanged();
  assert.equal(state.animating, false);
  assert.equal(box.CodexStream.state().animating, true, 'the reveal should resume when the page becomes visible');
  assert.equal(runFrame(1016), true);
  runFrame(1032);
  runFrame(1048);
  assert.ok(box.CodexStream.state().shown > 4, JSON.stringify(box.CodexStream.state()));
  assert.ok(box.CodexStream.state().shown < 11);
  assert.ok(visibleText(nextContent).startsWith('hello'));
});

test('history is still shown immediately and completed live streams drain', () => {
  const { box, document, visibilityChanged, runFrame } = createHarness();
  const history = new Element([document.createTextNode('previous answer')]);
  box.CodexStream.update(history, 'previous answer', false, () => {});
  assert.equal(visibleText(history), 'previous answer');

  const live = new Element([document.createTextNode('partial answer')]);
  box.CodexStream.update(live, 'partial answer', true, () => {});
  const completed = new Element([document.createTextNode('partial answer, complete')]);
  box.CodexStream.update(completed, 'partial answer, complete', false, () => {});
  assert.ok(box.CodexStream.state().shown < box.CodexStream.state().total);
  for (let time = 1016; time <= 1800; time += 16) runFrame(time);
  assert.equal(box.CodexStream.state().shown, box.CodexStream.state().total);
  assert.equal(visibleText(completed), 'partial answer, complete');

  document.hidden = true;
  visibilityChanged();
  document.hidden = false;
  visibilityChanged();
});

test('only matching live text completes in place; copying a paused tail clears its pending tick', () => {
  const {box, document, frames, visibilityChanged} = createHarness();
  const stream = box.CodexStream;
  const source = 'text\u{1f310} still revealing';
  const content = new Element([document.createTextNode(source)]);
  let changes = 0;
  stream.update(content, source, true, () => changes++);
  document.hidden = true;
  visibilityChanged();
  assert.equal(stream.complete(source + '!'), false);
  assert.equal(stream.state().live, true);
  assert.equal(stream.complete(source), true);
  assert.equal(stream.complete(source), false);
  assert.equal(visibleText(content), 'text');
  stream.finish();
  assert.equal(visibleText(content), source);
  assert.equal(changes, 1);
  document.hidden = false;
  visibilityChanged();
  assert.equal(frames.size, 0);
});

test('a live append keeps freshly parsed text nodes and advances by code point within a long paragraph', () => {
  const {box, document, runFrame} = createHarness();
  const stream = box.CodexStream;
  const first = 'prefix\u{1f310}'.repeat(100);
  const middle = 'e\u0301\u{1f310}';
  const prefix = first + middle;
  stream.update(new Element([document.createTextNode(prefix)]), prefix, true, () => {}, true);
  const tail = '\u{1f310}e\u0301\ud800x\udc00'.repeat(20);
  const points = Array.from(prefix + tail);
  const head = document.createTextNode(first);
  const body = document.createTextNode(middle + tail);
  const paragraph = new Element([head, body]);
  let appended = 0;
  head.appendData = () => assert.fail('already visible text was re-appended');
  body.appendData = value => { appended += value.length; body.data += value; };
  stream.update(new Element([paragraph]), prefix + tail, true, () => {});
  assert.ok(paragraph.childNodes[0] === head && paragraph.childNodes[1] === body);
  assert.equal(visibleText(paragraph), prefix);
  assert.equal(stream.state().total, points.length);
  assert.equal(appended, 0);
  stream.complete(prefix + tail);
  for (let time = 1016; time <= 1640; time += 16) {
    runFrame(time);
    assert.equal(visibleText(paragraph), points.slice(0, stream.state().shown).join(''));
  }
  assert.equal(appended, tail.length);
  assert.equal(visibleText(paragraph), prefix + tail);
});

test('only newly reached blocks and atoms change visibility, including a trailing empty block', () => {
  const {box, document, runFrame} = createHarness();
  const stream = box.CodexStream;
  const text = value => document.createTextNode(value);
  const bar = new Element([text('tools')], '.code-bar');
  const math = new Element([text('formula')], '.math-inline');
  const start = new Element([text('1234'), math]);
  const diagram = new Element([text('diagram')], '.visual-block');
  const code = new Element([bar, text('ab')]);
  const empty = new Element();
  const end = new Element();
  const content = new Element([start, empty, diagram, code, end]);
  const nodes = [start, math, empty, diagram, code, end];
  const writes = [];
  for (const node of nodes) {
    let hidden = false;
    Object.defineProperty(node, 'hidden', {
      get() { return hidden; },
      set(value) { writes.push([nodes.indexOf(node), value]); hidden = value; },
    });
  }
  stream.update(content, 'source', true, () => {});
  assert.equal(stream.state().total, 8);
  assert.equal(visibleText(content), '1234');
  assert.deepEqual(nodes.map(n => n.hidden), [false, true, true, true, true, true]);
  writes.length = 0;
  runFrame(1001);
  assert.equal(stream.state().shown, 4);
  assert.deepEqual(writes, []);
  stream.complete('source');
  for (let time = 1017; time <= 1209; time += 16) {
    runFrame(time);
    const {shown} = stream.state();
    assert.deepEqual(nodes.map(n => n.hidden), [false, shown <= 4, shown <= 5, shown <= 5, shown <= 6, shown < 8]);
    assert.equal(visibleText(bar), 'tools');
  }
  assert.equal(visibleText(content), '1234formuladiagramtoolsab');
  assert.deepEqual(writes, [[1, false], [2, false], [3, false], [4, false], [5, false]]);
});

test('a shorter parsed projection clamps progress and discards the old paused tail before resuming', () => {
  const {box, document, frames, visibilityChanged, runFrame} = createHarness();
  const stream = box.CodexStream;
  const source = '$long pending formula';
  const old = new Element([document.createTextNode(source)]);
  stream.update(old, source, true, () => assert.fail('stale height callback'));
  document.hidden = true;
  visibilityChanged();
  const atom = () => new Element([document.createTextNode('formula')], '.math-block');
  const short = new Element([atom(), new Element()]);
  stream.update(short, source + '$', true, () => {});
  assert.equal(stream.state().shown, 1);
  assert.equal(stream.state().total, 1);
  assert.ok(short.childNodes.every(n => !n.hidden));
  const next = new Element([atom(), document.createTextNode('\u{1f310} next')]);
  stream.update(next, source + '$\u{1f310} next', true, () => {});
  assert.equal(visibleText(next), 'formula');
  document.hidden = false;
  visibilityChanged();
  assert.equal(frames.size, 1);
  runFrame(1048);
  assert.ok(visibleText(next).startsWith('formula\u{1f310}'));
  stream.finish();
  assert.equal(visibleText(next), 'formula\u{1f310} next');
  assert.equal(visibleText(old), '$lon');
  assert.equal(frames.size, 0);
});
