package dev.codexlan.remote;

import android.app.Dialog;
import android.content.*;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.*;
import android.widget.*;

final class PlanCard extends LinearLayout {
    private String text;
    private final RichMessageView renderer;
    void update(String value,boolean streaming){
        text=value;
        renderer.setMarkdown(value,streaming);
    }
    PlanCard(UiKit ui,String initial,boolean streaming,boolean expanded,java.util.function.Consumer<Boolean> onExpand){
        super(ui.activity);
        setOrientation(VERTICAL);
        text=initial;
        LinearLayout card=this;
        int paper=ui.palette.dark?0xff242424:Color.WHITE;
        GradientDrawable outline=ui.rounded(paper,8);
        outline.setStroke(1,ui.palette.dark?0xff505050:0xffdadada);
        card.setBackground(outline);
        card.setPadding(ui.dp(12),0,ui.dp(8),ui.dp(8));
        LinearLayout bar=new LinearLayout(ui.activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=ui.text("计划",14,ui.muted);
        UiIcon icon=new UiIcon("bulb",ui.muted);
        icon.setBounds(0,0,ui.dp(18),ui.dp(18));
        title.setCompoundDrawables(icon,null,null,null);
        title.setCompoundDrawablePadding(ui.dp(5));
        bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        Button save=ui.icon("savePlan","下载计划",false);
        save.setOnClickListener(v->((MainActivity)ui.activity).downloadPlan(text));
        Button copy=ui.icon("copy","复制计划",false);
        copy.setOnClickListener(v->{
            ui.activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("计划",text));
            ui.toast("计划已复制");
        });
        Button full=ui.icon("expand","全屏查看计划",false);
        full.setOnClickListener(v->{
            Dialog dialog=ui.fullscreenDialog();
            LinearLayout page=ui.panel(dialog,"计划");
            ScrollView scroll=new ScrollView(ui.activity);
            LinearLayout body=ui.vertical();
            MessageBody.add(ui.activity,body,text,ui.foreground,ui.muted);
            scroll.addView(body);
            page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
            dialog.setOnDismissListener(d->MessageBody.dispose(body));
            dialog.show();
            dialog.getWindow().setLayout(-1,-1);
        });
        for(Button b:new Button[]{save,copy,full})bar.addView(b,new LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)));
        card.addView(bar);
        LinearLayout body=ui.vertical();
        renderer=new RichMessageView(ui.activity,text);
        body.addView(renderer);
        renderer.setMarkdown(text,streaming);
        FrameLayout preview=new FrameLayout(ui.activity){
            @Override protected void onMeasure(int width,int height){
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED));
                if(!isSelected())setMeasuredDimension(getMeasuredWidth(),Math.min(getMeasuredHeight(),ui.dp(148)));
            }
        };
        preview.setSelected(expanded);
        preview.addView(body,new FrameLayout.LayoutParams(-1,-2));
        View fade=new View(ui.activity);
        fade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{paper&0xffffff,paper}));
        preview.addView(fade,new FrameLayout.LayoutParams(-1,ui.dp(34),Gravity.BOTTOM));
        card.addView(preview);
        TextView more=ui.text(expanded?"收起":"展开全文",13,ui.muted);
        more.setVisibility(GONE);
        fade.setVisibility(GONE);
        more.setTextIsSelectable(false);
        more.setGravity(Gravity.CENTER);
        more.setMinHeight(ui.dp(36));
        card.addView(more);
        Runnable layout=()->{
            boolean longPlan=body.getHeight()>ui.dp(148);
            boolean collapsed=longPlan&&!preview.isSelected();
            more.setVisibility(longPlan?View.VISIBLE:View.GONE);
            fade.setVisibility(collapsed?View.VISIBLE:View.GONE);
        };
        body.addOnLayoutChangeListener((v,l,t,r,b,x,y,z,w)->layout.run());
        more.setOnClickListener(v->{
            preview.setSelected(!preview.isSelected());
            onExpand.accept(preview.isSelected());
            more.setText(preview.isSelected()?"收起":"展开全文");
            preview.requestLayout();
            layout.run();
        });
    }
}
