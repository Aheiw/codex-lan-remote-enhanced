package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/** Presentation data only; prepare off the UI thread, instantiate views on demand. */
final class ChatRows {
    private static final java.util.regex.Pattern MY_REQUEST_HEADER = java.util.regex.Pattern.compile("(?m)^## My request:\\s*");
    private static final java.util.regex.Pattern IMAGE_TAG = java.util.regex.Pattern.compile("<image\\b[^>]*>\\s*(?:</image>)?");
    private static final java.util.regex.Pattern FILE_CITATION = java.util.regex.Pattern.compile(":{1,2}codex-file-citation\\{(?:[^}\\\"'\\r\\n]|\\\"[^\\\"\\r\\n]*\\\"|'[^'\\r\\n]*')*\\}");
    private static final java.util.regex.Pattern VISUAL_DIRECTIVE = java.util.regex.Pattern.compile("\\uE200visualize\\uE202[^\\uE201]*\\uE201");
    private static final java.util.regex.Pattern TRAILING_VISUAL_DIRECTIVE = java.util.regex.Pattern.compile("\\uE200visualize(?:\\uE202[^\\uE201]*)?$");
    private static final java.util.regex.Pattern EXCESS_NEWLINES = java.util.regex.Pattern.compile("\\n{3,}");
    private static final java.util.regex.Pattern AMBIENT_MY_REQUEST = java.util.regex.Pattern.compile("^#{1,6}\\s*My request:\\s*");
    private static final java.util.regex.Pattern NAV_MY_REQUEST = java.util.regex.Pattern.compile("^#+\\s*My request:\\s*");

    static String stripAmbient(String value){
        String text=value.trim();boolean changed=false;
        for(int pass=0;pass<24;pass++){
            String close=null;
            if(text.startsWith("<in-app-browser-context source=\"ambient-ui-state\""))close="</in-app-browser-context>";
            else if(text.startsWith("<external_codex_apps_open_page>"))close="</external_codex_apps_open_page>";
            if(close!=null){int end=text.indexOf(close);if(end<0)break;text=text.substring(end+close.length()).trim();changed=true;continue;}
            if(changed){String next=AMBIENT_MY_REQUEST.matcher(text).replaceFirst("").trim();if(!next.equals(text)){text=next;continue;}}
            break;
        }
        return changed?text:value;
    }
    static String userText(String value){
        String text=stripAmbient(value),wrapper=text.trim();
        if("Please implement the plan.".equals(wrapper))return "是，实施此计划";
        if(wrapper.startsWith("# Files mentioned by the user:")||wrapper.startsWith("# Files pasted by the user:")){
            text=wrapper;
            java.util.regex.Matcher request=MY_REQUEST_HEADER.matcher(text);
            if(request.find())text=text.substring(request.end()).trim();
            else text="";
            text=IMAGE_TAG.matcher(text).replaceAll("").trim();
            return text.isEmpty()?"附件":displayText(text);
        }
        return text.isEmpty()?"已同步页面上下文":displayText(text);
    }
    // Match String.trim()'s whitespace boundary without copying a streaming reply.
    private static int firstContent(String text) {
        int i = 0;
        while (i < text.length() && text.charAt(i) <= ' ') i++;
        return i;
    }
    private static String stripVisualDirectives(String value) {
        if (!value.contains("\uE200visualize")) return value;
        String clean = VISUAL_DIRECTIVE.matcher(value).replaceAll("");
        return TRAILING_VISUAL_DIRECTIVE.matcher(clean).replaceAll("");
    }
    static String displayText(String value){
        String clean=value.contains(":codex-file-citation{") ? FILE_CITATION.matcher(value).replaceAll("") : value;
        clean = stripVisualDirectives(clean);
        if(!clean.equals(value))value=EXCESS_NEWLINES.matcher(clean).replaceAll("\n\n").trim();
        if (!value.startsWith("<send_user_message_question_reply>", firstContent(value))) return value;
        String trimmed=value.trim();
        if(!trimmed.endsWith("</send_user_message_question_reply>"))return value;
        try{
            Object parsed=new org.json.JSONTokener(trimmed.substring(34,trimmed.length()-35)).nextValue();
            JSONArray replies=parsed instanceof JSONArray?(JSONArray)parsed:new JSONArray().put(parsed);StringBuilder result=new StringBuilder();
            for(int i=0;i<replies.length();i++){JSONObject reply=replies.getJSONObject(i);if(result.length()>0)result.append("\n\n");String question=reply.optString("question");if(!question.isEmpty())result.append(question).append("\n");result.append("已回复：").append(reply.getString("answer"));}
            return result.toString();
        }catch(Exception ignored){return value;}
    }
    static String navigationText(JSONObject item){
        String value=stripAmbient(item.optString("text")).trim();
        if(value.startsWith("<send_user_message_question_reply>"))try{
            JSONArray replies=new JSONArray(value.substring(value.indexOf('['),value.lastIndexOf(']')+1));StringBuilder answers=new StringBuilder();
            for(int i=0;i<replies.length();i++){String answer=replies.getJSONObject(i).optString("answer");if(!answer.isEmpty()){if(answers.length()>0)answers.append("；");answers.append(answer);}}
            if(answers.length()>0)value=answers.toString();
        }catch(Exception ignored){}
        if (value.startsWith("<in-app-browser-context")) {
            String close = "</in-app-browser-context>";
            int end = value.indexOf(close);
            if (end >= 0) value = value.substring(end + close.length()).trim();
        }
        value = stripVisualDirectives(value);
        if (value.startsWith("#")) value = NAV_MY_REQUEST.matcher(value).replaceFirst("");
        return navigationLabel(value.trim());
    }
    private static String navigationLabel(String text) {
        final int limit = 120;
        if (text.length() <= limit && text.indexOf('\n') < 0 && !text.contains("  ")) return text;
        // Fold only LF and ASCII spaces, stopping at the old post-fold substring boundary.
        StringBuilder label = new StringBuilder(Math.min(limit, text.length()));
        boolean space = false;
        for (int i = 0; i < text.length() && label.length() < limit; i++) {
            char c = text.charAt(i);
            if (c == '\n') c = ' ';
            if (c != ' ' || !space) label.append(c);
            space = c == ' ';
        }
        return label.toString();
    }
    static JSONArray linkFiles(JSONObject row) {
        JSONArray links = row.optJSONArray("linkFiles");
        return links != null ? links : row.optJSONArray("files");
    }

    static int visualCount(JSONObject row) {
        JSONArray files = row.optJSONArray("files");
        int count = 0;
        for (int i = 0; files != null && i < files.length(); i++) {
            JSONObject file = files.optJSONObject(i);
            if (file != null && file.optJSONObject("visual") != null) count++;
        }
        return count;
    }

    static JSONObject linkedFile(JSONArray files, String path) {
        if (files == null || path == null || path.isEmpty() || path.length() > 4096) return null;
        String target = path.replace('\\', '/').replaceFirst("(?i)^file:///", "/")
            .replaceFirst("^/(?=[a-zA-Z]:/)", "").replaceFirst(":\\d+(?::\\d+)?$", "");
        if (target.startsWith("//") || target.indexOf('\0') >= 0) return null;
        boolean windows = target.matches("^[a-zA-Z]:/.*");
        if (target.indexOf(':', windows ? 2 : 0) >= 0) return null;
        try {
            target = java.nio.file.Paths.get(target).normalize().toString().replace('\\', '/');
        } catch (java.nio.file.InvalidPathException invalid) {
            return null;
        }
        for (int i = 0; i < files.length(); i++) {
            JSONObject ref = files.optJSONObject(i);
            if (ref == null || ref.optString("id").isEmpty() || ref.optString("path").isEmpty()) continue;
            String allowed = ref.optString("path").replace('\\', '/');
            if (windows ? target.equalsIgnoreCase(allowed) : target.equals(allowed)) return ref;
        }
        return null;
    }

    static String toolLabel(JSONObject tool) {
        String status = tool.optString("status");
        boolean running = "inProgress".equals(status);
        boolean failed = "failed".equals(status);
        String title = tool.optString("title", "工具调用");
        if ("declined".equals(status)) return "已拒绝 · " + title;
        if ("interrupted".equals(status) || "cancelled".equals(status)) return "已停止 · " + title;
        switch (tool.optString("toolType")) {
            case "fileChange":
                if (running) return "正在编辑文件";
                JSONArray files = tool.optJSONArray("files");
                int count = tool.optInt("changeCount", files == null ? 0 : files.length());
                String name = tool.optString("fileName");
                if (name.isEmpty() && count == 1 && files != null && files.optJSONObject(0) != null) {
                    name = files.optJSONObject(0).optString("name");
                }
                String target = count > 1 ? count + " 个文件" : name.isEmpty() ? "文件" : name;
                return (failed ? "编辑失败 " : "已编辑 ") + target;
            case "commandExecution":
                String command = tool.optString("command", tool.optString("input")).replace('\n', ' ').trim();
                if (command.isEmpty()) command = "命令";
                if (running) return "正在运行 " + command;
                if (failed || tool.optInt("exitCode") != 0) return "命令失败 " + command;
                long seconds = tool.optLong("durationMs") / 1000;
                return (seconds > 0 ? "已在 " + seconds + "s 内运行 " : "已运行 ") + command;
            case "webSearch": return running ? "正在搜索网页" : failed ? "网页搜索失败" : "已搜索网页";
            case "imageView": return running ? "正在查看图片" : failed ? "查看图片失败" : "已查看图片";
            case "imageGeneration": return running ? "正在生成图片" : failed ? "生成图片失败" : "已生成图片";
            default: return (running ? "正在调用 " : failed ? "调用失败 " : "已调用 ") + title;
        }
    }

    record Signature(String type, String fields, String body) {}

    static class Row {
        final String key, type;
        final Signature signature;
        final JSONObject data;
        // Render-worker memo only. Neither derived row references adjacent turns.
        ProcessRows.Header processHeader;
        ProcessRows.Summary preparedSummary;
        Row(String key, String type, JSONObject data) {
            this(key, type, data, data.toString());
        }
        private Row(String key, String type, JSONObject data, String fields) {
            this.key = key;
            this.type = type;
            this.data = data;
            signature = new Signature(type, fields, null);
        }
        Row processEnd() {
            // The footer shares the header's snapshot; don't serialize it again on the UI thread.
            return new Row(key + ":end", "processEnd", data, signature.fields());
        }
        // Keep the original immutable body, not another escaped copy of a long reply.
        private Row(String key, JSONObject display, String body) throws Exception {
            this.key=key;
            type="message";
            display.remove("text");
            signature=new Signature(type,display.toString(),body);
            data=display.put("text",body);
        }
    }
    static Row awaitingThread(JSONObject state, String selectedId) throws Exception {
        String selected = selectedId == null ? "" : selectedId;
        JSONObject catalogEntry = null;
        JSONArray catalog = state == null ? null : state.optJSONArray("catalog");
        for (int i = 0; catalog != null && i < catalog.length(); i++) {
            JSONObject entry = catalog.optJSONObject(i);
            if (entry != null && selected.equals(entry.optString("id"))) {
                catalogEntry = entry;
                break;
            }
        }
        boolean unavailable = !selected.isEmpty() && catalogEntry == null && state != null
            && state.optBoolean("catalogAuthoritative");
        boolean online = state != null && state.optBoolean("online");
        String title = selected.isEmpty() ? "暂无已选会话"
            : unavailable ? "会话暂不可用"
            : !online ? "等待连接电脑"
            : catalogEntry == null ? "正在确认会话状态" : "正在同步聊天历史";
        String detail = selected.isEmpty() ? ""
            : unavailable ? "电脑返回的会话列表中已没有此会话。"
            : !online ? "连接恢复后将继续同步此会话。"
            : "正在等待电脑返回所选会话的聊天记录。";
        return new Row(selected + ":transcript-state", "transcriptState", new JSONObject()
            .put("name", catalogEntry == null ? "Codex" : catalogEntry.optString("name", "Codex"))
            .put("title", title).put("detail", detail)
            .put("loading", !selected.isEmpty() && !unavailable && online));
    }
    static String latestTurnId(JSONObject thread) {
        JSONArray turns = thread == null ? null : thread.optJSONArray("turns");
        JSONObject last = turns == null ? null : turns.optJSONObject(turns.length() - 1);
        return last == null ? "" : last.optString("id");
    }

    static boolean canEditHistory(JSONObject thread, JSONObject message) {
        if (thread == null || message == null || !message.optBoolean("editable") || !thread.optBoolean("historyEditSupported")) return false;
        if (!thread.optBoolean("ready") || !thread.optBoolean("writable") || thread.optBoolean("metadataOnly")) return false;
        if (!thread.optString("id").equals(message.optString("threadId")) || message.optString("turnId").isEmpty() || message.optString("id").isEmpty()) return false;
        if (!MobileState.activeTurnId(thread).isEmpty() || "active".equals(thread.optString("runtimeStatus")) || thread.optJSONObject("activity") != null) return false;
        JSONArray queue = thread.optJSONArray("queuedMessages");
        if (queue != null && queue.length() > 0) return false;
        JSONArray turns = thread.optJSONArray("turns");
        if (turns == null || latestTurnId(thread).isEmpty() || "inProgress".equals(turns.optJSONObject(turns.length() - 1).optString("status"))) return false;
        for (int i = 0; i < turns.length(); i++) {
            JSONObject turn = turns.optJSONObject(i);
            if (turn == null || !message.optString("turnId").equals(turn.optString("id"))) continue;
            JSONArray items = turn.optJSONArray("timeline");
            if (items == null) return false;
            for (int j = 0; j < items.length(); j++) {
                JSONObject item = items.optJSONObject(j);
                if (item != null && "user".equals(item.optString("type")) && item.optString("id").equals(message.optString("id"))) {
                    return item.optBoolean("editable") && item.optString("text").equals(message.optString("text"));
                }
            }
        }
        return false;
    }
    // Render-worker only. MobileState replaces each updated turn, including
    // same-ID edits and file updates. Never reuse rows by ID or position alone.
    static final class History {
        private String chat = "";
        private int capacityHint;
        private IdentityHashMap<JSONObject, List<Row>> turns = new IdentityHashMap<>();
        private IdentityHashMap<JSONObject, List<Row>> spare;

        private IdentityHashMap<JSONObject, List<Row>> begin() {
            // Detach before filling: an exception in the turn loop must discard partial entries.
            IdentityHashMap<JSONObject, List<Row>> next = spare;
            spare = null;
            return next == null ? new IdentityHashMap<>() : next;
        }

        private void publish(String chat, IdentityHashMap<JSONObject, List<Row>> next, int rowCount) {
            turns.clear();
            spare = turns;
            turns = next;
            this.chat = chat;
            // Limit speculative reservation if a long timeline shrinks on the next frame.
            capacityHint = Math.min(rowCount, 8192);
        }
    }

    static List<Row> build(JSONObject thread) throws Exception {
        return build(thread, null);
    }

    static List<Row> build(JSONObject thread, History history) throws Exception {
        String chat=thread.optString("id");
        boolean terminalStatusReady=MobileState.terminalStatusReady(thread);
        boolean working=ConversationStatus.working(thread);
        boolean lastHasNotice=false;
        boolean terminalStatusPending=false;
        String activeId = MobileState.activeTurnId(thread);
        JSONObject activity = thread.optJSONObject("activity");
        String label = activity == null ? "正在思考…" : activity.optString("label", "正在思考…");
        boolean thinking = "正在思考…".equals(label);
        boolean showActivity = !activeId.isEmpty();
        boolean hasTimelineSummary = false;
        JSONArray turns=thread.optJSONArray("turns");
        boolean empty = turns == null || turns.length() == 0;
        // Most turns produce four rows; bound the hint so unusually long histories do not over-reserve.
        int initialRows = turns == null ? 0 : Math.min(turns.length(), 8192 / 4) * 4;
        ArrayList<Row> rows=new ArrayList<>(initialRows);
        if (history != null && (empty || turns.length() == 1)) {
            history.turns.clear();
            history = null;
        }
        IdentityHashMap<JSONObject, List<Row>> next = history == null ? null : history.begin();
        for(int i=0;!empty && i<turns.length();i++) {
            JSONObject turn=turns.getJSONObject(i);
            String status=turn.optString("status"), failure=turn.optString("failureReason");
            boolean active = !activeId.isEmpty() && activeId.equals(turn.optString("id"));
            int distance = turns.length() - 1 - i;
            boolean stable = history != null && distance > 0 && distance <= 50 && !active
                && "completed".equals(status) && failure.isEmpty() && !turn.optString("id").isEmpty();
            if (stable && chat.equals(history.chat)) {
                List<Row> cached = history.turns.get(turn);
                if (cached != null) {
                    if (i == 0) rows.ensureCapacity(history.capacityHint);
                    // ArrayList.addAll copies each short history hit into a temporary array.
                    int count = cached.size();
                    if (count <= 4) {
                        for (int j = 0; j < count; j++) rows.add(cached.get(j));
                    } else {
                        rows.addAll(cached);
                    }
                    next.put(turn, cached);
                    continue;
                }
            }
            int start = rows.size();
            String prefix=chat+":"+turn.optString("id","turn-"+i)+":";
            boolean firstSummary = true;
            JSONArray timeline=MobileState.timeline(turn);
            int lastMessage=-1;
            int lastVisible = -1;
            boolean streaming = (active || !thread.has("ready") && !thread.has("activeTurnId"))
                && "inProgress".equals(status);
            // Attachments follow the last textual answer, even with trailing tools.
            for(int j=timeline.length()-1;j>=0;j--){
                JSONObject item=timeline.getJSONObject(j);
                String type = item.optString("type");
                if ("message".equals(type)) {
                    String text = item.optString("text");
                    if (firstContent(text) < text.length()) lastMessage = j;
                    else if (item.optJSONArray("files") == null || item.optJSONArray("files").length() == 0) continue;
                }
                if ("reasoningSummary".equals(type) && item.optString("text").trim().isEmpty()) continue;
                if (lastVisible < 0) lastVisible = j;
                if (lastMessage >= 0) break;
            }
            for(int j=0;j<timeline.length();j++) {
                JSONObject item=timeline.getJSONObject(j);String type=item.optString("type");
                if ("reasoningSummary".equals(type)) {
                    if (item.optString("text").trim().isEmpty()) continue;
                    String key = prefix + (firstSummary ? "summary-initial" : "summaries:" + item.optString("id", "item-" + j));
                    firstSummary = false;
                    JSONArray parts = new JSONArray().put(item.getString("text"));
                    while (j + 1 < timeline.length() && "reasoningSummary".equals(timeline.getJSONObject(j + 1).optString("type"))) {
                        String text = timeline.getJSONObject(++j).optString("text");
                        if (!text.trim().isEmpty()) parts.put(text);
                    }
                    boolean live = active && thinking && j >= lastVisible;
                    if (active) hasTimelineSummary = true;
                    if (live) showActivity = false;
                    JSONObject summaryData = new JSONObject().put("parts", parts).put("live", live);
                    if (live && activity != null) {
                        if (!activity.optString("label").isEmpty()) summaryData.put("label", activity.optString("label"));
                        if (!activity.optString("model").isEmpty()) summaryData.put("model", activity.optString("model"));
                        if (activity.optLong("startedAtMs") > 0) summaryData.put("startedAtMs", activity.optLong("startedAtMs"));
                    }
                    rows.add(new Row(key, "summaries", summaryData));
                } else if ("contextCompaction".equals(type)) {
                    rows.add(new Row(prefix + item.optString("id", "compaction-" + j), type, item));
                } else if("tool".equals(type)) {
                    JSONObject tool = MobileState.copyFields(item).put("turnId", turn.optString("id"));
                    if ("inProgress".equals(tool.optString("status"))) {
                        if (!"inProgress".equals(turn.optString("status", "inProgress"))) tool.put("status", "interrupted");
                        else if (active && (thinking || "正在执行工具…".equals(label))) showActivity = false;
                        tool.put("live", active && "inProgress".equals(tool.optString("status")));
                    }
                    rows.add(new Row(prefix+"tool:"+item.optString("id", String.valueOf(j)), "tool", tool));
                } else if("plan".equals(type)&&!item.optString("text").trim().isEmpty()){
                    rows.add(new Row(prefix+"plan:"+item.optString("id",String.valueOf(j)),"plan",
                        MobileState.copyFields(item).put("streaming","inProgress".equals(status))));
                } else if(("user".equals(type)||"message".equals(type))&&(!item.optString("text").isEmpty()||item.optJSONArray("files")!=null&&item.optJSONArray("files").length()>0)) {
                    JSONObject display=MobileState.copyFields(item);
                    boolean finalFiles="completed".equals(status)&&("final_answer".equals(item.optString("phase"))||j==lastMessage&&!"commentary".equals(item.optString("phase")));
                    if("message".equals(type)&&!finalFiles){
                        display.remove("files");
                        JSONArray allFiles=item.optJSONArray("files");
                        if(allFiles!=null&&allFiles.length()>0){
                            display.put("linkFiles",allFiles);
                            JSONArray visuals=new JSONArray();
                            for(int f=0;f<allFiles.length();f++){
                                JSONObject file=allFiles.optJSONObject(f);
                                if(file!=null&&file.optJSONObject("visual")!=null)visuals.put(file);
                            }
                            if(visuals.length()>0)display.put("files",visuals);
                        }
                    }
                    String key = prefix + item.optString("id","item-"+j);
                    if ("user".equals(type)) {
                        display.put("threadId", chat).put("turnId", turn.optString("id"));
                        long timestamp = item.optLong("startedAtMs");
                        display.put("startedAtMs", timestamp > 0 ? timestamp : turn.optLong("startedAtMs"));
                        rows.add(new Row(key,type,display));
                    } else {
                        String visibleText=displayText(display.optString("text"));
                        boolean liveReply = streaming && j == lastVisible && j == lastMessage;
                        display.put("streaming",liveReply);
                        JSONArray visibleFiles=display.optJSONArray("files");
                        if(firstContent(visibleText)==visibleText.length()&&(visibleFiles==null||visibleFiles.length()==0))continue;
                        if (active && j == lastVisible && (thinking || "正在回复…".equals(label))) showActivity = false;
                        rows.add(new Row(key,display,visibleText));
                    }
                }
            }
            if("failed".equals(status)||!failure.isEmpty()||"interrupted".equals(status)||"cancelled".equals(status)){
                if(!terminalStatusReady || active || (working && i==turns.length()-1))terminalStatusPending=true;
                else{
                    lastHasNotice=i==turns.length()-1;
                    boolean isError="failed".equals(status)||!failure.isEmpty();
                    String reason=failure.isEmpty()?"failed":failure;
                    String title=isError?MobileState.failureTitle(reason):"任务已停止";
                    String detail=isError?turn.optString("failureDetail"):"";
                    rows.add(new Row(prefix+"notice","notice",new JSONObject().put("error",isError)
                        .put("title",title).put("detail",isError&&detail.isEmpty()?title:detail)));
                }
            }
            JSONObject metrics=turn.optJSONObject("usage");
            if(distance==0&&!"inProgress".equals(status)){
                String summary=UsagePresentation.turnSummaryText(metrics);
                if(!summary.isEmpty()){
                    rows.add(new Row(prefix+"turn_usage","turn_usage",new JSONObject().put("summary",summary).put("usage",metrics)));
                }
            }
            JSONArray changes=metrics==null?null:metrics.optJSONArray("modelChanges");
            if(changes!=null)for(int j=0;j<changes.length();j++){
                JSONObject change=changes.optJSONObject(j);
                if(change!=null&&!change.optString("from").equals(change.optString("to")))
                    rows.add(new Row(prefix+"model:"+j,"modelChange",change));
            }
            // A subList alone would retain the whole transcript, including the live reply.
            if (stable) next.put(turn, new ArrayList<>(rows.subList(start, rows.size())));
        }
        if (history != null) history.publish(chat, next, rows.size());
        if(!working&&!lastHasNotice&&"systemError".equals(thread.optString("runtimeStatus"))){
            if(!terminalStatusReady)terminalStatusPending=true;
            else{
                rows.add(new Row(chat+":runtime-error","notice",new JSONObject().put("error",true).put("title","任务已中断")));
            }
        }
        // A usable reply is already visible. History backfill must not cover it
        // with a yellow "status pending" card.
        if(terminalStatusPending && !working && !thread.optBoolean("ownerPending")
            && rows.stream().noneMatch(row -> "message".equals(row.type) || "summaries".equals(row.type))){
            rows.add(new Row(chat+":sync-status","notice",new JSONObject().put("error",false).put("title","任务状态待确认").put("detail","正在同步聊天状态…")));
        }
        JSONArray confirmed=thread.optJSONArray("confirmedMessages");if(confirmed!=null)for(int i=0;i<confirmed.length();i++){JSONObject item=confirmed.getJSONObject(i);rows.add(new Row(chat+":sent:"+item.optString("id"),"user",item));}
        JSONArray queued=thread.optJSONArray("queuedMessages");if(queued!=null)for(int i=0;i<queued.length();i++){JSONObject item=queued.getJSONObject(i);rows.add(new Row(chat+":queued:"+item.optString("id"),"user",new JSONObject().put("queuedId",item.optString("id")).put("text",item.optString("text")).put("files",item.optJSONArray("files")).put("delivery",item.optString("status").equals("outcome-unknown")?"发送状态待确认":"已排队 · 点击立即发送/编辑/撤回")));}
        boolean fallbackSummary = showActivity && thinking && !hasTimelineSummary && activity != null
            && !activity.optString("summary").trim().isEmpty();
        if (empty && rows.isEmpty() && !fallbackSummary) rows.add(new Row(chat+":welcome","welcome",new JSONObject()));
        if (showActivity) {
            JSONObject status = new JSONObject().put("label", label);
            if (activity != null) {
                if (!activity.optString("model").isEmpty()) status.put("model", activity.optString("model"));
                if (activity.optLong("startedAtMs") > 0) status.put("startedAtMs", activity.optLong("startedAtMs"));
            }
            // Older gateways sometimes send a live summary before the timeline arrives.
            if (fallbackSummary) {
                status.put("parts", new JSONArray().put(activity.optString("summary"))).put("live", true);
                rows.add(new Row(chat + ":" + activeId + ":summary-initial", "summaries", status));
            } else {
                rows.add(new Row(chat + ":activity", "activity", status));
            }
        }
        JSONArray approvals=thread.optJSONArray("approvals");
        JSONArray questions=thread.optJSONArray("questions");
        if(!activeId.isEmpty()&&questions!=null)for(int i=0;i<questions.length();i++)rows.add(new Row(chat+":question:"+questions.getJSONObject(i).optString("id"),"question",questions.getJSONObject(i)));
        if(approvals!=null)for(int i=0;i<approvals.length();i++)rows.add(new Row(chat+":approval:"+approvals.getJSONObject(i).optString("id",String.valueOf(i)),"approval",approvals.getJSONObject(i)));
        return rows;
    }
}
