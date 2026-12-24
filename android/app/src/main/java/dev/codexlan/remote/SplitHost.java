package dev.codexlan.remote;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.view.*;
import android.widget.LinearLayout;

/** Only the wide-screen task panel shares the chat window. */
final class SplitHost extends LinearLayout {
    private final UiKit ui;
    private final SharedPreferences prefs;
    private Pane tasks;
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
    Dialog overlay(){
        Dialog dialog=ui.fullscreenDialog();
        dialog.getWindow().setWindowAnimations(0);
        return dialog;
    }
    Dialog taskPanel(){return wide()?new Pane():overlay();}
    boolean back(){
        if(tasks==null)return false;
        tasks.dismiss();
        return true;
    }
    private int available(){return getWidth()>0?getWidth():getResources().getDisplayMetrics().widthPixels;}
    @Override protected void onSizeChanged(int w,int h,int ow,int oh){
        super.onSizeChanged(w,h,ow,oh);
        if(w!=ow)post(()->{
            if(tasks!=null)tasks.resize(tasks.preferred());
        });
    }
    private final class Pane extends Dialog {
        final View grip;
        View page;
        float start;
        int initial;
        Pane(){
            super(ui.activity);
            grip=new View(ui.activity);
            grip.setContentDescription("调整任务栏宽度");
            grip.setBackground(new android.graphics.drawable.InsetDrawable(
                ui.rounded(ui.palette.dark?0xff444444:0xffe6e6e6,0),ui.dp(3),0,ui.dp(4),0));
            GestureDetector gestures=new GestureDetector(ui.activity,new GestureDetector.SimpleOnGestureListener(){
                @Override public boolean onDown(MotionEvent e){return true;}
                @Override public boolean onDoubleTap(MotionEvent e){
                    prefs.edit().remove("width1").apply();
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
                        resize(initial+Math.round(start-e.getRawX()));break;
                    case MotionEvent.ACTION_UP:
                        prefs.edit().putFloat("width1",(float)width()/available()).apply();break;
                }
                return true;
            });
        }
        int preferred(){return Math.round(available()*prefs.getFloat("width1",.32f));}
        int width(){return page.getLayoutParams().width;}
        void resize(int wanted){
            page.getLayoutParams().width=Math.max(minimum,Math.min(wanted,available()-center-ui.dp(8)));
            page.requestLayout();
        }
        @Override public void setContentView(View v){page=v;}
        @Override public boolean isShowing(){return tasks==this;}
        @Override public void show(){
            if(isShowing())return;
            if(tasks!=null)tasks.dismiss();
            tasks=this;
            addView(grip,new LayoutParams(ui.dp(8),-1));
            addView(page,new LayoutParams(minimum,-1));
            resize(preferred());
            page.requestApplyInsets();
        }
        @Override public void dismiss(){
            if(!isShowing())return;
            tasks=null;
            removeView(page);
            removeView(grip);
        }
    }
}
