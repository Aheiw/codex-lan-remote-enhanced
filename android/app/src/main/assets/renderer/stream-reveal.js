(function(root){
  'use strict';
  // A burst catches up within 120 ms, even after a very large network batch.
  // Parse Markdown once per batch; animation touches text nodes, never reparses it per character.
  function nextCount(shown,total,elapsed,remainingMs){
    if(total<=shown)return total;
    const dt=Math.max(0,elapsed),rate=Math.max(400,(total-shown)/Math.max(1,remainingMs)*1000);
    return Math.min(total,shown+Math.max(1,Math.ceil(rate*dt/1000)));
  }
  root.CodexStreamTiming={nextCount};
  if(!root.document)return;
  const document=root.document;
  let previous='',shown=0,total=0,frame=0,segments=[],started=0,last=0,live=false;
  function paint(count){
    shown=Math.min(total,count);let offset=0;
    for(const part of segments){
      const visible=Math.max(0,Math.min(part.length,shown-offset));offset+=part.length;
      if(part.atom){part.node.style.visibility=visible?'':'hidden';continue;}
      if(visible===part.visible)continue;part.visible=visible;
      part.front.data=part.characters.slice(0,visible).join('');part.tail.textContent=part.characters.slice(visible).join('');
    }
  }
  function finish(){if(frame)cancelAnimationFrame(frame);frame=0;paint(total);for(const part of segments)if(!part.atom){part.front.data=part.characters.join('');part.tail.remove();}segments=[];}
  function cancel(){if(frame)cancelAnimationFrame(frame);frame=0;segments=[];}
  function apply(content,source,streaming,changed){
    const append=live&&streaming&&source.startsWith(previous)&&source!==previous;
    const carry=shown;cancel();previous=source;live=!!streaming;total=0;
    function collect(node){
      if(node.nodeType===3){
        if(!node.data)return;const chars=Array.from(node.data),front=document.createTextNode(''),tail=document.createElement('span');tail.style.visibility='hidden';tail.setAttribute('aria-hidden','true');
        node.replaceWith(front,tail);segments.push({characters:chars,length:chars.length,front,tail,visible:-1});total+=chars.length;return;
      }
      if(node.nodeType!==1)return;
      if(node.matches('.code-bar,.message-copy,button,summary,[hidden]'))return;
      if(node.matches('.math-inline,.math-block,.visual-block')){segments.push({atom:true,node,length:1});total++;return;}
      for(const child of [...node.childNodes])collect(child);
    }
    // History and first mount are instant. Do not replay a long response merely because a row was recycled.
    if(!append||document.hidden||root.matchMedia?.('(prefers-reduced-motion: reduce)').matches||source.length>100000){shown=Number.MAX_SAFE_INTEGER;return;}
    collect(content);paint(Math.min(carry,total));started=last=performance.now();
    function tick(now){
      const elapsed=now-last;last=now;
      paint(now-started>=120?total:nextCount(shown,total,elapsed,120-(now-started)));
      if(shown>=total){finish();changed();return;}
      frame=requestAnimationFrame(tick);
    }
    frame=requestAnimationFrame(tick);
  }
  // Record the full rendered length once, so the next appended packet starts at the right character.
  function baseline(content,source,streaming){
    cancel();previous=source;live=!!streaming;shown=total=0;
    function count(node){if(node.nodeType===3){total+=Array.from(node.data).length;return;}if(node.nodeType!==1)return;if(node.matches('.code-bar,.message-copy,button,summary,[hidden]'))return;if(node.matches('.math-inline,.math-block,.visual-block')){total++;return;}for(const child of node.childNodes)count(child);}
    count(content);shown=total;
  }
  function update(content,source,streaming,changed){
    if(live&&streaming&&source!==previous&&source.startsWith(previous)&&!document.hidden)apply(content,source,streaming,changed);
    else baseline(content,source,streaming);
  }
  document.addEventListener('visibilitychange',()=>{if(document.hidden)finish();});
  root.CodexStream={update,finish,state:()=>({shown,total,live,animating:!!frame})};
})(globalThis);
