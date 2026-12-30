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
import java.util.Collections;
import java.util.List;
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
    private static final int MAX_QUERY_LENGTH = java.util.Arrays.stream(COMMANDS)
        .mapToInt(row -> Math.max(row[0].length(), row[1].length())).max().orElse(0);
    private final UiKit ui;
    private final ComposerEditText input;
    private final SharedPreferences prefs;
    private final Sender sender;
    private final Runnable requestCompact;
    private final ScrollView menu;
    private final LinearLayout choices;
    private final TextView goal, mode, notice;
    private final Button button;
    private String key="", threadId="", signature="", editingVersion="", planSubmitted="";
    private JSONObject thread, data=new JSONObject();
    private boolean online, planning, composingGoal;
    private int selectedTab;
    private TextView goalTab, changesTab;
    private static final int CHANGES = 8;
    private String computer="";
    private FileChanges.Access changeAccess=new FileChanges.Access();
    private boolean changesAllowed;
    private List<ChatRows.Row> changeSource = Collections.emptyList();
    private FileChangeList changes;
    private ListView changeList;
    private ScrollView scroller;
    private Dialog diffDialog;
    private FileChanges.Edit shownEdit;
    private String goalVersion="";
    private Dialog drawer, editor, detail;
    private LinearLayout content;
    private TextView agentTab, planTab, conflict;

    private final SplitHost split;
    private final LinearLayout prompt;
    private Consumer<Boolean> onPromptChanged;
    private boolean lastAsk;
    private String dismissed="";
    private String drawerKey="";
    private RichMessageView livePlan;
    private final java.util.LinkedHashSet<String> history=new java.util.LinkedHashSet<>();

    TaskPanel(UiKit ui, SplitHost split, LinearLayout dock, ComposerEditText input, Button button, Sender sender,
              Runnable requestCompact) {
        this.split=split;
        this.ui=ui;
        this.input=input;
        this.sender=sender;
        this.requestCompact=requestCompact;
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
        goal.setOnClickListener(v->{
            boolean expand=goal.getMaxLines()==1;
            goal.setSingleLine(!expand);
            goal.setMaxLines(expand?4:1);
        });
        notice=label("",ui.accent);
        notice.setOnClickListener(v->open(true));
        mode=label("",ui.muted);
        mode.setTextSize(12);
        mode.setSingleLine(true);
        mode.setGravity(Gravity.CENTER_VERTICAL);
        mode.setOnClickListener(v->{if(composingGoal)finishGoal();else setMode(false);});
        boolean landscape=ui.activity.getResources().getConfiguration().orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout bar=landscape?new LinearLayout(ui.activity):dock;
        if(landscape)dock.addView(bar,new LinearLayout.LayoutParams(-1,-2));
        for(TextView item:new TextView[]{goal,notice}){
            item.setVisibility(View.GONE);
            item.setSingleLine(true);
            item.setEllipsize(TextUtils.TruncateAt.END);
            bar.addView(item,landscape?new LinearLayout.LayoutParams(0,-2,1):
                new LinearLayout.LayoutParams(-1,-2));
        }
        prompt=ui.vertical();
        prompt.setBackground(ui.cardSurface(38,38,38,16));
        prompt.setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14));
        prompt.setVisibility(View.GONE);
        LinearLayout.LayoutParams promptLp=new LinearLayout.LayoutParams(-1,-2);
        promptLp.topMargin=ui.dp(8);
        dock.addView(prompt,promptLp);

        LinearLayout title=new LinearLayout(ui.activity);
        title.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading=ui.text("实施此计划？",15,ui.foreground);
        heading.setTypeface(null,android.graphics.Typeface.BOLD);
        heading.setTextIsSelectable(false);
        title.addView(heading,new LinearLayout.LayoutParams(0,-2,1));
        Button close=ui.icon("close","关闭",false);
        close.setPadding(ui.dp(8),ui.dp(8),ui.dp(8),ui.dp(8));
        close.setOnClickListener(v->skip());
        title.addView(close,new LinearLayout.LayoutParams(ui.dp(36),ui.dp(36)));
        prompt.addView(title,new LinearLayout.LayoutParams(-1,-2));

        LinearLayout yes=new LinearLayout(ui.activity);
        yes.setGravity(Gravity.CENTER_VERTICAL);
        yes.setPadding(ui.dp(12),0,ui.dp(12),0);
        yes.setBackground(ui.pressable(ui.rounded(ui.surface(49,49,49),10),10,false));
        yes.setClickable(true);
        yes.setFocusable(true);
        FrameLayout badge=new FrameLayout(ui.activity);
        badge.setBackground(ui.rounded(ui.foreground,6));
        View dot=new View(ui.activity);
        dot.setBackground(ui.rounded(ui.background,3));
        badge.addView(dot,new FrameLayout.LayoutParams(ui.dp(6),ui.dp(6),Gravity.CENTER));
        LinearLayout.LayoutParams badgeLp=new LinearLayout.LayoutParams(ui.dp(20),ui.dp(20));
        badgeLp.rightMargin=ui.dp(10);
        yes.addView(badge,badgeLp);
        TextView yesText=ui.text("是，实施此计划",14,ui.foreground);
        yesText.setTextIsSelectable(false);
        yesText.setTypeface(null,android.graphics.Typeface.BOLD);
        yes.addView(yesText,new LinearLayout.LayoutParams(0,-2,1));
        ImageView arrowIcon=new ImageView(ui.activity);
        arrowIcon.setImageDrawable(new UiIcon("arrowRight",ui.muted));
        yes.addView(arrowIcon,new LinearLayout.LayoutParams(ui.dp(18),ui.dp(18)));
        yes.setOnClickListener(v->{
            if(prefs.contains("draft/"+key))editPlan(true);
            else if(MobileState.activeTurnId(thread).isEmpty()&&plan().optBoolean("awaitingApproval"))applyPlan(plan());
        });
        LinearLayout.LayoutParams yesLp=new LinearLayout.LayoutParams(-1,ui.dp(44));
        yesLp.topMargin=ui.dp(10);
        yesLp.bottomMargin=ui.dp(10);
        prompt.addView(yes,yesLp);

        LinearLayout bottom=new LinearLayout(ui.activity);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout change=new LinearLayout(ui.activity);
        change.setGravity(Gravity.CENTER_VERTICAL);
        change.setPadding(ui.dp(4),ui.dp(6),ui.dp(8),ui.dp(6));
        change.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT,8),8,false));
        change.setClickable(true);
        change.setFocusable(true);
        ImageView pencil=new ImageView(ui.activity);
        pencil.setImageDrawable(new UiIcon("edit",ui.muted));
        LinearLayout.LayoutParams pencilLp=new LinearLayout.LayoutParams(ui.dp(16),ui.dp(16));
        pencilLp.rightMargin=ui.dp(8);
        change.addView(pencil,pencilLp);
        TextView changeText=ui.text("不，告诉 Codex 该如何调整",13,ui.muted);
        changeText.setTextIsSelectable(false);
        changeText.setSingleLine(true);
        changeText.setEllipsize(TextUtils.TruncateAt.END);
        change.addView(changeText,new LinearLayout.LayoutParams(0,-2,1));
        change.setOnClickListener(v->{
            skip();
            setMode(true);
            input.requestFocus();
            input.post(()->ui.activity.getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(input,0));
        });
        bottom.addView(change,new LinearLayout.LayoutParams(0,-2,1));
        TextView skip=ui.text("跳过",13,ui.foreground);
        skip.setTextIsSelectable(false);
        skip.setGravity(Gravity.CENTER);
        skip.setMinHeight(ui.dp(32));
        skip.setPadding(ui.dp(14),ui.dp(5),ui.dp(14),ui.dp(5));
        skip.setBackground(ui.pressable(ui.cardSurface(38,38,38,18),18,false));
        skip.setOnClickListener(v->skip());
        LinearLayout.LayoutParams skipLp=new LinearLayout.LayoutParams(-2,-2);
        skipLp.leftMargin=ui.dp(10);
        bottom.addView(skip,skipLp);
        prompt.addView(bottom,new LinearLayout.LayoutParams(-1,-2));
        input.dismissMenu=this::dismissMenu;
    }
    void onPromptVisibilityChanged(Consumer<Boolean> listener){
        this.onPromptChanged=listener;
        if(listener!=null)listener.accept(lastAsk);
    }
    void attachComposer(LinearLayout controls){
        mode.setVisibility(View.GONE);
        controls.addView(mode,2,new LinearLayout.LayoutParams(-2,ui.dp(44)));
    }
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
    private static boolean canFilter(CharSequence value) {
        return value.length() > 0 && value.length() - 1 <= MAX_QUERY_LENGTH && "/／".indexOf(value.charAt(0)) >= 0;
    }
    static boolean matches(CharSequence value,String command){
        if (!canFilter(value)) return false;
        String query=value.toString().substring(1).toLowerCase(Locale.ROOT);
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
    void bind(String computer,String id,JSONObject current,JSONObject state){
        String next=computer+"/"+id;
        if(!key.equals(next)){
            close();
            this.computer=computer;
            key=next;threadId=id;signature="";data=new JSONObject();
            history.clear();
            goal.setSingleLine(true);
            composingGoal=prefs.getBoolean("goalMode/"+key,false);
            goalVersion=prefs.getString("goalVersion/"+key,"");
            planning=prefs.getBoolean("mode/"+key,false);
            planSubmitted=prefs.getString("submitted/"+key,"");
            dismissed=prefs.getString("skipped/"+key,"");
        }
        JSONObject previous=data.optJSONObject("compaction");
        thread=current;
        changesAllowed=current!=null&&id.equals(current.opt("id"))
            &&changeAccess.allows(state,computer,id,SessionService.archives.hides(computer,id));
        boolean removed=!changesAllowed&&!changeSource.isEmpty();
        if(removed)clearChanges();
        online=state.optBoolean("online")&&current!=null&&current.optBoolean("ready")&&!current.optBoolean("metadataOnly");
        JSONObject tasks=current==null?null:current.optJSONObject("tasks");
        if(tasks!=null&&(online||data.length()==0))
            data=mergeTasks(data,tasks);
        JSONObject compact=data.optJSONObject("compaction");
        if(!signature.isEmpty()&&previous!=null&&"inProgress".equals(previous.optString("status"))&&compact!=null){
            String status=compact.optString("status");
            if("completed".equals(status))ui.toast("压缩完成 · "+usage());
            else if("failed".equals(status)||"interrupted".equals(status))ui.toast("压缩未完成，请检查电脑端状态");
        }
        int mask=mask();
        button.setVisibility(mask==0?View.GONE:View.VISIBLE);
        if(mask==0&&drawer!=null&&drawer.isShowing())drawer.dismiss();
        String version=data.optString("version")+":"+mask+online+supported()+MobileState.activeTurnId(thread);
        if(!removed&&signature.equals(version))return;
        signature=version;
        if(conflict!=null)conflict.setVisibility(editingVersion.equals(plan().optString("version"))?View.GONE:View.VISIBLE);
        describeButton();
        refreshBar();
        refreshDrawer();
    }
    private boolean supported(){return thread!=null&&thread.optBoolean("tasksSupported");}
    private void describeButton(){
        button.setContentDescription("任务管理"+(changeSource.isEmpty()?"":"，文件变更")+"，"+running()+" 个子代理执行中");
    }
    private int mask(){return tabMask(data)|(history.isEmpty()?0:2)|(changeSource.isEmpty()?0:CHANGES);}
    void history(List<ChatRows.Row> rows){
        java.util.LinkedHashSet<String> loaded=new java.util.LinkedHashSet<>();
        FileChanges.Source edits=new FileChanges.Source();
        for(ChatRows.Row row:rows){
            if("plan".equals(row.type)&&!row.data.optBoolean("streaming"))loaded.add(row.data.optString("text"));
            if(changesAllowed)edits.accept(row);
        }
        boolean tabsChanged=edits.records().isEmpty()!=changeSource.isEmpty();
        if(!FileChanges.same(changeSource,edits.records())){
            if(edits.records().isEmpty())clearChanges();
            else{
                changeSource=edits.records();
                if(selectedTab==CHANGES&&drawer!=null&&drawer.isShowing()){
                    changes.update(changeSource);
                    if(shownEdit!=null&&!changes.contains(shownEdit))dismissDiff();
                }else if(changes!=null&&changes.getCount()>0)changes.update(Collections.emptyList());
            }
        }
        boolean plansChanged=!loaded.equals(history);
        if(!tabsChanged&&!plansChanged)return;
        history.clear();
        history.addAll(loaded);
        describeButton();
        button.setVisibility(mask()==0?View.GONE:View.VISIBLE);
        if(mask()==0&&drawer!=null&&drawer.isShowing())drawer.dismiss();
        if(plansChanged&&selectedTab==2)drawerKey="";
        refreshDrawer();
    }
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
        mode.setText(composingGoal?"目标":"计划");
        UiIcon symbol=new UiIcon(composingGoal?"goal":"bulb",ui.muted);
        symbol.setBounds(0,0,ui.dp(16),ui.dp(16));
        mode.setCompoundDrawables(symbol,null,null,null);
        mode.setCompoundDrawablePadding(ui.dp(3));
        input.setHint(composingGoal?"描述你的目标，并设定可衡量的预期成果":planning?"描述你的任务以生成计划":"发送消息");
        JSONObject compact=data.optJSONObject("compaction");
        String action="";
        if(compact!=null&&"inProgress".equals(compact.optString("status")))action="正在压缩上下文…";
        String version=plan().optString("version");
        boolean pending=hasProposal()&&plan().optBoolean("awaitingApproval")&&!plan().optBoolean("streaming")
            &&!version.isEmpty()&&!planSubmitted.equals(version)&&MobileState.activeTurnId(thread).isEmpty();
        boolean ask=pending&&online&&!hidden&&!composingGoal&&!dismissed.equals(version)&&input.length()==0;
        mode.setVisibility(!ask&&(planning||composingGoal)?View.VISIBLE:View.GONE);
        prompt.setVisibility(ask?View.VISIBLE:View.GONE);
        if(ask!=lastAsk){
            lastAsk=ask;
            if(onPromptChanged!=null)onPromptChanged.accept(ask);
        }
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
    double liveContextPercent(){
        return UsagePresentation.contextPercent(thread==null?null:thread.optJSONObject("tasks"));
    }
    String usage(){
        return UsagePresentation.currentContextText(UsagePresentation.latestTurnUsage(thread),liveContextPercent());
    }
    void filter(CharSequence value){
        if (!canFilter(value)) { dismissMenu(); return; }
        String commandText = value.toString();
        choices.removeAllViews();
        for(String[] item:COMMANDS){
            if(!matches(commandText,item[0]))continue;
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
            case "plan" -> {if(composingGoal)finishGoal();setMode(!planning);}
            case "goal" -> {
                if(!data.optBoolean("goalReady",data.has("goal"))){ui.toast("请等待目标同步");return;}
                composingGoal=true;
                goalVersion=data.optString("goalVersion");
                prefs.edit().putBoolean("goalMode/"+key,true).putString("goalVersion/"+key,goalVersion).apply();
                JSONObject g=data.optJSONObject("goal");
                input.setText(g==null?"":g.optString("objective"));
                input.setSelection(input.length());
                refreshBar();
            }
            case "fork" -> confirm("创建聊天分支","保留原聊天，在新分支中继续当前对话。","创建",()->send(fields("op","fork"),r->{}));
            case "compact" -> requestCompact.run();
        }
    }

    record CompactTarget(String computer, String chat, int generation, int selection, String turn, String version) {
        private static CompactTarget from(JSONObject thread, String computer, String chat, int generation, int selection) {
            if (thread == null || !chat.equals(thread.opt("id")) || !thread.optBoolean("ready")
                    || !thread.optBoolean("writable") || !thread.optBoolean("tasksSupported")
                    || thread.optBoolean("metadataOnly") || thread.optBoolean("ownerPending") || thread.optBoolean("historyPending")
                    || thread.optJSONArray("approvals") != null && thread.optJSONArray("approvals").length() > 0
                    || thread.optJSONArray("questions") != null && thread.optJSONArray("questions").length() > 0
                    || "active".equals(thread.optString("runtimeStatus")) || ConversationStatus.working(thread)
                    || !MobileState.activeTurnId(thread).isEmpty()) return null;
            JSONObject tasks = thread.optJSONObject("tasks");
            if (tasks == null || !(tasks.opt("version") instanceof String version) || version.isEmpty()) return null;
            JSONObject compact = tasks.optJSONObject("compaction");
            if (compact != null && "inProgress".equals(compact.optString("status"))) return null;
            JSONArray turns = thread.optJSONArray("turns");
            JSONObject last = turns == null ? null : turns.optJSONObject(turns.length() - 1);
            if (last == null || !(last.opt("id") instanceof String turn) || turn.isEmpty()
                    || "inProgress".equals(last.optString("status"))) return null;
            return new CompactTarget(computer, chat, generation, selection, turn, version);
        }

        static CompactTarget capture(JSONObject shown, JSONObject latest, String computer, String chat,
                                     int generation, int selection) {
            if (latest == null || !latest.optBoolean("online") || !ChatCatalog.contains(latest, computer, chat)
                    || !chat.equals(latest.optString("selectedThreadId", chat))) return null;
            CompactTarget target = from(shown, computer, chat, generation, selection);
            if (target == null) return null;
            JSONArray threads = latest.optJSONArray("threads");
            for (int i = 0; threads != null && i < threads.length(); i++) {
                JSONObject row = threads.optJSONObject(i);
                if (row != null && chat.equals(row.opt("id"))) {
                    return target.equals(from(row, computer, chat, generation, selection)) ? target : null;
                }
            }
            return null;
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
    private void finishGoal(){
        composingGoal=false;
        prefs.edit().remove("goalMode/"+key).remove("goalVersion/"+key).apply();
        refreshBar();
    }
    boolean composingGoal(){return composingGoal;}
    boolean submitGoal(boolean files){
        if(!composingGoal)return false;
        if(files){ui.toast("目标仅支持文字，请先移除附件");return true;}
        String text=input.getText().toString(),origin=key;
        if(text.trim().isEmpty()){input.setError("请填写目标");return true;}
        if(!goalVersion.equals(data.optString("goalVersion"))){
            ui.toast("电脑目标已更新，请在目标栏核对后重新编辑");return true;
        }
        send(fields("op","goal-set","version",goalVersion,"objective",text.trim(),
            "status",data.optJSONObject("goal")==null?"active":null),r->{
            if(origin.equals(key)&&text.equals(input.getText().toString())){
                input.setText("");finishGoal();
            }
        });
        return true;
    }
    private void renderGoal(){
        if(!data.optBoolean("goalReady",data.has("goal"))){ui.toast("目标尚未同步，请重新同步后再试");return;}
        JSONObject g=data.optJSONObject("goal");
        String version=data.optString("goalVersion");
        LinearLayout page=content;
        Dialog dialog=drawer;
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
    }
    static JSONObject mergeTasks(JSONObject previous,JSONObject incoming){
        JSONObject next=fields();
        for(java.util.Iterator<String> it=incoming.keys();it.hasNext();){
            String k=it.next();
            try{next.put(k,incoming.opt(k));}catch(Exception e){throw new IllegalArgumentException(e);}
        }
        for(String k:new String[]{"agents","plan","goal","goalVersion"}){
            boolean goalField=k.startsWith("goal");
            if(goalField?incoming.optBoolean("goalReady",incoming.has("goal")):incoming.has(k))continue;
            try{next.put(k,previous.opt(k));}catch(Exception e){throw new IllegalArgumentException(e);}
        }
        return next;
    }
    static int tabMask(JSONObject data){
        JSONObject p=data.optJSONObject("plan");
        JSONArray steps=p==null?null:p.optJSONArray("steps"),agents=data.optJSONArray("agents");
        return (agents!=null&&agents.length()>0?1:0)
            |(p!=null&&(!p.optString("body").trim().isEmpty()||steps!=null&&steps.length()>0||p.optBoolean("streaming"))?2:0)
            |(data.optJSONObject("goal")!=null?4:0);
    }
    private int tabBit(TextView tab){
        return tab==agentTab?1:tab==planTab?2:tab==goalTab?4:CHANGES;
    }
    static int visibleTab(int mask,int selected){
        return (mask&selected)!=0?selected:Integer.lowestOneBit(mask);
    }
    private void revealTab(TextView tab){
        if(tab.isSelected()&&tab.isShown())tab.requestRectangleOnScreen(new Rect(0,0,tab.getWidth(),tab.getHeight()),true);
    }
    private void open(boolean showPlans){
        selectedTab=showPlans?2:1;
        if(drawer!=null&&drawer.isShowing()){refreshDrawer();return;}
        drawer=split.taskPanel();
        drawerKey="";
        LinearLayout page=ui.panel(drawer,"");
        page.removeViewAt(0);
        LinearLayout bar=new LinearLayout(ui.activity);
        HorizontalScrollView strip=new HorizontalScrollView(ui.activity);
        strip.setFillViewport(true);
        LinearLayout tabs=new LinearLayout(ui.activity);
        strip.addView(tabs);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(strip,new LinearLayout.LayoutParams(0,-2,1));
        agentTab=label("",ui.foreground);
        planTab=label("计划",ui.foreground);
        goalTab=label("目标",ui.foreground);
        changesTab=label("变更",ui.foreground);
        for(TextView tab:new TextView[]{agentTab,planTab,goalTab,changesTab}){
            tab.setSingleLine(true);
            tab.setMinimumHeight(ui.dp(44));
            tab.setGravity(Gravity.CENTER);
            tab.setOnClickListener(v->{selectedTab=tabBit(tab);refreshDrawer();});
            tab.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
                if(v.isSelected()&&(l!=ol||r!=or))v.post(()->revealTab(tab));
            });
            tabs.addView(tab,new LinearLayout.LayoutParams(-2,-2,1));
        }
        strip.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(r-l!=or-ol)for(int i=0;i<tabs.getChildCount();i++){
                TextView tab=(TextView)tabs.getChildAt(i);
                if(tab.isSelected())v.post(()->revealTab(tab));
            }
        });
        Button close=ui.icon("close","关闭任务面板",false);
        close.setOnClickListener(v->drawer.dismiss());
        bar.addView(close,new LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)));
        page.addView(bar);
        scroller=new ScrollView(ui.activity);
        content=ui.vertical();
        scroller.addView(content);
        page.addView(scroller,new LinearLayout.LayoutParams(-1,0,1));
        changes=new FileChangeList(ui);
        changeList=new ListView(ui.activity);
        changeList.setDivider(null);
        changeList.setAdapter(changes);
        changeList.setVisibility(View.GONE);
        changeList.setOnItemClickListener((parent,view,position,id)->{
            if(parent==changeList&&selectedTab==CHANGES&&position>=0&&position<changes.getCount()
                &&changes.getItem(position) instanceof FileChanges.Edit edit&&view.getTag()==edit&&!edit.diff().isEmpty())showDiff(edit);
        });
        page.addView(changeList,new LinearLayout.LayoutParams(-1,0,1));
        // SplitHost.Pane removes the page directly, without Dialog's dismiss listener.
        page.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View v){}
            @Override public void onViewDetachedFromWindow(View v){
                if(changeList.getParent()!=v)return;
                dismissDiff();
                changes.update(Collections.emptyList());
                drawerKey="";
            }
        });
        drawer.show();
        if(split.wide()){refreshDrawer();return;}
        int width=Math.min(ui.dp(460),ui.activity.getResources().getDisplayMetrics().widthPixels-ui.dp(16));
        drawer.getWindow().setLayout(width,-1);
        drawer.getWindow().setGravity(Gravity.END);
        refreshDrawer();
    }
    private void refreshDrawer(){
        if(drawer==null||!drawer.isShowing())return;
        agentTab.setSingleLine(true);
        agentTab.setText("子代理 "+running());
        agentTab.setContentDescription("子代理，"+running()+" 个运行中");
        int mask=mask();
        if(mask==0){drawer.dismiss();return;}
        selectedTab=visibleTab(mask,selectedTab);
        for(TextView tab:new TextView[]{agentTab,planTab,goalTab,changesTab}){
            int bit=tabBit(tab);
            tab.setVisibility((mask&bit)==0?View.GONE:View.VISIBLE);
            boolean selected=selectedTab==bit;
            if(selected&&!tab.isSelected())tab.post(()->revealTab(tab));
            tab.setSelected(selected);
            tab.setTextColor(selected?ui.accent:ui.muted);
            tab.setBackground(ui.rounded(selected?ui.surface(48,50,54):Color.TRANSPARENT,10));
        }
        scroller.setVisibility(selectedTab==CHANGES?View.GONE:View.VISIBLE);
        changeList.setVisibility(selectedTab==CHANGES?View.VISIBLE:View.GONE);
        if(selectedTab==CHANGES){
            if(!"changes".equals(drawerKey)){
                livePlan=null;
                MessageBody.dispose(content);
                content.removeAllViews();
                drawerKey="changes";
                changes.update(changeSource);
            }
            return;
        }
        JSONObject p=plan();
        boolean generating=selectedTab==2&&p.optBoolean("streaming");
        String next=selectedTab+":"+online+":"+supported()+":"+(selectedTab==1?agents().toString():
            selectedTab==4?data.optString("goalVersion"):generating?"live/"+p.optString("turnId"):
            p.optString("version")+prefs.contains("draft/"+key)+planSubmitted+MobileState.activeTurnId(thread));
        if(next.equals(drawerKey)){
            if(generating&&livePlan!=null)livePlan.setMarkdown(p.optString("body"),true);
            return;
        }
        drawerKey=next;
        livePlan=null;
        MessageBody.dispose(content);
        content.removeAllViews();
        if(!online)content.addView(ui.text("连接未就绪 · 显示最近记录",13,ui.muted));
        else if(!supported()){content.addView(ui.text("请升级电脑插件和 Codex++ 实时兼容桥",14,ui.muted));return;}
        if(selectedTab==2){renderPlan();return;}
        if(selectedTab==4){renderGoal();return;}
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
    private void showDiff(FileChanges.Edit edit){
        JSONObject latest=SessionService.latest;
        if(!changesAllowed||SessionService.archives.hides(computer,threadId)
                ||latest!=null&&!ChatCatalog.contains(latest,computer,threadId)){
            changesAllowed=false;
            clearChanges();
            describeButton();
            button.setVisibility(mask()==0?View.GONE:View.VISIBLE);
            refreshDrawer();
            return;
        }
        dismissDiff();
        shownEdit=edit;
        Dialog dialog=diffDialog=ui.fullscreenDialog();
        LinearLayout page=scroll(dialog,"文件变更");
        page.addView(ui.text(edit.path().isEmpty()?edit.name():edit.path(),14,ui.foreground));
        page.addView(ui.text(edit.lines().isEmpty()?"行数未知":edit.lines(),13,ui.muted));
        if(edit.partial())page.addView(ui.text("工具记录已截断，差异可能不完整",13,ui.muted));
        TextView body=ui.text(edit.diff(),13,ui.foreground);
        body.setTypeface(android.graphics.Typeface.MONOSPACE);
        body.setTextIsSelectable(true);
        body.setTextDirection(View.TEXT_DIRECTION_LTR);
        page.addView(body);
        dialog.setOnDismissListener(d->{if(diffDialog==dialog){diffDialog=null;shownEdit=null;}});
        dialog.show();
    }
    void dismissDiff(){
        if(diffDialog!=null)diffDialog.dismiss();
        diffDialog=null;
        shownEdit=null;
    }
    private void clearChanges(){
        dismissDiff();
        if(changes!=null)changes.update(Collections.emptyList());
        changeSource=Collections.emptyList();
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
        }
        if(hasProposal()||p.optBoolean("streaming")){
            livePlan=MessageBody.add(ui.activity,content,p.optString("body"),ui.foreground,ui.muted,p.optBoolean("streaming"),null);
        }
        if(p.optBoolean("streaming")){content.addView(ui.text("正在生成计划…",14,ui.accent));return;}
        for(String old:history)if(!old.equals(p.optString("body"))){
            TextView link=label("历史计划 · "+old.split("\n",2)[0],ui.muted);
            link.setSingleLine(true);
            link.setEllipsize(TextUtils.TruncateAt.END);
            link.setOnClickListener(v->{
                Dialog dialog=detail=ui.fullscreenDialog();
                LinearLayout page=scroll(dialog,"历史计划");
                MessageBody.add(ui.activity,page,old,ui.foreground,ui.muted);
                dialog.setOnDismissListener(d->MessageBody.dispose(page));
                dialog.show();
            });
            content.addView(link);
        }
        if(!hasProposal()&&(steps==null||steps.length()==0))return;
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
        boolean original=turnId.isEmpty()&&plan().optBoolean("awaitingApproval")&&planBody.equals(planText(plan()));
        String text=original?"Please implement the plan.":turnId.isEmpty()?planBody:"请根据以下修改调整当前任务，先更新实际执行计划，再继续。\n\n"+planBody;
        String version=value.optString("version");
        String origin=key;
        send(fields("op","plan-apply","turnId",turnId,"version",version,"text",text,
            "confirmOriginal",original,"editedPlan",!original&&turnId.isEmpty()),r->{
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
        changesAllowed=false;
        changeAccess=new FileChanges.Access();
        clearChanges();
    }
}
