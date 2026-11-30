(function (root) {
  'use strict';
  const marker = index => '\uE000CODEXMATH' + index + '\uE001';
  const escaped = (source, index) => { let count=0;for(let i=index-1;i>=0&&source[i]==='\\';i--)count++;return count%2===1; };
  function scanMath(source) {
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
        if(close>=0){text+=source.slice(i,close+run.length);i=close+run.length;continue;}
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
      text+=source[i++];
    }
    return {text,tokens};
  }
  function normalizeMath(latex){return latex.replace(/\\([\u3400-\u9fff]+)/g,(_,text)=>'\\text{'+text+'}');}
  root.CodexMath={scan:scanMath,normalize:normalizeMath};
  if(typeof module==='object'&&module.exports)module.exports={scanMath};
  if(!root.document||!root.marked)return;
  const document=root.document;
  const escape=value=>String(value).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
  root.marked.use({renderer:{html(token){const raw=typeof token==='string'?token:token.text||token.raw||'';return /^\s*<svg[\s>]/i.test(raw)&&/<\/svg>\s*$/i.test(raw)?'<pre><code class="language-svg">'+escape(raw)+'</code></pre>':escape(raw);}}});
  const tags=new Set('P BR HR H1 H2 H3 H4 H5 H6 STRONG B EM I DEL S BLOCKQUOTE UL OL LI PRE CODE A TABLE THEAD TBODY TFOOT TR TH TD SPAN DIV SUP SUB KBD INPUT'.split(' '));
  function safeUrl(value){try{const parsed=new URL(value);return /^(https?:|mailto:)$/.test(parsed.protocol)?parsed.href:null;}catch{return value?.startsWith('#')?value:null;}}
  function sanitize(html) {
    const template=document.createElement('template');template.innerHTML=html;
    function clean(node) {
      if(node.nodeType===3)return document.createTextNode(node.textContent);
      if(node.nodeType!==1)return document.createTextNode('');
      if(/^(SCRIPT|STYLE|IFRAME|OBJECT|EMBED|SVG|MATH|FORM|META|LINK|BASE)$/.test(node.tagName))return document.createTextNode('');
      if(node.tagName==='IMG') {const link=document.createElement('a'),url=safeUrl(node.getAttribute('src'));link.textContent='查看图片：'+(node.getAttribute('alt')||'点击加载');if(url){link.setAttribute('href',url);if(url.startsWith('https:'))link.addEventListener('click',event=>{if(root.CodexNative?.openRemoteImage){event.preventDefault();root.CodexNative.openRemoteImage(url);}});}return link;}
      const fragment=document.createDocumentFragment();
      if(!tags.has(node.tagName)){for(const child of node.childNodes)fragment.append(clean(child));return fragment;}
      if(node.tagName==='INPUT'&&node.getAttribute('type')!=='checkbox')return fragment;
      const element=document.createElement(node.tagName.toLowerCase());
      if(node.tagName==='A'){const url=safeUrl(node.getAttribute('href'));if(url)element.setAttribute('href',url);element.setAttribute('rel','noreferrer noopener');}
      if(node.tagName==='CODE'){const language=/\blanguage-([a-zA-Z0-9_+-]{1,30})\b/.exec(node.className);if(language)element.className='language-'+language[1];}
      if(node.tagName==='OL'&&/^\d{1,8}$/.test(node.getAttribute('start')||''))element.start=Number(node.getAttribute('start'));
      if(node.tagName==='TD'||node.tagName==='TH'){const align=/text-align:\s*(left|center|right)/.exec(node.getAttribute('style')||'');if(align)element.style.textAlign=align[1];}
      if(node.tagName==='INPUT'){element.type='checkbox';element.disabled=true;element.checked=node.hasAttribute('checked');}
      for(const child of node.childNodes)element.append(clean(child));return element;
    }
    const result=document.createDocumentFragment();for(const child of template.content.childNodes)result.append(clean(child));return result;
  }
  function copy(value){if(root.CodexNative?.copyCode)root.CodexNative.copyCode(value);else root.navigator?.clipboard?.writeText(value).catch(()=>{});}
  function button(label,value){const node=document.createElement('button');node.type='button';node.textContent=label;node.addEventListener('click',()=>{copy(value);node.textContent='已复制';setTimeout(()=>node.textContent=label,1000);});return node;}
  let version=0;
  function notifyHeight(){const height=Math.max(1,Math.ceil(document.getElementById('content').getBoundingClientRect().height));root.CodexNative?.heightChanged(height,version);}
  function update(source,dark,revision,preview,streaming) {
    version=revision||0;document.documentElement.dataset.theme=dark?'dark':'light';
    document.documentElement.dataset.preview=preview?'true':'false';
    const scanned=scanMath(String(source)),content=document.getElementById('content');
    try {
      const fragment=sanitize(root.marked.parse(scanned.text,{gfm:true,breaks:true}));
      const walker=document.createTreeWalker(fragment,NodeFilter.SHOW_TEXT);const nodes=[];while(walker.nextNode())nodes.push(walker.currentNode);
      for(const node of nodes) {
        if(!node.textContent.includes('\uE000CODEXMATH'))continue;
        const parts=node.textContent.split(/(\uE000CODEXMATH\d+\uE001)/g),replacement=document.createDocumentFragment();
        for(const part of parts){const match=/^\uE000CODEXMATH(\d+)\uE001$/.exec(part),token=match?scanned.tokens[Number(match[1])]:null;
          if(!token){replacement.append(document.createTextNode(part));continue;}
          const math=document.createElement(token.display?'div':'span');math.className=token.display?'math-block':'math-inline';math.dataset.latex=token.latex;
          if(token.pending){math.classList.add('math-pending');math.textContent=token.raw;}
          else try {
            const formula=document.createElement('span');math.append(formula);root.katex.render(normalizeMath(token.latex),formula,{displayMode:token.display,throwOnError:true,trust:false,strict:'ignore',maxExpand:1000,maxSize:20});
            if(token.display)math.append(button('复制公式',token.latex));
          }catch(error){math.classList.add('math-error');math.title='部分公式不受支持';math.replaceChildren();const partial=document.createElement('span');try{root.katex.render(normalizeMath(token.latex),partial,{displayMode:token.display,throwOnError:false,trust:false,strict:'ignore',maxExpand:1000,maxSize:20});math.append(partial);}catch{}const details=document.createElement('details'),summary=document.createElement('summary'),source=document.createElement('pre');summary.textContent='公式包含不支持的语法 · 查看源码';source.textContent=token.raw;details.append(summary,source);math.append(details);}
          replacement.append(math);
        }
        node.replaceWith(replacement);
      }
      for(const table of [...fragment.querySelectorAll('table')]){const wrap=document.createElement('div');wrap.className='wide';table.replaceWith(wrap);wrap.append(table);}
      for(const pre of [...fragment.querySelectorAll('pre')]){
        const code=pre.querySelector('code');if(!code)continue;
        const raw=code.textContent,language=(/language-([^\s]+)/.exec(code.className)||[])[1]||'';
        if((language==='svg'||language==='mermaid')&&root.CodexVisual){const slot=document.createComment('diagram');pre.replaceWith(slot);slot.replaceWith(root.CodexVisual.create(raw,language,pre,button('复制源码',raw),notifyHeight));continue;}
        if(raw.length<=30000&&language&&root.hljs?.getLanguage(language))try{code.innerHTML=root.hljs.highlight(raw,{language,ignoreIllegals:true}).value;code.classList.add('hljs');}catch{}
        const wrap=document.createElement('section');wrap.className='code-block';const bar=document.createElement('div');bar.className='code-bar';const label=document.createElement('span');label.textContent=language||'代码';bar.append(label,button('复制',raw));pre.replaceWith(wrap);wrap.append(bar,pre);
      }
      content.replaceChildren(fragment);
      const tools=document.createElement('div');tools.className='message-copy';const clone=content.cloneNode(true);for(const math of clone.querySelectorAll('[data-latex]'))math.replaceWith(document.createTextNode(math.dataset.latex));for(const bar of clone.querySelectorAll('.code-bar,.visual-block pre[hidden]'))bar.remove();const plain=clone.textContent;tools.append(button('复制正文',plain),button('复制 Markdown',String(source)));content.append(tools);
      root.CodexStream?.update(content,String(source),!!streaming,notifyHeight);
    }catch {content.textContent=String(source);}
    notifyHeight();requestAnimationFrame(notifyHeight);document.fonts?.ready.then(notifyHeight);
  }
  root.CodexRich={update,sanitize,safeUrl};
  new ResizeObserver(notifyHeight).observe(document.body);
})(globalThis);
