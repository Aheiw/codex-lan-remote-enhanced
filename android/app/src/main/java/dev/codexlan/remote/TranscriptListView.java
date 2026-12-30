package dev.codexlan.remote;

import android.content.Context;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.View;
import android.widget.AbsListView;
import android.widget.ListAdapter;
import android.widget.ListView;
import java.util.function.IntToLongFunction;

/** Stable reading intent for data updates, late WebView heights and keyboard resizing. */
final class TranscriptListView extends ListView {
    private final TranscriptAnchor anchor=new TranscriptAnchor();
    private final IntToLongFunction itemIdAt=position->getAdapter().getItemId(position);
    private boolean userScrolling,touching,layingOut,inOnLayout,restoring,pendingJump;
    private int watchdogFirst=-1,watchdogTop;
    Runnable onViewportSettled;
    Runnable onScrollSettled;
    Runnable onReadingGesture;
    private final Runnable requestPendingLayout=()->{if(!userScrolling&&!touching&&isAttachedToWindow())requestLayout();};
    private final Runnable settleWatchdog=new Runnable(){
        @Override public void run(){
            if(!userScrolling||touching||!isAttachedToWindow())return;
            int first=getFirstVisiblePosition();View child=getChildAt(0);int top=child==null?0:child.getTop();
            if(first==watchdogFirst&&top==watchdogTop){
                userScrolling=false;remember();postOnAnimation(restore);
                if(onScrollSettled!=null)onScrollSettled.run();
                return;
            }
            watchdogFirst=first;watchdogTop=top;postDelayed(this,150);
        }
    };
    TranscriptListView(Context context){super(context);}
    boolean followingResize(){return anchor.following;}
    // A prepend can update the adapter before the next layout updates anchor.position.
    int readingPosition(){return anchor.following?-1:anchor.resolve(getAdapter().getCount(),itemIdAt);}
    int readingOffset(){return anchor.top-getPaddingTop();}
    private int tolerance(){return Math.round(16*getResources().getDisplayMetrics().density);}
    private boolean atBottom(){
        ListAdapter adapter=getAdapter();View last=getChildAt(getChildCount()-1);
        return adapter==null||adapter.getCount()==0||last!=null&&MobileState.viewportAtBottom(adapter.getCount(),getLastVisiblePosition(),last.getBottom(),getHeight(),getPaddingBottom(),tolerance());
    }
    private void remember(){
        ListAdapter adapter=getAdapter();int first=getFirstVisiblePosition(),count=getChildCount();
        if(adapter==null||count==0||first<0||first>=adapter.getCount())return;
        if(atBottom()){
            View last=getChildAt(count-1);int pos=Math.min(adapter.getCount()-1,first+count-1);
            anchor.read(true,adapter.getItemId(pos),pos,last.getTop());
            return;
        }
        int[] tops=new int[count];for(int i=0;i<count;i++)tops[i]=getChildAt(i).getTop();
        int idx=TranscriptAnchor.visibleChildIndex(tops,getPaddingTop());
        int pos=Math.min(adapter.getCount()-1,first+idx);
        anchor.read(false,adapter.getItemId(pos),pos,tops[idx]);
    }
    private void armWatchdog(){
        removeCallbacks(settleWatchdog);
        watchdogFirst=getFirstVisiblePosition();View child=getChildAt(0);watchdogTop=child==null?0:child.getTop();
        postDelayed(settleWatchdog,150);
    }
    void viewportMoved(){
        if(userScrolling&&!layingOut&&!restoring){
            remember();
            if(!touching)armWatchdog();
        }
    }
    void scrollStateChanged(int state){
        boolean wasUserScrolling=userScrolling;
        userScrolling=state!=AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
        if(userScrolling&&!touching)armWatchdog();else if(!userScrolling)removeCallbacks(settleWatchdog);
        if((wasUserScrolling||userScrolling||touching)&&!layingOut&&!restoring)remember();
        if(wasUserScrolling&&!userScrolling)postOnAnimation(restore);
    }
    void clearUserScrolling(){
        if(!userScrolling||touching)return;
        userScrolling=false;removeCallbacks(settleWatchdog);remember();postOnAnimation(restore);
    }
    void contentWillChange(){
        // Keep the first reading anchor through every coalesced height/data update.
        if(!pendingJump&&!userScrolling&&!layingOut&&!restoring&&!anchor.following&&anchor.id==Long.MIN_VALUE)remember();
    }
    void keepRowInPlace(View view) {
        int position = getPositionForView(view);
        View row = getChildAt(position - getFirstVisiblePosition());
        if (row != null && position >= 0) {
            anchor.read(false, getAdapter().getItemId(position), position, row.getTop());
        }
    }
    void showLatest(){
        userScrolling=false;removeCallbacks(settleWatchdog);smoothScrollBy(0,0);
        pendingJump=true;anchor.latest();requestLayout();postOnAnimation(restore);
    }
    void showPosition(int position,int offset){
        ListAdapter adapter=getAdapter();if(adapter==null||adapter.getCount()==0)return;
        userScrolling=false;removeCallbacks(settleWatchdog);smoothScrollBy(0,0);
        pendingJump=true;
        position=Math.max(0,Math.min(position,adapter.getCount()-1));
        anchor.read(false,adapter.getItemId(position),position,getPaddingTop()+offset);
        setSelectionFromTop(position,offset);requestLayout();
    }
    private boolean atListTop(){return getFirstVisiblePosition()==0&&getChildCount()>0&&getChildAt(0).getTop()>=getPaddingTop();}
    private boolean atListBottom(){
        ListAdapter adapter=getAdapter();int count=getChildCount();
        return adapter!=null&&count>0&&getLastVisiblePosition()>=adapter.getCount()-1&&getChildAt(count-1).getBottom()<=getHeight()-getPaddingBottom();
    }
    private final Runnable restore=()->{
        if(userScrolling||touching||layingOut||restoring||!isAttachedToWindow())return;
        ListAdapter adapter=getAdapter();
        int position=anchor.resolve(adapter==null?0:adapter.getCount(),itemIdAt);if(position<0)return;
        restoring=true;
        try{
            int first=getFirstVisiblePosition();View row=getChildAt(position-first);
            if(row==null){
                setSelectionFromTop(position,anchor.following?0:anchor.top-getPaddingTop());
                if(inOnLayout)post(requestPendingLayout);
                return;
            }
            int delta=anchor.following?row.getBottom()-(getHeight()-getPaddingBottom()):row.getTop()-anchor.top;
            if((delta<0&&atListTop())||(delta>0&&!anchor.following&&atListBottom()))delta=0;
            if(Math.abs(delta)>Math.max(1,getHeight()/2)){
                // AbsListView clamps scrollListBy to a viewport. A tall streamed message
                // needs an explicit offset to reach its end in one settled layout.
                int target=anchor.following?getHeight()-getPaddingBottom()-row.getHeight():anchor.top;
                setSelectionFromTop(position,target-getPaddingTop());
                if(inOnLayout)post(requestPendingLayout);
                return;
            }
            if(Math.abs(delta)>1)scrollListBy(delta);
            // Near either edge Android may clamp; adopt only the settled position, not a transient layout.
            if(!anchor.following){
                View settled=getChildAt(position-getFirstVisiblePosition());
                if(settled!=null){anchor.id=getAdapter().getItemId(position);anchor.position=position;anchor.top=settled.getTop();}
            }
        }finally{restoring=false;}
        if(onViewportSettled!=null)onViewportSettled.run();
    };
    @Override protected void onLayout(boolean changed,int left,int top,int right,int bottom){
        inOnLayout=true;layingOut=true;pendingJump=false;
        try{super.onLayout(changed,left,top,right,bottom);}finally{layingOut=false;}
        // Run before the next frame, after descendants have measured their updated contents.
        try{if(!userScrolling&&!touching){removeCallbacks(restore);restore.run();}}finally{inOnLayout=false;}
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event){
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){
            if(onReadingGesture!=null)onReadingGesture.run();
            touching=true;removeCallbacks(restore);removeCallbacks(settleWatchdog);
        }
        else if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
            touching=false;
            if(userScrolling)armWatchdog();
            else postOnAnimation(restore);
        }
        return super.dispatchTouchEvent(event);
    }
    // Replacing Markdown DOM or focusing a code-copy control must never reveal a different row.
    @Override public boolean requestChildRectangleOnScreen(View child,Rect rectangle,boolean immediate){return false;}
    @Override protected void onDetachedFromWindow(){removeCallbacks(restore);removeCallbacks(settleWatchdog);removeCallbacks(requestPendingLayout);touching=false;userScrolling=false;super.onDetachedFromWindow();}
}
