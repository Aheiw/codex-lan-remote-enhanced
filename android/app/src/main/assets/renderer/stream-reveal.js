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
  const excludedClass=node=>node.classList?.contains?.('code-bar')||node.classList?.contains?.('message-copy');
  const atomicClass=node=>node.classList?.contains?.('math-inline')||node.classList?.contains?.('math-block')||node.classList?.contains?.('visual-block');
  const excludedNode=node=>{
    if(node.hidden||node.tagName==='BUTTON'||node.tagName==='SUMMARY')return true;
    return node.classList?.contains ? excludedClass(node) : node.matches?.('.code-bar,.message-copy,button,summary,[hidden]')===true;
  };
  const atomicNode=node=>node.classList?.contains ? atomicClass(node) : node.matches?.('.math-inline,.math-block,.visual-block')===true;
  let previous='',frame=0,tickCallback=null,pending=[],cursor=0,live=false,total=0,lastHeight=0,changed=()=>{};
  function cancel(){if(frame)cancelAnimationFrame(frame);frame=0;tickCallback=null;pending=[];cursor=0;}
  function nextOffset(text,offset){return offset+(text.codePointAt(offset)>0xffff?2:1);}
  function codePointLength(text,offset=0){
    let count=0;
    for(let i=offset;i<text.length;count++)i=nextOffset(text,i);
    return count;
  }
  function paint(count){
    // Progress is monotonic only within one parsed DOM. At the end reveal empty trailing blocks too.
    while(cursor<pending.length){
      const part=pending[cursor];
      if(count<=part.start&&count<total)return;
      if(!part.text)part.node.hidden=false;
      else if(count>=part.end)part.node.appendData(part.text.slice(part.offset));
      else {
        let offset=part.offset;
        for(let i=part.start;i<count;i++)offset=nextOffset(part.text,offset);
        part.node.appendData(part.text.slice(part.offset,offset));
        part.offset=offset;
        part.start=count;
        return;
      }
      cursor++;
    }
  }
  function finish(){if(!frame&&!pending.length)return;pacer.shown=pacer.total;paint(total);cancel();changed();}
  function complete(source) {
    if (!live || !previous || source !== previous ||
        root.matchMedia?.('(prefers-reduced-motion: reduce)').matches) return false;
    // Keep the pending tail and any paused tick. The DOM only contains the visible prefix.
    lastHeight = performance.now();
    pacer.receive(total, lastHeight, false);
    live = false;
    return true;
  }
  function update(content,source,streaming,onHeight,restored=false){
    const now=performance.now(),continuing=!!previous&&(live||streaming)&&source.startsWith(previous);
    // Corrections and Markdown normalization must not replay the whole reveal.
    const instant=!continuing&&(!!previous||restored||!streaming||source.length>500)||root.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
    cancel();changed=onHeight;total=0;
    if(instant){
      previous=source;live=!!streaming;
      // A cached history row can become live again on reconnect.
      const count=node=>{
        if(node.nodeType===3){total+=codePointLength(node.data);return;}
        if(node.nodeType!==1||excludedNode(node))return;
        if(atomicNode(node)){total++;return;}
        for(const child of node.childNodes)count(child);
      };
      count(content);
      pacer.reset(total,now,live,true);
      return;
    }
    const shown=continuing?Math.floor(pacer.shown):0;
    function collect(node,block=false){
      if(node.nodeType===3){
        const text=node.data;
        // Keep the newly parsed prefix intact. Pacer counts code points, DOM offsets use UTF-16.
        let offset=0,start=total;
        while(offset<text.length&&start<shown){
          offset=nextOffset(text,offset);
          start++;
        }
        total=start;
        if(offset===text.length)return;
        total+=codePointLength(text,offset);
        node.data=text.slice(0,offset);
        pending.push({node,text,start,end:total,offset});
        return;
      }
      if(node.nodeType!==1)return;
      const skip=excludedNode(node),atom=!skip&&atomicNode(node);
      if(block||atom){
        const hidden=total>=shown;
        if(node.hidden!==hidden)node.hidden=hidden;
        if(hidden)pending.push({node,start:total});
      }
      if(skip)return;
      if(atom){total++;return;}
      for(const child of node.childNodes)collect(child);
    }
    for(const child of content.childNodes)collect(child,true);
    if(continuing)pacer.receive(total,now,!!streaming);else pacer.reset(total,now,!!streaming);
    previous=source;live=!!streaming;paint(Math.floor(pacer.shown));lastHeight=now;
    function tick(time){
      frame=0;
      paint(pacer.tick(time));
      if(pacer.done()){cancel();changed();return;}
      if(time-lastHeight>=48){lastHeight=time;changed();}
      if(!document.hidden)frame=requestAnimationFrame(tick);
    }
    if(pacer.done()){cancel();return;}
    tickCallback=tick;
    if(!document.hidden)frame=requestAnimationFrame(tick);
  }
  document.addEventListener('visibilitychange',()=>{
    if(document.hidden){if(frame)cancelAnimationFrame(frame);frame=0;return;}
    if(!frame&&tickCallback)frame=requestAnimationFrame(tickCallback);
  });
  root.CodexStream={update,complete,finish,state:()=>({shown:Math.floor(pacer.shown),total:pacer.total,live,animating:!!frame,speed:pacer.speed,arrivalRate:pacer.rate,interval:pacer.interval})};
})(globalThis);
