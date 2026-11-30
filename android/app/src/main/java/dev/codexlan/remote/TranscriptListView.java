package dev.codexlan.remote;

import android.content.Context;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.View;
import android.widget.AbsListView;
import android.widget.ListAdapter;
import android.widget.ListView;

/** Stable reading intent for data updates, late WebView heights and keyboard resizing. */
final class TranscriptListView extends ListView {
    private final TranscriptAnchor anchor=new TranscriptAnchor();
    private boolean userScrolling,touching,layingOut,restoring;
    Runnable onViewportSettled;
    TranscriptListView(Context context){super(context);}
    boolean followingResize(){return anchor.following;}
    private int tolerance(){return Math.round(48*getResources().getDisplayMetrics().density);}
    private boolean atBottom(){
        ListAdapter adapter=getAdapter();View last=getChildAt(getChildCount()-1);
        return adapter==null||adapter.getCount()==0||last!=null&&MobileState.viewportAtBottom(adapter.getCount(),getLastVisiblePosition(),last.getBottom(),getHeight(),getPaddingBottom(),tolerance());
    }
    private void remember(){
        ListAdapter adapter=getAdapter();int first=getFirstVisiblePosition();View view=getChildAt(0);
        if(adapter==null||view==null||first<0||first>=adapter.getCount())return;
        anchor.read(atBottom(),adapter.getItemId(first),first,view.getTop());
    }
    void viewportMoved(){if(userScrolling&&!layingOut&&!restoring)remember();}
    void scrollStateChanged(int state){
        boolean wasUserScrolling=userScrolling;
        userScrolling=state!=AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
        if((wasUserScrolling||userScrolling||touching)&&!layingOut&&!restoring)remember();
        if(wasUserScrolling&&!userScrolling)postOnAnimation(restore);
    }
    void contentWillChange(){
        // Keep the first reading anchor through every coalesced height/data update.
        if(!userScrolling&&!layingOut&&!restoring&&anchor.id==Long.MIN_VALUE&&!anchor.following)remember();
    }
    void showLatest(){anchor.latest();requestLayout();postOnAnimation(restore);}
    void showPosition(int position,int offset){
        ListAdapter adapter=getAdapter();if(adapter==null||adapter.getCount()==0)return;
        position=Math.max(0,Math.min(position,adapter.getCount()-1));
        anchor.read(false,adapter.getItemId(position),position,getPaddingTop()+offset);
        setSelectionFromTop(position,offset);requestLayout();
    }
    private long[] ids(){ListAdapter adapter=getAdapter();long[] result=new long[adapter==null?0:adapter.getCount()];for(int i=0;i<result.length;i++)result[i]=adapter.getItemId(i);return result;}
    private final Runnable restore=()->{
        if(userScrolling||touching||layingOut||restoring||!isAttachedToWindow())return;
        int position=anchor.resolve(ids());if(position<0)return;
        restoring=true;
        try{
            int first=getFirstVisiblePosition();View row=getChildAt(position-first);
            if(row==null){setSelectionFromTop(position,anchor.following?0:anchor.top-getPaddingTop());return;}
            int delta=anchor.following?row.getBottom()-(getHeight()-getPaddingBottom()):row.getTop()-anchor.top;
            if(Math.abs(delta)>Math.max(1,getHeight()/2)){
                // AbsListView clamps scrollListBy to a viewport. A tall streamed message
                // needs an explicit offset to reach its end in one settled layout.
                int target=anchor.following?getHeight()-getPaddingBottom()-row.getHeight():anchor.top;
                setSelectionFromTop(position,target-getPaddingTop());
            }else if(Math.abs(delta)>1)scrollListBy(delta);
            // Near either edge Android may clamp; adopt only the settled position, not a transient layout.
            if(!anchor.following&&getFirstVisiblePosition()==position){anchor.id=getAdapter().getItemId(position);anchor.position=position;}
        }finally{restoring=false;}
        if(onViewportSettled!=null)onViewportSettled.run();
    };
    @Override protected void onLayout(boolean changed,int left,int top,int right,int bottom){
        layingOut=true;try{super.onLayout(changed,left,top,right,bottom);}finally{layingOut=false;}
        // Run before the next frame, after descendants have measured their updated contents.
        if(!userScrolling&&!touching){removeCallbacks(restore);restore.run();}
    }
    @Override public boolean onInterceptTouchEvent(MotionEvent event){
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){touching=true;removeCallbacks(restore);remember();}
        boolean result=super.onInterceptTouchEvent(event);
        if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){touching=false;if(!userScrolling){remember();postOnAnimation(restore);}}
        return result;
    }
    @Override public boolean onTouchEvent(MotionEvent event){
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){touching=true;removeCallbacks(restore);remember();}
        boolean result=super.onTouchEvent(event);
        if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){touching=false;if(!userScrolling){remember();postOnAnimation(restore);}}
        return result;
    }
    // Replacing Markdown DOM or focusing a code-copy control must never reveal a different row.
    @Override public boolean requestChildRectangleOnScreen(View child,Rect rectangle,boolean immediate){return false;}
    @Override protected void onDetachedFromWindow(){removeCallbacks(restore);touching=false;userScrolling=false;super.onDetachedFromWindow();}
}
