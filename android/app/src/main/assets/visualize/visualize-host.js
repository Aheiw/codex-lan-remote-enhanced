(function () {
  'use strict';
  const darkMeta = document.querySelector('meta[name="codex-visual-dark"]');
  const revMeta = document.querySelector('meta[name="codex-visual-rev"]');
  const dark = darkMeta ? darkMeta.content === '1' : false;
  const revision = revMeta ? Number(revMeta.content) || 0 : 0;
  const root = document.documentElement;
  root.dataset.theme = dark ? 'dark' : 'light';
  root.style.colorScheme = dark ? 'dark' : 'light';

  const originalMatchMedia = typeof window.matchMedia === 'function' ? window.matchMedia.bind(window) : null;
  window.matchMedia = function (query) {
    if (typeof query === 'string' && /\(\s*prefers-color-scheme\s*:\s*dark\s*\)/i.test(query)) {
      return {
        matches: dark,
        media: query,
        onchange: null,
        addListener: function () {},
        removeListener: function () {},
        addEventListener: function () {},
        removeEventListener: function () {},
        dispatchEvent: function () { return false; }
      };
    }
    if (typeof query === 'string' && /\(\s*prefers-color-scheme\s*:\s*light\s*\)/i.test(query)) {
      return {
        matches: !dark,
        media: query,
        onchange: null,
        addListener: function () {},
        removeListener: function () {},
        addEventListener: function () {},
        removeEventListener: function () {},
        dispatchEvent: function () { return false; }
      };
    }
    return originalMatchMedia
      ? originalMatchMedia(query)
      : { matches: false, media: String(query || ''), onchange: null, addListener: function () {}, removeListener: function () {}, addEventListener: function () {}, removeEventListener: function () {}, dispatchEvent: function () { return false; } };
  };

  let lastHeight = 0;
  let scheduled = 0;
  function measure() {
    scheduled = 0;
    const host = window.CodexVisualHost;
    if (!host || typeof host.heightChanged !== 'function') return;
    const stage = document.getElementById('codex-visual-stage');
    if (!stage) return;
    const rectHeight = Math.ceil(stage.getBoundingClientRect().height || 0);
    const scrollHeight = Math.ceil(stage.scrollHeight || 0);
    const height = Math.max(40, Math.min(32768, Math.max(rectHeight, scrollHeight) + 2));
    if (height !== lastHeight) {
      lastHeight = height;
      host.heightChanged(height, revision);
    }
  }
  function schedule() {
    if (scheduled) return;
    scheduled = window.requestAnimationFrame(measure);
  }
  function attachObservers() {
    const stage = document.getElementById('codex-visual-stage');
    if (!stage) return;
    if (typeof ResizeObserver === 'function') {
      const ro = new ResizeObserver(schedule);
      ro.observe(stage);
      ro.observe(document.documentElement);
    }
    if (typeof MutationObserver === 'function') {
      const mo = new MutationObserver(schedule);
      mo.observe(stage, { childList: true, subtree: true, attributes: true, characterData: true });
    }
    schedule();
    window.setTimeout(measure, 80);
    window.setTimeout(measure, 320);
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', attachObservers, { once: true });
  } else {
    attachObservers();
  }
  window.addEventListener('load', schedule);
  window.addEventListener('resize', schedule);
})();
