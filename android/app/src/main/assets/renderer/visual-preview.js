(function(root){
  'use strict';
  const doc=root.document,NS='http://www.w3.org/2000/svg';
  const tags=new Set('svg style g path rect circle ellipse line polyline polygon text tspan textPath defs marker clipPath mask linearGradient radialGradient stop pattern title desc use symbol'.toLowerCase().split(' '));
  const attrs=new Set('id class viewbox width height x y x1 y1 x2 y2 cx cy r rx ry d points fill fill-opacity fill-rule stroke stroke-width stroke-opacity stroke-linecap stroke-linejoin stroke-dasharray stroke-dashoffset opacity transform font-family font-size font-weight font-style text-anchor dominant-baseline alignment-baseline dx dy rotate marker-start marker-mid marker-end markerwidth markerheight refx refy orient markerunits gradientunits gradienttransform offset stop-color stop-opacity clippathunits clip-path maskunits maskcontentunits mask patternunits patterncontentunits patterntransform preserveaspectratio href xlink:href lengthadjust textlength'.split(' '));
  function safeSvg(source){
    if(source.length>1000000||/<!DOCTYPE|<!ENTITY/i.test(source))throw Error('SVG 过大或包含不支持的声明');
    const parsed=new DOMParser().parseFromString(source,'image/svg+xml');if(parsed.querySelector('parsererror')||parsed.documentElement.localName!=='svg')throw Error('SVG 尚未完整或语法有误');
    let count=0;
    function clean(node){
      if(node.nodeType===3)return doc.createTextNode(node.textContent);
      if(node.nodeType!==1||!tags.has(node.localName.toLowerCase())||++count>10000)return null;
      const out=doc.createElementNS(NS,node.localName);
      if(node.localName==='style'){const css=node.textContent;if(css.length>200000||/@import|expression\s*\(|javascript:|data:|https?:/i.test(css)||/url\(\s*(?!#[\w:.-]+\s*\))/i.test(css))return null;out.textContent=css;return out;}
      for(const attr of node.attributes){const name=attr.name.toLowerCase(),value=attr.value;
        if(!attrs.has(name)||value.length>200000||/[\u0000-\u0008]/.test(value))continue;
        if(name==='href'||name==='xlink:href'){if(/^#[\w:.-]+$/.test(value))out.setAttribute('href',value);continue;}
        if(/url\s*\(/i.test(value)&&!/^url\(\s*#[\w:.-]+\s*\)$/.test(value))continue;
        if(/javascript:|data:|https?:|@import|expression\s*\(/i.test(value))continue;
        out.setAttribute(attr.name,value);
      }
      // Mermaid uses inline CSS for text and stroke; keep only non-executable presentation properties.
      if(node.hasAttribute('style')){const style=node.style;for(const key of ['fill','stroke','stroke-width','stroke-dasharray','opacity','font-size','font-family','font-weight','text-anchor','dominant-baseline']){const value=style.getPropertyValue(key);if(value&&!/url\(|@|expression|javascript:|data:|https?:/i.test(value))out.style.setProperty(key,value);}}
      for(const child of node.childNodes){const copy=clean(child);if(copy)out.append(copy);}return out;
    }
    const svg=clean(parsed.documentElement);if(!svg)throw Error('SVG 无法显示');
    svg.setAttribute('xmlns',NS);
    if(!svg.hasAttribute('viewBox')){const w=parseFloat(svg.getAttribute('width')),h=parseFloat(svg.getAttribute('height'));if(w>0&&h>0)svg.setAttribute('viewBox',`0 0 ${w} ${h}`);}
    return new XMLSerializer().serializeToString(svg);
  }
  function encoded(source){return btoa(Array.from(new TextEncoder().encode(source),v=>String.fromCharCode(v)).join(''));}
  function save(name,bytes){if(root.CodexNative?.saveResource)root.CodexNative.saveResource(name,bytes);else{const link=doc.createElement('a');link.download=name;link.href='data:application/octet-stream;base64,'+bytes;link.click();}}
  let mermaidLoading;const diagrams=new Map();
  function loadMermaid(){if(root.mermaid)return Promise.resolve(root.mermaid);if(!mermaidLoading)mermaidLoading=new Promise((resolve,reject)=>{const script=doc.createElement('script');script.src='mermaid.min.js';script.onload=()=>resolve(root.mermaid);script.onerror=()=>{mermaidLoading=null;reject(Error('离线图表组件加载失败'));};doc.head.append(script);});return mermaidLoading;}
  function renderMermaid(source){if(diagrams.has(source))return diagrams.get(source);if(diagrams.size>24)diagrams.clear();const job=loadMermaid().then(mermaid=>{mermaid.initialize({startOnLoad:false,securityLevel:'strict',theme:'neutral',suppressErrorRendering:true,maxTextSize:30000,maxEdges:300,htmlLabels:false,flowchart:{htmlLabels:false},fontFamily:'sans-serif'});return mermaid.render('codexDiagram'+(++create.sequence),source);});diagrams.set(source,job);job.catch(()=>diagrams.delete(source));return job;}
  function create(raw,language,sourcePre,copyButton,onHeight,showSource=false){
    const section=doc.createElement('section');section.className='visual-block';
    const bar=doc.createElement('div');bar.className='code-bar';const label=doc.createElement('span');label.textContent=language.toUpperCase();bar.append(label);
    const actions=doc.createElement('span');bar.append(actions);section.append(bar);
    const preview=doc.createElement('div');preview.className='visual-preview';section.append(preview);sourcePre.hidden=true;section.append(sourcePre);
    let mode='preview',svg='',rendered=false;
    const views=root.CodexVisualViews||(root.CodexVisualViews=new Map()),key=(showSource?'raw:':'')+language+':'+raw;mode=views.get(key)||(showSource?'source':'preview');
    const action=(text,fn)=>{const b=doc.createElement('button');b.type='button';b.textContent=text;b.onclick=fn;actions.append(b);return b;};
    const toggle=action(mode==='preview'?'查看源码':'查看预览',()=>{mode=mode==='preview'?'source':'preview';if(views.size>50)views.clear();views.set(key,mode);apply();});
    actions.append(copyButton);
    action('全屏',()=>{if(root.CodexNative?.openVisual)root.CodexNative.openVisual(language,raw);else{const overlay=doc.createElement('div');overlay.className='visual-overlay';const close=doc.createElement('button');close.textContent='关闭';close.onclick=()=>overlay.remove();const image=doc.createElement('img');image.src=svg?'data:image/svg+xml;base64,'+encoded(svg):'';overlay.append(close,image);doc.body.append(overlay);}});
    const download=action('保存 SVG',()=>{if(svg)save('diagram.svg',encoded(svg));});download.disabled=true;
    const png=action('保存 PNG',()=>{if(!svg)return;const image=new Image();image.onload=()=>{try{const scale=Math.min(2,4096/Math.max(image.width,image.height)),canvas=doc.createElement('canvas');canvas.width=Math.max(1,Math.round(image.width*scale));canvas.height=Math.max(1,Math.round(image.height*scale));const ctx=canvas.getContext('2d');ctx.drawImage(image,0,0,canvas.width,canvas.height);save('diagram.png',canvas.toDataURL('image/png').split(',')[1]);}catch{png.textContent='导出失败';}};image.src='data:image/svg+xml;base64,'+encoded(svg);});png.disabled=true;
    function apply(){preview.hidden=mode!=='preview';sourcePre.hidden=mode!=='source';toggle.textContent=mode==='preview'?'查看源码':'查看预览';onHeight();}
    function show(value){try{svg=safeSvg(value);const image=doc.createElement('img');image.alt=language==='svg'?'SVG 图形预览':'Mermaid 图表预览';image.src='data:image/svg+xml;base64,'+encoded(svg);image.onload=onHeight;preview.replaceChildren(image);rendered=true;download.disabled=false;png.disabled=false;onHeight();}catch(error){fail(error);}}
    function fail(error){preview.textContent='暂无法预览：'+String(error?.message||error).slice(0,160)+'。可切换查看源码。';preview.classList.add('visual-error');onHeight();}
    if(language==='svg')show(raw);
    else{
      preview.textContent='正在生成图表…';
      {
        // Ignore user directives and prevent diagrams from changing security settings or loading images.
        const source=raw.replace(/%%\{[\s\S]*?\}%%/g,'').replace(/^---\s*\n[\s\S]*?\n---\s*\n/,'');
        if(source.length>30000)fail(Error('图表源码超过 30000 字符'));
        else{
          renderMermaid(source).then(result=>show(result.svg)).catch(fail);
        }
      }
    }
    apply();return section;
  }
  create.sequence=0;root.CodexVisual={safeSvg,create};
})(globalThis);