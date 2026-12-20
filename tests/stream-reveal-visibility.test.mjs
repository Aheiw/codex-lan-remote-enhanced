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
  constructor(childNodes = []) {
    this.nodeType = 1;
    this.childNodes = childNodes;
    this.hidden = false;
    for (const child of childNodes) child.parent = this;
  }
  matches() { return false; }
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
