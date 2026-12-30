(function (root) {
  'use strict';
  const marker = index => '\uE000CODEXMATH' + index + '\uE001';
  const escaped = (source, index) => { let count=0;for(let i=index-1;i>=0&&source[i]==='\\';i--)count++;return count%2===1; };
  function scanMath(source) {
    // Math fences can contain plain text with no dollar signs or backslashes.
    if (!/[$\\]|`{3}|~{3}/.test(source)) return {text:source,tokens:[]};
    const prose = /[^\n`$\\]+/y;
    const tokens=[];let text='',i=0;
    const add=(latex,display,raw,pending=false)=>{const index=tokens.push({latex,display,raw,pending})-1;return (display?'\n\n':'')+marker(index)+(display?'\n\n':'');};
    while(i<source.length) {
      if(i===0||source[i-1]==='\n') {
        const fence=/^ {0,3}(`{3,}|~{3,})([^\n]*)\n/.exec(source.slice(i));
        if(fence) {
          const start=i+fence[0].length,mark=fence[1],end=new RegExp('^ {0,3}'+mark[0]+'{'+mark.length+',}[ \\t]*(?:\\n|$)','gm');end.lastIndex=start;
          const close=end.exec(source);
          if(close) {
            const finish=close.index+close[0].length,raw=source.slice(i,finish),language=fence[2].trim().toLowerCase();
            text+=/^(math|latex|tex)$/.test(language)?add(source.slice(start,close.index).trim(),true,raw):raw;i=finish;continue;
          }
          // Keep unfinished fenced code intact, including any dollar signs.
          text+=source.slice(i);break;
        }
      }
      if(source[i]==='`') {
        const run=/^`+/.exec(source.slice(i))[0];let close=source.indexOf(run,i+run.length);
        while(close>=0&&(source[close-1]==='`'||source[close+run.length]==='`'))close=source.indexOf(run,close+run.length);
        // Inline code cannot span Markdown paragraphs (including stray backticks in emoticons).
        if(close>=0 && !/\n[ \t]*\r?\n/.test(source.slice(i,close))){text+=source.slice(i,close+run.length);i=close+run.length;continue;}
        text+=run;i+=run.length;continue;
      }
      if(source[i]==='\\'&&!escaped(source,i)) {
        const next=source[i+1];
        if(next==='('||next==='[') {
          const display=next==='[',end=display?'\\]':'\\)';let close=source.indexOf(end,i+2);
          while(close>=0&&escaped(source,close))close=source.indexOf(end,close+2);
          if(close>=0&&(display||!source.slice(i+2,close).includes('\n'))){text+=add(source.slice(i+2,close),display,source.slice(i,close+2));i=close+2;continue;}
          text+=add('',display,source.slice(i),true);break;
        }
        if(next==='$'||next==='\\'){text+=source.slice(i,i+2);i+=2;continue;}
      }
      if(source[i]==='$'&&!escaped(source,i)) {
        const display=source[i+1]==='$',delimiter=display?'$$':'$';
        if(!display&&(!source[i+1]||/\s|\$/.test(source[i+1]))){text+='$';i++;continue;}
        let close=source.indexOf(delimiter,i+delimiter.length);
        while(close>=0&&(escaped(source,close)||(!display&&(/\s/.test(source[close-1])||/\d/.test(source[close+1]||'')||source[close+1]==='$'))))close=source.indexOf(delimiter,close+delimiter.length);
        if(close>=0&&(display||!source.slice(i+1,close).includes('\n'))){text+=add(source.slice(i+delimiter.length,close),display,source.slice(i,close+delimiter.length));i=close+delimiter.length;continue;}
        if(display){text+=add('',true,source.slice(i),true);break;}
      }
      // Leave newlines to the loop so the next line can start an indented fence.
      prose.lastIndex=i;
      if(prose.test(source)){text+=source.slice(i,prose.lastIndex);i=prose.lastIndex;}
      else text+=source[i++];
    }
    return {text,tokens};
  }
  function normalizeMath(latex){return latex.replace(/\\([\u3400-\u9fff]+)/g,(_,text)=>'\\text{'+text+'}');}
  root.CodexMath={scan:scanMath,normalize:normalizeMath};
  if(typeof module==='object'&&module.exports)module.exports={scanMath};
  if (root.marked?.Tokenizer) {
    const emStrong = root.marked.Tokenizer.prototype.emStrong;
    const cjk = /^[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u;
    root.marked.use({tokenizer: {
      emStrong(source, mask, previous) {
        if (!source.startsWith('**') || source.startsWith('***')) return false;
        // The mask skips escaped stars, code and link destinations. Treat the
        // closing pair in **“引用”**喵 as a boundary without changing the text.
        const start = mask.length - source.length;
        const preceding = start > 0 ? mask.slice(0, start) : previous;
        const before = cjk.test(preceding.slice(-1)) ? '' : previous;
        const end = mask.indexOf('**', start + 2);
        if (end > start + 2) {
          const next = mask.slice(end + 2, end + 4);
          const chineseEnding = /[。！？；：，、”’）】》」』〕…]/u.test(mask[end - 1]);
          if (cjk.test(next) || (chineseEnding && /^[\p{L}\p{N}]/u.test(next))) {
            const raw = source.slice(0, end + 2 - start);
            const text = raw.slice(2, -2);
            return {type: 'strong', raw, text, tokens: this.lexer.inlineTokens(text)};
          }
        }
        return before === previous ? false : emStrong.call(this, source, mask, before);
      }
    }});
  }
  if(!root.document||!root.marked)return;
  const document=root.document;
  const escape=value=>String(value).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
  root.marked.use({renderer:{html(token){const raw=typeof token==='string'?token:token.text||token.raw||'';return /^\s*<svg[\s>]/i.test(raw)&&/<\/svg>\s*$/i.test(raw)?'<pre><code class="language-rawsvg">'+escape(raw)+'</code></pre>':escape(raw);}}});
  const tags=new Set('P BR HR H1 H2 H3 H4 H5 H6 STRONG B EM I DEL S BLOCKQUOTE UL OL LI PRE CODE A TABLE THEAD TBODY TFOOT TR TH TD SPAN DIV SUP SUB KBD INPUT'.split(' '));
  function safeUrl(value){try{const parsed=new URL(value);return /^(https?:|mailto:)$/.test(parsed.protocol)?parsed.href:null;}catch{return value?.startsWith('#')?value:null;}}
  function bindLink(link,target,image=false){
    const url=safeUrl(target);
    link.setAttribute('rel','noreferrer noopener');
    if(url){
      link.setAttribute('href',url);
      if(image&&url.startsWith('https:')&&root.CodexNative?.openRemoteImage){
        link.addEventListener('click',event=>{event.preventDefault();root.CodexNative.openRemoteImage(url);});
      }
      return;
    }
    if(!target||!root.CodexNative?.openChatFile)return;
    let path;
    try{path=decodeURIComponent(target);}catch{return;}
    if(/^[\\/]{2}|[\x00-\x1f]/.test(path))return;
    if(/^[a-z][\w+.-]*:/i.test(path)&&! /^(?:[a-z]:[\\/]|file:\/\/\/)/i.test(path))return;
    link.setAttribute('href','#');
    if (image && /\.(svg|png|jpe?g|gif|webp|bmp)$/i.test(path)) link.dataset.picture = path;
    else link.className = 'chat-file';
    link.addEventListener('click',event=>{
      event.preventDefault();
      event.stopPropagation();
      if (link.isConnected) root.CodexNative.openChatFile(path,version);
    });
  }
  function loadPictures(content) {
    const paths = new Set();
    for (const link of content.querySelectorAll('a[data-picture]')) {
      if (link.classList.contains('chat-picture')) {
        root.CodexNative?.pictureReady?.(link.dataset.picture,version);
      } else {
        paths.add(link.dataset.picture);
      }
    }
    for (const path of paths) root.CodexNative?.loadPicture?.(path, version);
  }
  function restorePictures(content, fragment) {
    const frames = new Map();
    for (const link of content.querySelectorAll('a.chat-picture[data-picture]')) {
      const frame = link.closest('.picture-frame');
      if (!frame) continue;
      const path = link.dataset.picture;
      if (!frames.has(path)) frames.set(path, []);
      frames.get(path).push(frame);
    }
    if (!frames.size) return;
    for (const link of fragment.querySelectorAll('a[data-picture]')) {
      const frame = frames.get(link.dataset.picture)?.shift();
      if (frame) {
        frame.hidden = false;
        link.replaceWith(frame);
      }
    }
  }
  function pictureControls(link, svg) {
    const frame = document.createElement('span');
    frame.className = 'picture-frame';
    link.replaceWith(frame);
    frame.append(link);
    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'picture-toggle';
    const full = document.createElement('button');
    full.type = 'button';
    full.textContent = '全屏';
    const controls = document.createElement('span');
    controls.className = 'picture-controls';
    controls.append(toggle, full);
    frame.prepend(controls);
    function expand(value) {
      frame.classList.toggle('expanded', value);
      toggle.textContent = value ? '↙ 收起' : '↗ 放大';
      toggle.setAttribute('aria-expanded', String(value));
      notifyHeight();
    }
    toggle.onclick = () => expand(!frame.classList.contains('expanded'));
    full.onclick = () => link.click();
    if (svg) {
      link.addEventListener('click', event => {
        if (!root.CodexNative?.openVisual) return;
        event.preventDefault();
        event.stopImmediatePropagation();
        root.CodexNative.openVisual('svg', svg);
      }, true);
    }
    expand(false);
  }
  function showPicture(path, revision, mime, encoded) {
    if (revision !== version) return;
    let svg = '';
    let url = 'data:' + mime + ';base64,' + encoded;
    if (mime === 'image/svg+xml') {
      try {
        const bytes = Uint8Array.from(atob(encoded), c => c.charCodeAt(0));
        svg = root.CodexVisual.safeSvg(new TextDecoder().decode(bytes));
        url = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svg);
      } catch { return; }
    }
    for (const link of document.querySelectorAll('#content a[data-picture]')) {
      if (link.dataset.picture !== path || link.className === 'chat-picture') continue;
      const img = document.createElement('img');
      img.alt = link.textContent.replace(/^查看图片：/, '');
      img.onload = () => {
        if (revision !== version || !link.isConnected || link.className === 'chat-picture') return;
        link.replaceChildren(img);
        link.className = 'chat-picture';
        pictureControls(link, svg);
        root.CodexNative.pictureReady(path, revision);
        notifyHeight();
      };
      img.src = url;
    }
  }
  function sanitize(html, blocks) {
    const template=document.createElement('template');template.innerHTML=html;
    function clean(node) {
      if(node.nodeType===3)return document.createTextNode(node.textContent);
      if(node.nodeType!==1)return document.createTextNode('');
      if(/^(SCRIPT|STYLE|IFRAME|OBJECT|EMBED|SVG|MATH|FORM|META|LINK|BASE)$/.test(node.tagName))return document.createTextNode('');
      if(node.tagName==='IMG') {
        const link=document.createElement('a');
        link.textContent='查看图片：'+(node.getAttribute('alt')||'点击加载');
        bindLink(link,node.getAttribute('src'),true);
        if(blocks && link.dataset.picture)blocks.pictures=true;
        return link;
      }
      if(!tags.has(node.tagName)){
        const fragment=document.createDocumentFragment();
        for(const child of node.childNodes)fragment.append(clean(child));
        return fragment;
      }
      if(node.tagName==='INPUT'&&node.getAttribute('type')!=='checkbox')return document.createDocumentFragment();
      const element=document.createElement(node.tagName.toLowerCase());
      // Index only accepted Markdown nodes, in document order, before KaTeX expands the tree.
      if(node.tagName==='TABLE')blocks?.tables.push(element);
      if(node.tagName==='PRE')blocks?.pre.push(element);
      if(node.tagName==='A')bindLink(element,node.getAttribute('href'));
      if(node.tagName==='CODE'){const language=/\blanguage-([a-zA-Z0-9_+-]{1,30})\b/.exec(node.className);if(language)element.className='language-'+language[1];}
      if(node.tagName==='OL'&&/^\d{1,8}$/.test(node.getAttribute('start')||''))element.start=Number(node.getAttribute('start'));
      if(node.tagName==='TD'||node.tagName==='TH'){const align=/text-align:\s*(left|center|right)/.exec(node.getAttribute('style')||'');if(align)element.style.textAlign=align[1];}
      if(node.tagName==='INPUT'){element.type='checkbox';element.disabled=true;element.checked=node.hasAttribute('checked');}
      for(const child of node.childNodes)element.append(clean(child));return element;
    }
    const result=document.createDocumentFragment();for(const child of template.content.childNodes)result.append(clean(child));return result;
  }
  const mathCache=new Map(),hljsCache=new Map();
  const STREAM_RENDER_INTERVAL_MS=120;
  let lastStreamRenderAt=-Infinity,renderTimer=null,pendingRender=null;
  function cacheGet(cache,key){if(!cache.has(key))return undefined;const value=cache.get(key);cache.delete(key);cache.set(key,value);return value;}
  function cacheSet(cache,key,value,limit){if(cache.has(key))cache.delete(key);else if(cache.size>=limit)cache.delete(cache.keys().next().value);cache.set(key,value);}
  function copy(value){if(root.CodexNative?.copyCode)root.CodexNative.copyCode(value);else root.navigator?.clipboard?.writeText(value).catch(()=>{});}
  function button(label,value){const node=document.createElement('button');node.type='button';node.textContent=label;node.addEventListener('click',()=>{copy(typeof value==='function'?value():value);node.textContent='已复制';setTimeout(()=>node.textContent=label,1000);});return node;}
  function extractPlain(node,inVisual=false){
    if(node.nodeType===3)return node.nodeValue||'';
    if(node.nodeType!==1||node.tagName==='BUTTON')return '';
    if(node.tagName==='IMG')return node.alt||'';
    if(node.tagName==='BR')return '\n';
    const list=node.classList;
    if(list&&(list.contains('message-copy')||list.contains('code-bar')))return '';
    if(inVisual&&node.tagName==='PRE'&&node.hidden)return '';
    if(node.hasAttribute('data-latex'))return node.getAttribute('data-latex')||'';
    const nextVisual=inVisual||!!(list&&list.contains('visual-block'));
    let out='';
    for(let child=node.firstChild;child;child=child.nextSibling){
      let value=extractPlain(child,nextVisual);
      if(child.nodeType===3 && out.endsWith('\n') && value.startsWith('\n'))value=value.slice(1);
      if((child.tagName==='TD'||child.tagName==='TH')&&out)out+='\t';
      out+=value;
    }
    return out;
  }
  let hasDisplayMath=false;
  function syncMathScroll(container){
    if(!hasDisplayMath||!container||root.document?.hidden)return;
    const scrollers=[...container.querySelectorAll('.math-scroll')];
    if(!scrollers.length)return;
    // Only promote overflowing formulas to scroll containers so Android WebView
    // does not allocate extra compositing layers for ordinary equations.
    const states=scrollers.map(el=>el.clientWidth>0&&!el.closest('[hidden]')?el.scrollWidth>el.clientWidth+1:null);
    for(let i=0;i<scrollers.length;i++){if(states[i]!==null)scrollers[i].classList.toggle('is-scrollable',states[i]);}
  }
  function unwrapDisplayMath(fragment){
    for(const paragraph of [...fragment.querySelectorAll('p')]){
      const kids=[...paragraph.childNodes].filter(n=>!(n.nodeType===3&&!n.nodeValue.trim()));
      if(kids.length===1&&kids[0].nodeType===1&&kids[0].classList?.contains('math-block'))paragraph.replaceWith(kids[0]);
    }
  }
  let version=0,lastHeight=-1,lastVersion=-1;
  let fileScope = null, canLoadPictures = false, liveTheme = null;
  function restore() {
    const content = document.getElementById('content');
    if (!content || document.hidden) return;
    if (canLoadPictures) loadPictures(content);
    lastHeight = -1;
    notifyHeight();
  }
  function copyBody() {
    flushPendingRender();
    root.CodexStream?.finish?.();
    copy(extractPlain(document.getElementById('content')).replace(/\n+$/, ''));
  }
  document.getElementById('content').addEventListener('click', event => {
    if (document.documentElement.dataset.preview === 'true' || event.defaultPrevented) return;
    if (event.target.closest('a,button,input,summary,.code-bar,.visual-block') || root.getSelection?.()?.isCollapsed === false) return;
    root.CodexNative?.messageTapped?.(version);
  });
  function notifyHeight(){const el=document.getElementById('content');if(!el)return;syncMathScroll(el);const height=Math.max(1,Math.ceil(el.getBoundingClientRect().height));if(height===lastHeight&&version===lastVersion)return;lastHeight=height;lastVersion=version;root.CodexNative?.heightChanged(height,version);}
  function renderUpdate(source,dark,revision,preview,streaming,fullscreen=false,restored=false,scope=0) {
    const theme = dark ? 'dark' : 'light';
    document.documentElement.dataset.fullscreen = String(fullscreen);
    version=revision||0;document.documentElement.dataset.theme=theme;
    document.documentElement.dataset.preview=preview?'true':'false';
    const content=document.getElementById('content');
    const canComplete = !streaming && !preview && !fullscreen && !restored &&
      liveTheme === theme && fileScope === scope;
    liveTheme = null;
    try {
      if (canComplete && root.CodexStream?.complete?.(String(source))) {
        canLoadPictures = true;
        loadPictures(content);
        return;
      }
      const blocks={tables:[],pre:[],pictures:false};
      const scanned=scanMath(String(source));
      const fragment=sanitize(root.marked.parse(scanned.text,{gfm:true,breaks:true}),blocks);
      const nodes=[];
      let displayMath=false;
      if(scanned.tokens.length){
        const walker=document.createTreeWalker(fragment,NodeFilter.SHOW_TEXT);
        while(walker.nextNode()){
          if(walker.currentNode.textContent.includes('\uE000CODEXMATH'))nodes.push(walker.currentNode);
        }
      }
      for(const node of nodes) {
        const parts=node.textContent.split(/(\uE000CODEXMATH\d+\uE001)/g),replacement=document.createDocumentFragment();
        for(const part of parts){const match=/^\uE000CODEXMATH(\d+)\uE001$/.exec(part),token=match?scanned.tokens[Number(match[1])]:null;
          if(!token){replacement.append(document.createTextNode(part));continue;}
          if(token.display)displayMath=true;
          const math=document.createElement(token.display?'div':'span');math.className=token.display?'math-block':'math-inline';math.dataset.latex=token.latex;
          if(token.pending){math.classList.add('math-pending');math.textContent=token.raw;}
          else {
            const normalized=normalizeMath(token.latex),key=(token.display?'D:':'I:')+normalized;
            try {
              let rendered=cacheGet(mathCache,key);
              if(rendered===undefined){
                rendered=root.katex.renderToString(normalized,{displayMode:token.display,throwOnError:true,trust:false,strict:'ignore',maxExpand:1000,maxSize:20});
                cacheSet(mathCache,key,rendered,128);
              }
              const formula=document.createElement('span');formula.innerHTML=rendered;
              if(token.display){const scroller=document.createElement('div');scroller.className='math-scroll';scroller.append(formula);math.append(scroller,button('复制公式',token.latex));}
              else math.append(formula);
            }catch(error){math.classList.add('math-error');math.title='部分公式不受支持';math.replaceChildren();const partial=document.createElement('span');try{root.katex.render(normalized,partial,{displayMode:token.display,throwOnError:false,trust:false,strict:'ignore',maxExpand:1000,maxSize:20});math.append(partial);}catch{}const details=document.createElement('details'),summary=document.createElement('summary'),source=document.createElement('pre');summary.textContent='公式包含不支持的语法 · 查看源码';source.textContent=token.raw;details.append(summary,source);math.append(details);}
          }
          replacement.append(math);
        }
        node.replaceWith(replacement);
      }
      if(displayMath)unwrapDisplayMath(fragment);
      for(const table of blocks.tables){const wrap=document.createElement('div');wrap.className='wide';table.replaceWith(wrap);wrap.append(table);}
      let diagrams;
      for(const pre of blocks.pre){
        const code=pre.querySelector('code');if(!code)continue;
        const raw=code.textContent,language=(/language-([^\s]+)/.exec(code.className)||[])[1]||'';
        if (['rawsvg','svg','mermaid'].includes(language) && root.CodexVisual) {
          if (!diagrams) {
            diagrams = new Map();
            for (const block of content.querySelectorAll('.visual-block')) {
              if (!diagrams.has(block.diagramKey)) diagrams.set(block.diagramKey, []);
              diagrams.get(block.diagramKey).push(block);
            }
          }
          const key = language + ':' + raw;
          const existing = diagrams.get(key)?.shift();
          if (existing) {
            existing.hidden = false;
            pre.replaceWith(existing);
          } else {
            const slot = document.createComment('diagram');
            pre.replaceWith(slot);
            const block = root.CodexVisual.create(raw, language === 'rawsvg' ? 'svg' : language,
              pre, button('复制源码',raw), notifyHeight, language === 'rawsvg');
            block.diagramKey = key;
            slot.replaceWith(block);
          }
          continue;
        }
        if(raw.length<=30000&&language&&root.hljs?.getLanguage(language)){
          const hKey=language+'\0'+raw;let highlighted=cacheGet(hljsCache,hKey);
          if(highlighted===undefined)try{highlighted=root.hljs.highlight(raw,{language,ignoreIllegals:true}).value;cacheSet(hljsCache,hKey,highlighted,64);}catch{}
          if(highlighted!==undefined){code.innerHTML=highlighted;code.classList.add('hljs');}
        }
        const wrap=document.createElement('section');wrap.className='code-block';const bar=document.createElement('div');bar.className='code-bar';const label=document.createElement('span');label.textContent=language||'代码';bar.append(label,button('复制',raw));pre.replaceWith(wrap);wrap.append(bar,pre);
      }
      if (blocks.pictures && fileScope === scope) restorePictures(content, fragment);
      fileScope = scope;
      canLoadPictures = !streaming && !preview;
      content.replaceChildren(fragment);
      hasDisplayMath=displayMath;
      if (canLoadPictures) loadPictures(content);
      if (preview && !fullscreen) {
        const tools=document.createElement('div');tools.className='message-copy';
        tools.append(button('复制正文',()=>{flushPendingRender();root.CodexStream?.finish?.();return extractPlain(content);}),button('复制 Markdown',String(source)));
        content.append(tools);
      }
      root.CodexStream?.update(content,String(source),!!streaming,notifyHeight,restored);
      if (streaming && !preview && !fullscreen) liveTheme = theme;
    }catch {hasDisplayMath=false;content.textContent=String(source);}
    finally {
      notifyHeight();requestAnimationFrame(notifyHeight);document.fonts?.ready.then(notifyHeight);
    }
  }
  function flushPendingRender() {
    if(!pendingRender)return false;
    if(renderTimer!==null)clearTimeout(renderTimer);
    renderTimer=null;
    const args=pendingRender;pendingRender=null;
    if(args[4])lastStreamRenderAt=Date.now();
    renderUpdate(...args);
    return true;
  }
  function update(source,dark,revision,preview,streaming,fullscreen=false,restored=false,scope=0) {
    const args=[source,dark,revision,preview,streaming,fullscreen,restored,scope];
    if(!streaming) {
      if(renderTimer!==null)clearTimeout(renderTimer);
      renderTimer=null;pendingRender=null;
      renderUpdate(...args);
      return;
    }
    pendingRender=args;
    const delay=STREAM_RENDER_INTERVAL_MS-(Date.now()-lastStreamRenderAt);
    if(delay<=0) {
      flushPendingRender();
    } else if(renderTimer===null) {
      renderTimer=setTimeout(flushPendingRender,delay);
    }
  }
  root.CodexRich={showPicture,update,sanitize,safeUrl,extractPlain,copyBody,restore};
  document.addEventListener?.('visibilitychange', restore);
  new ResizeObserver(notifyHeight).observe(document.body);
})(globalThis);
