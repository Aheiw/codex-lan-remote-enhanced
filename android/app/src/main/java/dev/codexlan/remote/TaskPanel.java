package dev.codexlan.remote;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.text.InputType;
import android.text.TextUtils;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Locale;
import java.util.function.Consumer;

final class TaskPanel {
    interface Sender { void send(JSONObject payload, Consumer<JSONObject> done); }
    private static final String[][] COMMANDS = {
        {"goal","目标","创建或管理聊天目标","goal"},
        {"plan","计划模式","先讨论方案，再确认执行","tasks"},
        {"fork","创建聊天分支","从当前上下文继续","fork"},
        {"compact","压缩","压缩当前上下文","compact"}
    };
    private final UiKit ui;
    private final ComposerEditText input;
    private final SharedPreferences prefs;
    private final Sender sender;
    private final ScrollView menu;
    private final LinearLayout choices;
    private final TextView goal, mode, notice;
    private final Button button;
    private String key="", threadId="", signature="", editingVersion="", planSubmitted="";
    private JSONObject thread, data=new JSONObject();
    private boolean online, planning, plans;
    private Dialog drawer, editor, detail;
    private LinearLayout content;
    private TextView agentTab, planTab, conflict;

    private final SplitHost split;
    private final LinearLayout prompt;
    private LinearLayout toolbar;
    private String dismissed="";

    TaskPanel(UiKit ui, SplitHost split, LinearLayout dock, ComposerEditText input, Button button, Sender sender) {
        this.split=split;
        this.ui=ui;
        this.input=input;
        this.sender=sender;
        this.button=button;
        prefs=ui.activity.getSharedPreferences("task-panel",Context.MODE_PRIVATE);
        button.setOnClickListener(v->{
            if(drawer!=null&&drawer.isShowing())drawer.dismiss();
            else open(hasProposal()&&running()==0);
        });
        menu=new ScrollView(ui.activity) {
            @Override protected void onMeasure(int width,int height) {
                Rect frame=new Rect();
                input.getWindowVisibleDisplayFrame(frame);
                int max=Math.min(ui.dp(260),Math.max(ui.dp(60),frame.height()-ui.dp(218)));
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(max,MeasureSpec.AT_MOST));
            }
        };
        choices=ui.vertical();
        menu.addView(choices);
        menu.setVisibility(View.GONE);
        menu.setBackground(ui.cardSurface(41,41,44,12));
        dock.addView(menu,new LinearLayout.LayoutParams(-1,-2));
        goal=label("",ui.accent);
        goal.setSingleLine(true);
        goal.setEllipsize(TextUtils.TruncateAt.END);
        goal.setOnClickListener(v->goalDetails());
        notice=label("",ui.accent);
        notice.setOnClickListener(v->open(true));
        mode=label("计划模式   ×",ui.palette.dark?0xff8abbff:0xff155ec4);
        mode.setBackground(ui.rounded(0x202686ff,12));
        mode.setOnClickListener(v->setMode(false));
        boolean landscape=ui.activity.getResources().getConfiguration().orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout bar=landscape?new LinearLayout(ui.activity):dock;
        if(landscape)dock.addView(bar,new LinearLayout.LayoutParams(-1,-2));
        for(TextView item:new TextView[]{goal,notice,mode}){
            item.setVisibility(View.GONE);
            item.setSingleLine(true);
            item.setEllipsize(TextUtils.TruncateAt.END);
            bar.addView(item,landscape&&item!=mode?new LinearLayout.LayoutParams(0,-2,1):
                new LinearLayout.LayoutParams(item==mode?-2:-1,-2));
        }
        prompt=ui.vertical();
        prompt.setVisibility(View.GONE);
        dock.addView(prompt);
        LinearLayout title=new LinearLayout(ui.activity);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.addView(label("实施此计划？",ui.foreground),new LinearLayout.LayoutParams(0,-2,1));
        Button edit=ui.icon("edit","编辑计划",false);
        edit.setOnClickListener(v->editPlan(prefs.contains("draft/"+key)));
        title.addView(edit,new LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)));
        Button close=ui.icon("close","关闭",false);
        close.setOnClickListener(v->skip());
        title.addView(close,new LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)));
        prompt.addView(title);
        TextView yes=label("是，实施此计划",ui.foreground);
        yes.setBackground(ui.rounded(ui.palette.dark?0xff363636:0xfff1f1f1,8));
        UiIcon arrow=new UiIcon("chevron",ui.muted);
        arrow.setBounds(0,0,ui.dp(16),ui.dp(16));
        yes.setCompoundDrawables(null,null,arrow,null);
        yes.setOnClickListener(v->{
            if(prefs.contains("draft/"+key))editPlan(true);
            else if(MobileState.activeTurnId(thread).isEmpty()&&plan().optBoolean("awaitingApproval"))applyPlan(plan());
        });
        prompt.addView(yes,new LinearLayout.LayoutParams(-1,ui.dp(44)));
        LinearLayout bottom=new LinearLayout(ui.activity);
        TextView change=label("不，告诉 Codex 该如何调整",ui.muted);
        change.setOnClickListener(v->{
            skip();
            setMode(true);
            input.requestFocus();
            input.post(()->ui.activity.getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(input,0));
        });
        bottom.addView(change,new LinearLayout.LayoutParams(0,-2,1));
        TextView skip=label("跳过",ui.foreground);
        skip.setOnClickListener(v->skip());
        bottom.addView(skip);
        prompt.addView(bottom);
        input.dismissMenu=this::dismissMenu;
    }
    void attachComposer(LinearLayout controls){toolbar=controls;}
    private void skip(){
        dismissed=plan().optString("version");
        prefs.edit().putString("skipped/"+key,dismissed).apply();
        refreshBar();
    }

    private TextView label(String title,int color){
        TextView view=ui.text(title,14,color);
        view.setTextIsSelectable(false);
        view.setPadding(ui.dp(10),ui.dp(7),ui.dp(10),ui.dp(7));
        view.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT,10),10,false));
        return view;
    }
    static JSONObject fields(Object... pairs){
        JSONObject out=new JSONObject();
        try{for(int i=0;i<pairs.length;i+=2)out.put((String)pairs[i],pairs[i+1]);}
        catch(Exception e){throw new IllegalArgumentException(e);}
        return out;
    }
    static boolean matches(String value,String command){
        if(value.isEmpty()||"/／".indexOf(value.charAt(0))<0)return false;
        String query=value.substring(1).toLowerCase(Locale.ROOT);
        for(String[] row:COMMANDS)if(row[0].equals(command))return row[0].startsWith(query)||row[1].contains(query);
        return false;
    }
    static String status(String value){
        return switch(value){
            case "active","running","inProgress" -> "执行中";
            case "paused" -> "已暂停";
            case "blocked" -> "受阻";
            case "usageLimited" -> "额度受限";
            case "budgetLimited" -> "预算用尽";
            case "completed","complete" -> "已完成";
            case "errored","failed" -> "失败";
            case "interrupted" -> "已中断";
            case "shutdown" -> "已关闭";
            case "pendingInit" -> "启动中";
            case "pending" -> "待执行";
            default -> "状态待确认";
        };
    }
    private JSONObject plan(){JSONObject p=data.optJSONObject("plan");return p==null?new JSONObject():p;}
    private JSONArray agents(){JSONArray a=data.optJSONArray("agents");return a==null?new JSONArray():a;}
    private int running(){
        int count=0;
        JSONArray list=agents();
        for(int i=0;i<list.length();i++)if("running".equals(list.optJSONObject(i).optString("status")))count++;
        return count;
    }
    void bind(String computer,String id,JSONObject current,boolean connected){
        String next=computer+"/"+id;
        if(!key.equals(next)){
            close();
            key=next;threadId=id;signature="";
            planning=prefs.getBoolean("mode/"+key,false);
            planSubmitted=prefs.getString("submitted/"+key,"");
            dismissed=prefs.getString("skipped/"+key,"");
        }
        JSONObject previous=data.optJSONObject("compaction");
        thread=current;
        online=connected&&current!=null&&current.optBoolean("ready")&&!current.optBoolean("metadataOnly");
        JSONObject tasks=current==null?null:current.optJSONObject("tasks");
        data=tasks==null?new JSONObject():tasks;
        JSONObject compact=data.optJSONObject("compaction");
        if(!signature.isEmpty()&&previous!=null&&"inProgress".equals(previous.optString("status"))&&compact!=null){
            String status=compact.optString("status");
            if("completed".equals(status))ui.toast("压缩完成 · "+usage());
            else if("failed".equals(status)||"interrupted".equals(status))ui.toast("压缩未完成，请检查电脑端状态");
        }
        String version=data.optString("version")+online+supported()+MobileState.activeTurnId(thread);
        if(signature.equals(version))return;
        signature=version;
        if(conflict!=null)conflict.setVisibility(editingVersion.equals(plan().optString("version"))?View.GONE:View.VISIBLE);
        button.setContentDescription("任务管理，"+running()+" 个子代理执行中");
        refreshBar();
        refreshDrawer();
    }
    private boolean supported(){return thread!=null&&thread.optBoolean("tasksSupported");}
    private boolean available(){
        if(!online)ui.toast("请等待聊天连接就绪");
        else if(!supported())ui.toast("请升级电脑插件和 Codex++ 实时兼容桥");
        else return true;
        return false;
    }
    private void refreshBar(){
        boolean hidden=menu.getVisibility()==View.VISIBLE;
        JSONObject g=data.optJSONObject("goal");
        goal.setVisibility(g==null||hidden?View.GONE:View.VISIBLE);
        if(g!=null)goal.setText("目标 · "+status(g.optString("status"))+"   "+g.optString("objective"));
        mode.setVisibility(planning&&!hidden?View.VISIBLE:View.GONE);
        JSONObject compact=data.optJSONObject("compaction");
        String action="";
        if(compact!=null&&"inProgress".equals(compact.optString("status")))action="正在压缩上下文…";
        String version=plan().optString("version");
        boolean pending=hasProposal()&&plan().optBoolean("awaitingApproval")&&!plan().optBoolean("streaming")
            &&!version.isEmpty()&&!planSubmitted.equals(version)&&MobileState.activeTurnId(thread).isEmpty();
        boolean ask=pending&&online&&!hidden&&!dismissed.equals(version)&&input.length()==0;
        prompt.setVisibility(ask?View.VISIBLE:View.GONE);
        input.setVisibility(ask?View.GONE:View.VISIBLE);
        if(toolbar!=null)toolbar.setVisibility(ask?View.GONE:View.VISIBLE);
        if(ask)mode.setVisibility(View.GONE);
        if(pending&&!ask&&!dismissed.equals(version))action="查看计划 · 编辑或确认执行  ›";
        notice.setText(action);
        notice.setVisibility(!hidden&&!action.isEmpty()?View.VISIBLE:View.GONE);
    }
    private boolean hasProposal(){return !plan().optString("body").isEmpty();}
    private void setMode(boolean enabled){
        planning=enabled;
        prefs.edit().putBoolean("mode/"+key,enabled).apply();
        refreshBar();
    }
    boolean prepare(JSONObject payload)throws Exception{
        if(!planning&&!prefs.contains("mode/"+key))return true;
        if(planning&&!available())return false;
        if("start".equals(payload.optString("op"))&&supported())payload.put("mode",planning?"plan":"default");
        else if(planning&&"queue".equals(payload.optString("op"))){ui.toast("计划模式请等待本轮结束再发送");return false;}
        return true;
    }
    double percent(){
        JSONObject metrics=UsagePresentation.latestTurnUsage(thread);
        return data.optDouble("contextPercent",metrics==null?Double.NaN:metrics.optDouble("contextPercent",Double.NaN));
    }
    String usage(){
        double percent=percent();
        return Double.isFinite(percent)?String.format(Locale.ROOT,"已用 %.1f%%",percent):"用量待确认";
    }
    void filter(String value){
        if(value.isEmpty()||"/／".indexOf(value.charAt(0))<0){dismissMenu();return;}
        choices.removeAllViews();
        for(String[] item:COMMANDS){
            if(!matches(value,item[0]))continue;
            LinearLayout row=new LinearLayout(ui.activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            Button icon=ui.icon(item[3],item[1],false);
            icon.setClickable(false);icon.setFocusable(false);
            row.addView(icon,ui.dp(46),ui.dp(46));
            LinearLayout labels=ui.vertical();
            TextView title=ui.text(item[1]+"    /"+item[0],15,ui.foreground);
            String hint=item[0].equals("compact")?item[2]+" · "+usage():item[0].equals("plan")&&planning?"退出计划模式":item[2];
            TextView description=ui.text(hint,12,ui.muted);
            for(TextView text:new TextView[]{title,description}){
                text.setTextIsSelectable(false);
                text.setPadding(0,ui.dp(2),ui.dp(6),ui.dp(2));
                labels.addView(text);
            }
            labels.setPadding(0,ui.dp(6),0,ui.dp(6));
            row.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
            row.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT,10),10,false));
            row.setOnClickListener(v->choose(item[0]));
            choices.addView(row);
        }
        menu.setVisibility(choices.getChildCount()==0?View.GONE:View.VISIBLE);
        menu.scrollTo(0,0);
        refreshBar();
    }
    boolean dismissMenu(){
        if(menu.getVisibility()!=View.VISIBLE)return false;
        menu.setVisibility(View.GONE);
        refreshBar();
        return true;
    }
    void touch(MotionEvent event){
        if(event.getAction()!=MotionEvent.ACTION_DOWN||menu.getVisibility()!=View.VISIBLE)return;
        Rect r=new Rect();
        for(View v:new View[]{menu,input})if(v.getGlobalVisibleRect(r)&&r.contains((int)event.getRawX(),(int)event.getRawY()))return;
        dismissMenu();
    }
    private void choose(String command){
        if(!available())return;
        input.setText("");
        switch(command){
            case "plan" -> setMode(!planning);
            case "goal" -> goalDetails();
            case "fork" -> confirm("创建聊天分支","保留原聊天，在新分支中继续当前对话。","创建",()->send(fields("op","fork"),r->{}));
            case "compact" -> {
                if(!MobileState.activeTurnId(thread).isEmpty()){ui.toast("请等待当前任务完成");return;}
                JSONObject c=data.optJSONObject("compaction");
                String previous=c==null?"":"\n上次压缩 · "+status(c.optString("status"));
                confirm("压缩上下文",usage()+previous,"压缩",()->send(fields("op","compact"),r->ui.toast("已提交压缩请求")));
            }
        }
    }
    private void send(JSONObject payload,Consumer<JSONObject> done){
        if(!available())return;
        try{payload.put("threadId",threadId);}catch(Exception e){return;}
        sender.send(payload,done);
    }
    private void confirm(String title,String message,String action,Runnable job){
        String original=key;
        ui.showChatDialog(new AlertDialog.Builder(ui.activity).setTitle(title).setMessage(message)
            .setNegativeButton("取消",null).setPositiveButton(action,(d,i)->{if(original.equals(key))job.run();}));
    }
    private LinearLayout scroll(Dialog dialog,String title){
        LinearLayout page=ui.panel(dialog,title);
        ScrollView scroll=new ScrollView(ui.activity);
        LinearLayout list=ui.vertical();
        scroll.addView(list);
        page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        return list;
    }
    private void action(LinearLayout group,String title,boolean primary,Runnable click){
        Button b=primary?ui.button(title):ui.secondaryButton(title);
        b.setOnClickListener(v->click.run());
        group.addView(b);
    }
    private EditText multiline(String value,String hint){
        EditText field=ui.field(hint);
        field.setSingleLine(false);field.setMinLines(3);field.setGravity(Gravity.TOP|Gravity.START);
        field.setText(value);
        return field;
    }
    private void goalDetails(){
        if(!data.optBoolean("goalReady",data.has("goal"))){ui.toast("目标尚未同步，请重新同步后再试");return;}
        JSONObject g=data.optJSONObject("goal");
        String version=data.optString("goalVersion");
        Dialog dialog=detail=ui.fullscreenDialog();
        LinearLayout page=scroll(dialog,g==null?"创建目标":"当前目标");
        if(g!=null){
            page.addView(ui.text(status(g.optString("status"))+" · 已用 "+g.optLong("tokensUsed")+" Token"
                +(g.isNull("tokenBudget")?" · 无预算上限":" / "+g.optLong("tokenBudget")),14,ui.accent));
        }
        EditText body=multiline(g==null?"":g.optString("objective"),"希望完成什么？");
        page.addView(body);
        EditText budget=ui.field("Token 预算（留空不限）");
        budget.setInputType(InputType.TYPE_CLASS_NUMBER);
        if(g!=null&&!g.isNull("tokenBudget"))budget.setText(g.optString("tokenBudget"));
        page.addView(budget);
        action(page,g==null?"创建目标":"保存修改",true,()->{
            String objective=body.getText().toString().trim();
            if(objective.isEmpty()){body.setError("请填写目标");return;}
            String tokens=budget.getText().toString();
            if(!tokens.isEmpty()&&!tokens.matches("[1-9][0-9]{0,14}")){budget.setError("请输入正整数");return;}
            JSONObject payload=fields("op","goal-set","version",version,"objective",objective,
                "tokenBudget",tokens.isEmpty()?JSONObject.NULL:Long.parseLong(tokens),"status",g==null?"active":null);
            send(payload,r->dialog.dismiss());
        });
        if(g!=null){
            boolean active="active".equals(g.optString("status"));
            if(!"complete".equals(g.optString("status")))action(page,active?"暂停目标":"恢复目标",false,()->
                send(fields("op","goal-set","version",version,"status",active?"paused":"active"),r->dialog.dismiss()));
            action(page,"取消目标",false,()->confirm("取消目标","将移除本次聊天的目标。","移除",()->
                send(fields("op","goal-clear","version",version),r->dialog.dismiss())));
        }
        dialog.show();
    }
    private void open(boolean showPlans){
        if(drawer!=null&&drawer.isShowing()){plans=showPlans;refreshDrawer();return;}
        plans=showPlans;
        drawer=split.panel(1);
        LinearLayout page=ui.panel(drawer,"");
        page.removeViewAt(0);
        LinearLayout tabs=new LinearLayout(ui.activity);
        agentTab=label("",ui.foreground);
        planTab=label("计划",ui.foreground);
        for(TextView tab:new TextView[]{agentTab,planTab}){
            tab.setGravity(Gravity.CENTER);
            tab.setOnClickListener(v->{plans=v==planTab;refreshDrawer();});
            tabs.addView(tab,new LinearLayout.LayoutParams(0,ui.dp(44),1));
        }
        Button close=ui.icon("close","关闭任务面板",false);
        close.setOnClickListener(v->drawer.dismiss());
        tabs.addView(close,new LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)));
        page.addView(tabs);
        ScrollView scroller=new ScrollView(ui.activity);
        content=ui.vertical();
        scroller.addView(content);
        page.addView(scroller,new LinearLayout.LayoutParams(-1,0,1));
        drawer.show();
        if(split.wide()){refreshDrawer();return;}
        int width=Math.min(ui.dp(460),ui.activity.getResources().getDisplayMetrics().widthPixels-ui.dp(16));
        drawer.getWindow().setLayout(width,-1);
        drawer.getWindow().setGravity(Gravity.END);
        page.setTranslationX(width);
        page.animate().translationX(0).setDuration(190).start();
        refreshDrawer();
    }
    private void refreshDrawer(){
        if(drawer==null||!drawer.isShowing())return;
        MessageBody.dispose(content);
        content.removeAllViews();
        agentTab.setSingleLine(true);
        agentTab.setText("子代理 · "+running());
        agentTab.setContentDescription("子代理，"+running()+" 个运行中");
        for(TextView tab:new TextView[]{agentTab,planTab}){
            boolean selected=plans==(tab==planTab);
            tab.setSelected(selected);
            tab.setTextColor(selected?ui.accent:ui.muted);
            tab.setBackground(ui.rounded(selected?ui.surface(48,50,54):Color.TRANSPARENT,10));
        }
        if(!online)content.addView(ui.text("连接未就绪 · 显示最近记录",13,ui.muted));
        else if(!supported()){content.addView(ui.text("请升级电脑插件和 Codex++ 实时兼容桥",14,ui.muted));return;}
        if(plans){renderPlan();return;}
        JSONArray rows=agents();
        if(rows.length()==0)content.addView(ui.text("当前聊天还没有子代理",14,ui.muted));
        for(int i=0;i<rows.length();i++){
            JSONObject agent=rows.optJSONObject(i);
            LinearLayout group=ui.vertical();
            group.setPadding(ui.dp(10),ui.dp(6),ui.dp(10),ui.dp(6));
            group.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT,10),10,false));
            String title=agent.optString("name")+" · "+status(agent.optString("status"))+"  ›";
            for(String line:new String[]{title,agent.optString("task"),agent.optString("result")}){
                if(line.isEmpty())continue;
                TextView view=ui.text(line,line.equals(title)?16:14,line.equals(title)?ui.accent:ui.foreground);
                view.setTextIsSelectable(false);
                view.setMaxLines(3);view.setEllipsize(TextUtils.TruncateAt.END);
                group.addView(view);
            }
            group.setOnClickListener(v->agentDetail(agent));
            content.addView(group);
        }
    }
    private void agentDetail(JSONObject agent){
        Dialog dialog=detail=ui.fullscreenDialog();
        LinearLayout list=scroll(dialog,agent.optString("name"));
        list.addView(ui.text(status(agent.optString("status")),14,ui.accent));
        for(String field:new String[]{"task","result"})if(!agent.optString(field).isEmpty())list.addView(ui.text(agent.optString(field),15,ui.foreground));
        dialog.show();
        if(!online){list.addView(ui.text("离线 · 暂时无法读取工作记录",14,ui.muted));return;}
        send(fields("op","agent-records","agentId",agent.optString("id")),result->{
            if(!dialog.isShowing())return;
            list.addView(ui.text("工作记录",17,ui.accent));
            for(String field:new String[]{"calls","records"}){
                JSONArray records=result.optJSONArray(field);
                if(records==null)continue;
                for(int i=0;i<records.length();i++){
                    JSONObject row=records.optJSONObject(i);
                    String text=row.has("tool")?row.optString("tool")+" · "+status(row.optString("status"))+"\n"+row.optString("message"):row.optString("text");
                    list.addView(ui.text(text.trim(),14,ui.foreground));
                }
            }
        });
    }
    private void renderPlan(){
        JSONObject p=plan();
        JSONArray steps=p.optJSONArray("steps");
        boolean draft=prefs.contains("draft/"+key);
        if(steps!=null&&steps.length()>0){
            int done=0;
            for(int i=0;i<steps.length();i++)if("completed".equals(steps.optJSONObject(i).optString("status")))done++;
            content.addView(ui.text("已完成 "+done+" / "+steps.length(),15,ui.accent));
            ProgressBar bar=new ProgressBar(ui.activity,null,android.R.attr.progressBarStyleHorizontal);
            bar.setMax(steps.length());bar.setProgress(done);
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(ui.accent));
            content.addView(bar,-1,ui.dp(8));
            if(!p.isNull("explanation"))content.addView(ui.text(p.optString("explanation"),14,ui.muted));
            for(int i=0;i<steps.length();i++){
                JSONObject step=steps.optJSONObject(i);
                String state=step.optString("status");
                content.addView(ui.text(status(state)+"   "+step.optString("step"),14,
                    "completed".equals(state)?ui.muted:"inProgress".equals(state)?ui.accent:ui.foreground));
            }
        }else if(!hasProposal())content.addView(ui.text("当前聊天还没有计划",14,ui.muted));
        if(hasProposal()){
            MessageBody.add(ui.activity,content,p.optString("body"),ui.foreground,ui.muted);
        }
        if(p.optBoolean("streaming")){content.addView(ui.text("正在生成计划…",14,ui.accent));return;}
        action(content,draft?"继续编辑草稿":"编辑计划",false,()->editPlan(draft));
        if(draft)action(content,"丢弃草稿",false,()->confirm("丢弃草稿","将保留电脑上的计划。","丢弃",()->{
            prefs.edit().remove("draft/"+key).apply();refreshDrawer();
        }));
        if((p.optBoolean("awaitingApproval")||steps!=null&&!MobileState.activeTurnId(thread).isEmpty())&&!draft){
            if(planSubmitted.equals(p.optString("version")))content.addView(ui.text("已提交 · 等待电脑更新计划",14,ui.muted));
            else action(content,MobileState.activeTurnId(thread).isEmpty()?"确认执行":"提交调整",true,()->applyPlan(p));
        }
        action(content,"继续讨论",false,()->{
            if(!available())return;
            skip();setMode(true);drawer.dismiss();input.requestFocus();
            input.post(()->ui.activity.getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(input,0));
        });
    }
    private void editPlan(boolean draft){
        JSONObject original=plan();
        if(draft)try{original=new JSONObject(prefs.getString("draft/"+key,"{}"));}catch(Exception ignored){}
        editingVersion=original.optString("version");
        Dialog dialog=editor=ui.fullscreenDialog();
        LinearLayout page=scroll(dialog,"编辑计划");
        conflict=ui.text("电脑计划有更新，已保留你的草稿。提交前请核对。",14,ui.accent);
        conflict.setVisibility(editingVersion.equals(plan().optString("version"))?View.GONE:View.VISIBLE);
        page.addView(conflict);
        EditText body=multiline(original.optString("body"),"计划正文");
        page.addView(body);
        page.addView(ui.text("执行步骤",15,ui.accent));
        LinearLayout rows=ui.vertical();
        page.addView(rows);
        JSONArray steps=original.optJSONArray("steps");
        if(steps!=null)for(int i=0;i<steps.length();i++)stepRow(rows,steps.optJSONObject(i).optString("step"));
        action(page,"添加步骤",false,()->stepRow(rows,"").requestFocus());
        action(page,"保存草稿",false,()->{
            saveDraft(editorValue(body,rows));dialog.dismiss();refreshDrawer();
        });
        action(page,"取消修改",false,dialog::dismiss);
        action(page,MobileState.activeTurnId(thread).isEmpty()?"确认执行":"提交调整",true,()->{
            JSONObject value=editorValue(body,rows);
            saveDraft(value);
            if(!editingVersion.equals(plan().optString("version"))){
                JSONObject latest=plan();
                confirm("电脑计划已变化","电脑最新计划\n\n"+planText(latest)+"\n\n保留草稿并以此版本为基础？","已核对",()->{
                    editingVersion=latest.optString("version");
                    conflict.setVisibility(editingVersion.equals(plan().optString("version"))?View.GONE:View.VISIBLE);
                });
            }else applyPlan(value);
        });
        dialog.setOnDismissListener(d->{conflict=null;editor=null;refreshDrawer();});
        dialog.show();
    }
    private EditText stepRow(LinearLayout rows,String text){
        LinearLayout row=new LinearLayout(ui.activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        Button drag=ui.icon("menu","长按拖动排序",false);
        drag.setOnLongClickListener(v->row.startDragAndDrop(ClipData.newPlainText("step",""),new View.DragShadowBuilder(row),row,0));
        row.addView(drag,ui.dp(44),ui.dp(48));
        EditText field=multiline(text,"步骤内容");
        field.setMinLines(1);
        row.addView(field,new LinearLayout.LayoutParams(0,-2,1));
        TextView remove=label("删除",ui.muted);
        remove.setOnClickListener(v->rows.removeView(row));
        row.addView(remove);
        row.setOnDragListener((v,event)->{
            if(!(event.getLocalState() instanceof LinearLayout moved)||moved.getParent()!=rows)return false;
            if(event.getAction()==DragEvent.ACTION_DROP&&moved!=row){
                int index=rows.indexOfChild(row);
                rows.removeView(moved);rows.addView(moved,index);
            }
            return true;
        });
        rows.addView(row);
        return field;
    }
    private JSONObject editorValue(EditText body,LinearLayout rows){
        JSONArray steps=new JSONArray();
        for(int i=0;i<rows.getChildCount();i++){
            String step=((EditText)((LinearLayout)rows.getChildAt(i)).getChildAt(1)).getText().toString().trim();
            if(!step.isEmpty())steps.put(fields("step",step));
        }
        return fields("version",editingVersion,"body",body.getText().toString().trim(),"steps",steps);
    }
    private void saveDraft(JSONObject value){prefs.edit().putString("draft/"+key,value.toString()).apply();}
    static String planText(JSONObject p){
        StringBuilder text=new StringBuilder(p.optString("body").trim());
        JSONArray steps=p.optJSONArray("steps");
        if(steps!=null&&steps.length()>0){
            text.append("\n\n执行步骤（以此顺序为准）\n");
            for(int i=0;i<steps.length();i++)text.append(i+1).append(". ").append(steps.optJSONObject(i).optString("step")).append('\n');
        }
        return text.toString().trim();
    }
    private void applyPlan(JSONObject value){
        String planBody=planText(value);
        if(planBody.isEmpty()){ui.toast("请填写计划正文或步骤");return;}
        String turnId=MobileState.activeTurnId(thread);
        String text=(turnId.isEmpty()?"请按以下计划执行，并同步步骤进度。":"请根据以下修改调整当前任务，先更新实际执行计划，再继续。")+"\n\n"+planBody;
        String version=value.optString("version");
        String origin=key;
        send(fields("op","plan-apply","turnId",turnId,"version",version,"text",text),r->{
            if(!origin.equals(key))return;
            planSubmitted=version;
            prefs.edit().putString("submitted/"+key,version).remove("draft/"+key).apply();
            setMode(false);
            if(editor!=null)editor.dismiss();
            if(drawer!=null)drawer.dismiss();
            refreshBar();
            ui.toast(r.optBoolean("steered")?"调整已提交，等待电脑更新计划":"已提交执行");
        });
    }
    void close(){
        dismissMenu();
        if(editor!=null)editor.dismiss();
        if(drawer!=null)drawer.dismiss();
        if(detail!=null)detail.dismiss();
    }
}
