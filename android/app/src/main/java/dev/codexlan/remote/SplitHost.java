package dev.codexlan.remote;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.view.*;
import android.widget.LinearLayout;

/** Side panes share the chat window and its IME instead of overlaying the composer. */
final class SplitHost extends LinearLayout {
    private final UiKit ui;
    private final SharedPreferences prefs;
    private final Pane[] panes=new Pane[2];
    private final int minimum,center;

    SplitHost(UiKit ui,View chat) {
        super(ui.activity);
        this.ui=ui;
        prefs=getContext().getSharedPreferences("split",0);
        minimum=ui.dp(220);
        center=ui.dp(320);
        setBackgroundColor(ui.background);
        addView(chat,new LayoutParams(0,-1,1));
    }
    boolean wide(){
        android.content.res.Configuration c=getResources().getConfiguration();
        return c.screenWidthDp>=600 && (c.screenWidthDp>c.screenHeightDp||c.screenWidthDp>=840);
    }
    Dialog panel(int side){return wide()?new Pane(side):ui.fullscreenDialog();}
    boolean back(){
        for(int i=1;i>=0;i--)if(panes[i]!=null){panes[i].dismiss();return true;}
        return false;
    }
    private int available(){return getWidth()>0?getWidth():getResources().getDisplayMetrics().widthPixels;}
    private int budget(){return available()-center-ui.dp(16);}
    @Override protected void onSizeChanged(int w,int h,int ow,int oh){
        super.onSizeChanged(w,h,ow,oh);
        if(w!=ow)post(()->{
            if(panes[0]!=null&&panes[1]!=null&&budget()<minimum*2)panes[0].dismiss();
            for(Pane pane:panes)if(pane!=null)pane.resize(pane.preferred());
        });
    }
    private final class Pane extends Dialog {
        final int side;
        final View grip;
        View page;
        float start;
        int initial;
        Pane(int side){
            super(ui.activity);
            this.side=side;
            grip=new View(ui.activity);
            grip.setContentDescription(side==0?"调整会话栏宽度":"调整任务栏宽度");
            grip.setBackground(new android.graphics.drawable.InsetDrawable(
                ui.rounded(ui.palette.dark?0xff444444:0xffe6e6e6,0),ui.dp(3),0,ui.dp(4),0));
            GestureDetector gestures=new GestureDetector(ui.activity,new GestureDetector.SimpleOnGestureListener(){
                @Override public boolean onDown(MotionEvent e){return true;}
                @Override public boolean onDoubleTap(MotionEvent e){
                    prefs.edit().remove("width"+side).apply();
                    resize(preferred());
                    return true;
                }
            });
            grip.setOnTouchListener((v,e)->{
                gestures.onTouchEvent(e);
                switch(e.getActionMasked()){
                    case MotionEvent.ACTION_DOWN:
                        start=e.getRawX();initial=width();v.getParent().requestDisallowInterceptTouchEvent(true);break;
                    case MotionEvent.ACTION_MOVE:
                        resize(initial+Math.round((e.getRawX()-start)*(side==0?1:-1)));break;
                    case MotionEvent.ACTION_UP:
                        prefs.edit().putFloat("width"+side,(float)width()/available()).apply();break;
                }
                return true;
            });
        }
        int preferred(){return Math.round(available()*prefs.getFloat("width"+side,side==0?.25f:.32f));}
        int width(){return page.getLayoutParams().width;}
        void resize(int wanted){
            Pane other=panes[1-side];
            page.getLayoutParams().width=Math.max(minimum,Math.min(wanted,budget()-(other==null?0:other.width())));
            page.requestLayout();
        }
        @Override public void setContentView(View v){page=v;}
        @Override public boolean isShowing(){return panes[side]==this;}
        @Override public void show(){
            if(isShowing())return;
            if(panes[side]!=null)panes[side].dismiss();
            Pane other=panes[1-side];
            if(other!=null){
                if(budget()<minimum*2)other.dismiss();
                else other.resize(Math.min(other.width(),budget()-minimum));
            }
            panes[side]=this;
            addView(grip,side==0?0:getChildCount(),new LayoutParams(ui.dp(8),-1));
            addView(page,side==0?0:getChildCount(),new LayoutParams(minimum,-1));
            resize(preferred());
            page.requestApplyInsets();
        }
        @Override public void dismiss(){
            if(!isShowing())return;
            panes[side]=null;
            removeView(page);
            removeView(grip);
        }
    }
}
