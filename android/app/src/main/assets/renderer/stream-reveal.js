(function(root){
  'use strict';
  const clamp=(min,max,value)=>Math.max(min,Math.min(max,value));
  // Keep a small adaptive reserve instead of draining every network batch immediately.
  class Pacer {
    constructor(){this.shown=0;this.total=0;this.rate=55;this.interval=400;this.speed=45;this.lastArrival=0;this.lastTick=0;this.live=false;this.finishAt=0;}
    reset(total,now,live,instant=false){this.total=total;this.shown=instant?total:Math.min(total,4);this.lastArrival=this.lastTick=now;this.live=live;this.finishAt=0;this.rate=55;this.speed=45;this.interval=400;}
    receive(total,now,live){
      const added=Math.max(0,total-this.total),gap=now-this.lastArrival;
      if(added>0){if(gap>=30&&gap<6000){this.interval=this.interval*.7+clamp(80,2000,gap)*.3;this.rate=this.rate*.65+clamp(5,800,added*1000/gap)*.35;}this.lastArrival=now;}
      this.total=total;this.shown=Math.min(this.shown,total);
      if(this.live&&!live)this.finishAt=now+clamp(180,600,(total-this.shown)*5);
      this.live=live;
    }
    tick(now){
      const dt=clamp(0,80,now-this.lastTick);this.lastTick=now;const remaining=this.total-this.shown;
      if(remaining<=0)return this.total;
      if(!this.live){const time=this.finishAt-now;if(time<=0){this.shown=this.total;return this.total;}this.shown=Math.min(this.total,this.shown+remaining*dt/Math.max(dt,time+dt));return Math.floor(this.shown);}
      const since=now-this.lastArrival,reserve=clamp(650,1800,this.interval*1.7),stalled=since>Math.max(2600,this.interval*3.5);
      const desired=stalled?Math.max(30,remaining/0.35):Math.min(Math.max(clamp(24,100,this.rate*.92),remaining/2.8),Math.max(3,remaining*1000/reserve));
      this.speed+=(desired-this.speed)*Math.min(1,dt/180);
      this.shown=Math.min(this.total,this.shown+Math.max(2,this.speed)*dt/1000);
      if(stalled&&this.total-this.shown<1)this.shown=this.total;
      return Math.floor(this.shown);
    }
    done(){return this.shown>=this.total;}
  }
  root.CodexStreamTiming={Pacer};
  if(!root.document)return;
  const document=root.document,pacer=new Pacer();
  let previous='',frame=0,tickCallback=null,segments=[],blocks=[],live=false,total=0,lastHeight=0,changed=()=>{};
  function cancel(){if(frame)cancelAnimationFrame(frame);frame=0;tickCallback=null;segments=[];blocks=[];}
  function paint(count){
    for(const block of blocks)block.node.hidden=count<=block.start;
    let offset=0;
    for(const part of segments){
      const visible=Math.max(0,Math.min(part.length,count-offset));offset+=part.length;
      if(part.atom){part.node.hidden=!visible;continue;}
      if(visible===part.visible)continue;
      if(visible>part.visible&&part.visible>=0)part.front.appendData(part.characters.slice(part.visible,visible).join(''));
      else part.front.data=part.characters.slice(0,visible).join('');
      part.visible=visible;
    }
  }
  function clean(){for(const block of blocks)block.node.hidden=false;for(const part of segments)if(part.atom)part.node.hidden=false;segments=[];blocks=[];}
  function codePointLength(text){let count=0;for(let i=0;i<text.length;i++){count++;const c=text.charCodeAt(i);if(c>=0xD800&&c<=0xDBFF&&i+1<text.length){const n=text.charCodeAt(i+1);if(n>=0xDC00&&n<=0xDFFF)i++;}}return count;}
  function finish(){if(!frame&&segments.length===0&&blocks.length===0)return;if(frame)cancelAnimationFrame(frame);frame=0;tickCallback=null;pacer.shown=pacer.total;paint(total);clean();changed();}
  function update(content,source,streaming,onHeight,restored=false){
    const now=performance.now(),continuing=!!previous&&(live||streaming)&&source.startsWith(previous);
    // Corrections and Markdown normalization must not replay the whole reveal.
    const instant=!continuing&&(!!previous||restored||!streaming||source.length>500)||root.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
    cancel();changed=onHeight;total=0;
    function collect(node){
      if(node.nodeType===3){if(!node.data)return;const characters=Array.from(node.data),front=document.createTextNode('');node.replaceWith(front);segments.push({characters,length:characters.length,front,visible:0});total+=characters.length;return;}
      if(node.nodeType!==1||node.matches('.code-bar,.message-copy,button,summary,[hidden]'))return;
      if(node.matches('.math-inline,.math-block,.visual-block')){segments.push({atom:true,node,length:1});total++;return;}
      for(const child of [...node.childNodes])collect(child);
    }
    if(instant){
      previous=source;live=!!streaming;
      // A cached history row can become live again on reconnect.
      const count=node=>{
        if(node.nodeType===3){total+=codePointLength(node.data);return;}
        if(node.nodeType!==1||node.matches('.code-bar,.message-copy,button,summary,[hidden]'))return;
        if(node.matches('.math-inline,.math-block,.visual-block')){total++;return;}
        for(const child of node.childNodes)count(child);
      };
      count(content);
      pacer.reset(total,now,live,true);
      return;
    }
    for(const child of [...content.childNodes]){const start=total;collect(child);if(child.nodeType===1)blocks.push({node:child,start});}
    if(continuing)pacer.receive(total,now,!!streaming);else pacer.reset(total,now,!!streaming);
    previous=source;live=!!streaming;paint(Math.floor(pacer.shown));lastHeight=now;
    function tick(time){
      frame=0;
      paint(pacer.tick(time));
      if(pacer.done()){tickCallback=null;clean();changed();return;}
      if(time-lastHeight>=48){lastHeight=time;changed();}
      if(!document.hidden)frame=requestAnimationFrame(tick);
    }
    if(pacer.done()){tickCallback=null;clean();return;}
    tickCallback=tick;
    if(!document.hidden)frame=requestAnimationFrame(tick);
  }
  document.addEventListener('visibilitychange',()=>{
    if(document.hidden){if(frame)cancelAnimationFrame(frame);frame=0;return;}
    if(!frame&&tickCallback)frame=requestAnimationFrame(tickCallback);
  });
  root.CodexStream={update,finish,state:()=>({shown:Math.floor(pacer.shown),total:pacer.total,live,animating:!!frame,speed:pacer.speed,arrivalRate:pacer.rate,interval:pacer.interval})};
})(globalThis);
