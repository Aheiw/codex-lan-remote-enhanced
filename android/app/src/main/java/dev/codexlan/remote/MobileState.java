package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.LinkedHashMap;
import java.util.Iterator;

/** Merge wire snapshots without erasing locally retained history on a reconnect. */
final class MobileState {
    static final class SnapshotRequired extends Exception {
        SnapshotRequired(String message) { super(message); }
    }
    static boolean selectedSnapshot(JSONObject state, String id) {
        JSONArray rows = state.optJSONArray("threads");
        JSONObject first = rows == null ? null : rows.optJSONObject(0);
        return first != null && id.equals(first.optString("id")) && !first.optBoolean("metadataOnly");
    }

    static boolean catalogContains(JSONArray catalog,String id){
        if(catalog!=null)for(int i=0;i<catalog.length();i++){JSONObject row=catalog.optJSONObject(i);if(row!=null&&id.equals(row.optString("id")))return true;}return false;
    }
    static String replacementSelection(JSONArray catalog,String missing){
        if(catalog!=null)for(int i=0;i<catalog.length();i++){JSONObject row=catalog.optJSONObject(i);if(row!=null&&!row.optString("id").isEmpty()&&!row.optString("id").equals(missing))return row.optString("id");}return "";
    }
    static JSONObject pruneCatalog(JSONObject state,JSONArray catalog) throws Exception {
        if(state==null||catalog==null)return state;
        java.util.HashSet<String> allowed=new java.util.HashSet<>();
        for(int i=0;i<catalog.length();i++){JSONObject row=catalog.optJSONObject(i);if(row!=null&&!row.optString("id").isEmpty())allowed.add(row.optString("id"));}
        JSONObject result=copyFields(state);
        JSONArray before=state.optJSONArray("threads"),kept=new JSONArray();
        if(before!=null)for(int i=0;i<before.length();i++){JSONObject row=before.optJSONObject(i);if(row!=null&&allowed.contains(row.optString("id")))kept.put(row);}
        result.put("threads",kept).put("catalog",catalog).put("catalogAuthoritative",true);
        String selected=result.optString("selectedThreadId");
        if(!selected.isEmpty()&&!allowed.contains(selected)){
            result.put("selectedThreadId",replacementSelection(catalog,selected)).put("recoveredSelectionFrom",selected);
        }
        return result;
    }
    static JSONObject removeThread(JSONObject state,String threadId) throws Exception {
        if(state==null||threadId==null||threadId.isEmpty())return state;
        JSONArray catalog=state.optJSONArray("catalog");
        if(catalog!=null){
            JSONArray nextCatalog=new JSONArray();
            for(int i=0;i<catalog.length();i++){JSONObject row=catalog.optJSONObject(i);if(row!=null&&!threadId.equals(row.optString("id")))nextCatalog.put(row);}
            return pruneCatalog(state,nextCatalog);
        }
        JSONObject result=copyFields(state);
        JSONArray before=state.optJSONArray("threads"),kept=new JSONArray();
        if(before!=null)for(int i=0;i<before.length();i++){JSONObject row=before.optJSONObject(i);if(row!=null&&!threadId.equals(row.optString("id")))kept.put(row);}
        result.put("threads",kept);
        if(threadId.equals(result.optString("selectedThreadId"))){
            result.put("selectedThreadId",replacementSelection(kept,threadId)).put("recoveredSelectionFrom",threadId);
        }
        return result;
    }
    static JSONObject renameThread(JSONObject state,String threadId,String name) throws Exception {
        if(state==null||threadId==null||threadId.isEmpty()||name==null||name.trim().isEmpty())return state;
        String clean=name.trim();
        JSONObject result=copyFields(state);
        for(String key:new String[]{"catalog","threads"}){
            JSONArray source=state.optJSONArray(key);if(source==null)continue;
            JSONArray updated=new JSONArray();
            for(int i=0;i<source.length();i++){
                JSONObject row=source.optJSONObject(i);
                if(row!=null&&threadId.equals(row.optString("id")))row=copyFields(row).put("name",clean);
                if(row!=null)updated.put(row);
            }
            result.put(key,updated);
        }
        return result;
    }
    static JSONObject addCreatedThread(JSONObject state,String threadId,String name,String baseThreadId) throws Exception {
        if(state==null||threadId==null||threadId.isEmpty())return state;
        JSONObject result=copyFields(state);
        JSONArray catalog=state.optJSONArray("catalog"),nextCatalog=new JSONArray();
        JSONObject base=null;
        boolean exists=false;
        if(catalog!=null)for(int i=0;i<catalog.length();i++){
            JSONObject row=catalog.optJSONObject(i);if(row==null)continue;
            if(threadId.equals(row.optString("id")))exists=true;
            if(baseThreadId!=null&&baseThreadId.equals(row.optString("id")))base=row;
            nextCatalog.put(row);
        }
        String cleanName=(name==null||name.trim().isEmpty())?"新聊天":name.trim();
        JSONArray spaces=state.optJSONArray("workspaces");
        if(spaces!=null)for(int i=0;i<spaces.length();i++){
            JSONObject space=spaces.getJSONObject(i);
            if(("project:"+space.optString("id")).equals(baseThreadId))
                base=new JSONObject().put("groupId",baseThreadId).put("groupName",space.optString("name")).put("workspaceId",space.optString("id"));
        }
        String baseGroup=base==null?"chats":base.optString("groupId","chats");
        String groupId="pinned".equals(baseGroup)?"chats":baseGroup;
        String groupName="pinned".equals(baseGroup)?"其他会话":(base==null?"其他会话":base.optString("groupName","其他会话"));
        int groupOrder=base==null?Integer.MAX_VALUE:base.optInt("groupOrder",Integer.MAX_VALUE);
        if(!exists){
            nextCatalog.put(new JSONObject().put("id",threadId).put("name",cleanName).put("groupId",groupId).put("groupName",groupName).put("groupOrder",groupOrder).put("workspaceId",base==null?"":base.optString("workspaceId")).put("updatedAt",System.currentTimeMillis()/1000.0));
        }
        result.put("catalog",nextCatalog);
        JSONArray threads=state.optJSONArray("threads"),nextThreads=new JSONArray();
        boolean hasThread=false;
        if(threads!=null)for(int i=0;i<threads.length();i++){
            JSONObject row=threads.optJSONObject(i);if(row==null)continue;
            if(threadId.equals(row.optString("id")))hasThread=true;
            nextThreads.put(row);
        }
        if(!hasThread){
            nextThreads.put(new JSONObject().put("id",threadId).put("name",cleanName).put("ready",false).put("historyReady",true).put("writable",true).put("turns",new JSONArray()).put("approvals",new JSONArray()).put("questions",new JSONArray()));
        }
        result.put("threads",nextThreads).put("selectedThreadId",threadId).put("recoveredSelectionFrom","");
        return result;
    }
    static JSONObject mergeHistory(JSONObject previous,JSONObject history) throws Exception {
        JSONObject result=copyFields(previous);JSONArray before=previous.optJSONArray("threads"),after=new JSONArray();boolean found=false;
        if(before!=null)for(int i=0;i<before.length();i++){
            JSONObject row=before.getJSONObject(i);
            if(row.optString("id").equals(history.optString("id"))){found=true;
                if(row.optBoolean("ready")&&!row.optBoolean("metadataOnly"))row=prependHistory(row,history);
                else{
                    JSONObject live=row;
                    LinkedHashMap<String,JSONObject> turns=new LinkedHashMap<>();for(JSONObject source:new JSONObject[]{row,history}){JSONArray items=source.optJSONArray("turns");if(items!=null)for(int j=0;j<items.length();j++){JSONObject turn=items.getJSONObject(j);String id=turn.getString("id");turns.remove(id);turns.put(id,turn);}}
                    // Stored content fills the cache; the latest live status always wins.
                    JSONArray liveTurns = live.optJSONArray("turns");
                    if (live.optBoolean("ready") && liveTurns != null) for (int j=0; j<liveTurns.length(); j++) {
                        JSONObject current = liveTurns.getJSONObject(j);
                        String id = current.optString("id");
                        if (!turns.containsKey(id)) continue;
                        JSONObject cached = copyFields(turns.get(id));
                        for (String field : new String[]{"status","failureReason","startedAtMs","usage"}) {
                            if (current.has(field)) cached.put(field, current.get(field));
                        }
                        if (!current.optString("failureDetail").isEmpty()) cached.put("failureDetail", current.getString("failureDetail"));
                        turns.put(id, cached);
                    }
                    while(turns.size()>50)turns.remove(turns.keySet().iterator().next());row=copyFields(history).put("turns",new JSONArray(turns.values()));
                    if(live.optBoolean("ready"))for(String field:new String[]{"ready","writable","accessMode","activeTurnId","approvals","questions","queueSupported","queueResumeSupported","queuedMessages","metadataOnly","model","reasoningEffort","serviceTier","revision","runtimeStatus","activity","requestStatus","tasks","tasksSupported","ownerPending","ownerWorking","continueSupported"})if(live.has(field))row.put(field,live.get(field));
                    for(String field:new String[]{"liveSyncStatus","liveSyncStage","liveSyncAttempts","liveSyncWaitMs"})if(live.has(field))row.put(field,live.get(field));
                }
                row.put("historyUpdatedAt",history.optLong("historyUpdatedAt"));}
            after.put(row);
        }
        if(!found)after.put(history);result.put("threads",after);return result;
    }
    private static String lastId(JSONArray rows) {
        JSONObject last=rows==null?null:rows.optJSONObject(rows.length()-1);
        return last==null?"":last.optString("id");
    }
    private static int indexOfTurn(JSONArray rows,String id){
        if(rows!=null&&!id.isEmpty())for(int i=rows.length()-1;i>=0;i--){
            if(id.equals(rows.optJSONObject(i).optString("id")))return i;
        }
        return -1;
    }
    // Keep the selected chat's paged history connected as the five-turn window advances.
    // Never mutate an array already handed to the render or pagination worker.
    static JSONObject advancePage(JSONObject page,JSONObject live)throws Exception{
        if(live==null||!live.optBoolean("ready")||live.optBoolean("metadataOnly")
            ||live.optBoolean("historyPending")||!live.optBoolean("historyPartial"))return page;
        if(!live.getString("id").equals(page.getString("id")))throw new SnapshotRequired("聊天已变化");
        JSONArray recent=live.optJSONArray("turns"),older=page.optJSONArray("turns");
        String tip=lastId(older);
        if(tip.equals(lastId(recent))||recent==null||recent.length()==0)return page;
        if(indexOfTurn(recent,tip)<0)return null;
        return copyFields(page).put("turns",prependHistory(live,page).getJSONArray("turns"));
    }
    static JSONObject prependHistory(JSONObject live,JSONObject page)throws Exception{
        if(!live.getString("id").equals(page.getString("id")))throw new SnapshotRequired("聊天已变化");
        LinkedHashMap<String,JSONObject> turns=new LinkedHashMap<>();
        JSONArray recent=live.optJSONArray("turns"),older=page.optJSONArray("turns");
        if(page.has("nextCursor")&&!live.has("nextCursor")&&older!=null&&older.length()>0){
            // The page starts at the desktop tip. Old, disconnected cache prefixes
            // must not become a permanent scroll anchor ahead of every new page.
            for(int i=0;i<older.length();i++){
                JSONObject item=older.getJSONObject(i);
                turns.put(item.getString("id"),item);
            }
            int join=indexOfTurn(recent,lastId(older));
            if(recent!=null)for(int i=0;i<recent.length();i++){
                JSONObject item=recent.getJSONObject(i);
                String id=item.getString("id");
                if((join>=0&&i>join)||turns.containsKey(id))turns.put(id,item);
            }
            return copyFields(live).put("turns",new JSONArray(turns.values()));
        }
        // Cached turns can extend further back than a freshly fetched first page.
        java.util.HashSet<String> pageIds=new java.util.HashSet<>();
        if(older!=null)for(int i=0;i<older.length();i++)pageIds.add(older.getJSONObject(i).getString("id"));
        boolean overlap=false;
        if(recent!=null)for(int i=0;i<recent.length();i++){
            JSONObject turn=recent.getJSONObject(i);
            if(pageIds.contains(turn.getString("id"))){overlap=true;break;}
            turns.put(turn.getString("id"),turn);
        }
        if(!overlap)turns.clear();
        if(older!=null)for(int i=0;i<older.length();i++){
            JSONObject turn=older.getJSONObject(i);
            turns.put(turn.getString("id"),turn);
        }
        if(recent!=null)for(int i=0;i<recent.length();i++){
            JSONObject turn=recent.getJSONObject(i);
            turns.put(turn.getString("id"),turn);
        }
        return copyFields(live).put("turns",new JSONArray(turns.values()));
    }
    static boolean viewportAtBottom(int count,int lastVisible,int lastBottom,int height,int paddingBottom,int tolerance){
        return count==0||(lastVisible>=count-1&&lastBottom<=height-paddingBottom+tolerance);
    }
    static boolean pollObsolete(long started,long current,String requested,String selected,boolean sameClient){
        return started!=current || !sameClient || !java.util.Objects.equals(requested,selected);
    }
    static String connectionAddress(String value) throws Exception {
        String input=value.trim();if(!input.contains("://"))input="https://"+input;
        java.net.URI uri=new java.net.URI(input);int port=uri.getPort()==-1?9443:uri.getPort();
        if(!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getRawUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null || (uri.getPath()!=null&&!uri.getPath().isEmpty()&&!"/".equals(uri.getPath())) || port<1 || port>65535)throw new Exception("请输入电脑 IP:端口，仅支持 HTTPS 连接");
        return new java.net.URI("https",null,uri.getHost(),port,null,null,null).toASCIIString();
    }
    static String composerAction(JSONObject state, JSONObject thread, boolean sending, String draft) {
        return composerAction(state,thread,sending,draft,"auto");
    }
    static String composerAction(JSONObject state, JSONObject thread, boolean sending, String draft,String mode) {
        if (!unavailableReason(state,thread,sending).isEmpty()) return "none";
        boolean active=!activeTurnId(thread).isEmpty(), hasText=draft!=null && !draft.trim().isEmpty();
        if (!active && !hasText && terminalStatusReady(thread) && !ConversationStatus.working(thread)) {
            JSONArray queue = thread.optJSONArray("queuedMessages");
            if (queue != null && queue.length() > 0) return thread.optBoolean("queueResumeSupported") ? "queue-resume" : "none";
            JSONObject tasks=thread.optJSONObject("tasks"), goal=tasks==null?null:tasks.optJSONObject("goal");
            if (goal!=null && "paused".equals(goal.optString("status")) && !tasks.optString("goalVersion").isEmpty()) return "goal-resume";
            JSONArray turns=thread.optJSONArray("turns");
            JSONObject last=turns==null?null:turns.optJSONObject(turns.length()-1);
            if (thread.optBoolean("continueSupported") && last!=null && !last.optString("id").isEmpty()
                    && last.optString("status").matches("failed|interrupted|cancelled")) return "continue";
        }
        if(active&&hasText&&"steer".equals(mode))return "steer";
        if(active&&hasText&&"queue".equals(mode)&&!thread.optBoolean("queueSupported"))return "none";
        boolean queued=thread.optBoolean("queueSupported")&&(active||thread.optJSONArray("queuedMessages")!=null&&thread.optJSONArray("queuedMessages").length()>0);
        return hasText ? (queued?"queue":active ? "steer" : "start") : active ? "interrupt" : "none";
    }
    static JSONArray timeline(JSONObject turn) throws Exception {
        JSONArray ordered=turn.optJSONArray("timeline");
        if(ordered!=null && ordered.length()>0){
            boolean hasUser=false;for(int i=0;i<ordered.length();i++)if("user".equals(ordered.getJSONObject(i).optString("type")))hasUser=true;
            if(hasUser || turn.optString("input").isEmpty())return ordered;
            JSONArray result=new JSONArray().put(new JSONObject().put("id","legacy-input").put("type","user").put("text",turn.optString("input")));
            for(int i=0;i<ordered.length();i++)result.put(ordered.get(i));return result;
        }
        JSONArray result=new JSONArray(), replies=turn.optJSONArray("agentMessages"), tools=turn.optJSONArray("toolResults"), types=turn.optJSONArray("itemTypes");
        if(!turn.optString("input").isEmpty())result.put(new JSONObject().put("type","user").put("text",turn.optString("input")));
        int reply=0;java.util.HashSet<Integer> used=new java.util.HashSet<>();
        if(types!=null)for(int i=0;i<types.length();i++){
            String type=types.optString(i);
            if("agentMessage".equals(type) && replies!=null && reply<replies.length())result.put(new JSONObject().put("type","message").put("text",replies.getString(reply++)));
            else if(tools!=null)for(int j=0;j<tools.length();j++)if(!used.contains(j) && type.equals(tools.getJSONObject(j).optString("type"))){JSONObject tool=copyFields(tools.getJSONObject(j));tool.put("toolType",type).put("type","tool");result.put(tool);used.add(j);break;}
        }
        if(replies!=null)while(reply<replies.length())result.put(new JSONObject().put("type","message").put("text",replies.getString(reply++)));
        if(tools!=null)for(int j=0;j<tools.length();j++)if(!used.contains(j)){JSONObject tool=copyFields(tools.getJSONObject(j));tool.put("toolType",tool.optString("type")).put("type","tool");result.put(tool);}
        return result;
    }
    static boolean canQuickApprove(JSONObject request, String details) {
        if (details == null || details.trim().isEmpty() || details.length() > 1200 || request.optBoolean("truncated")) return false;
        if ("command".equals(request.optString("kind"))) {
            Object command = request.opt("command");
            return command instanceof String && !((String) command).trim().isEmpty();
        }
        if (!"file".equals(request.optString("kind"))) return false;
        JSONArray changes = request.optJSONArray("changes");
        if (changes == null || changes.length() == 0) return false;
        for (int i = 0; i < changes.length(); i++) {
            JSONObject change = changes.optJSONObject(i);
            if (change == null || change.optBoolean("truncated")) return false;
            Object diff = change.opt("diff");
            // The desktop's actual file-change schema supplies a complete diff
            // string. Unknown object encodings must be reviewed in the chat.
            if (!(diff instanceof String) || ((String) diff).trim().isEmpty()) return false;
        }
        return true;
    }
    static String activeTurnId(JSONObject thread) {
        if (thread == null || !thread.optBoolean("ready")) return "";
        if (thread.has("activeTurnId")) {
            Object id = thread.opt("activeTurnId");
            return id instanceof String && !"null".equals(id) ? (String) id : "";
        }
        // Compatibility with older gateways: only the latest live turn counts.
        JSONArray turns = thread.optJSONArray("turns");
        JSONObject last = turns == null || turns.length() == 0 ? null : turns.optJSONObject(turns.length() - 1);
        return last != null && "inProgress".equals(last.optString("status")) ? last.optString("id") : "";
    }
    static JSONObject forDisplay(JSONObject thread, String serviceSelection, boolean connecting) throws Exception {
        JSONObject visible = copyFields(thread);
        if (connecting || !thread.optString("id").equals(serviceSelection)) {
            visible.put("historyPending", true);
        }
        return visible;
    }
    static boolean bridgeUnavailable(JSONObject thread) {
        return thread != null && !thread.optBoolean("ready")
            && "bridge".equals(thread.optString("liveSyncStage"))
            && "retrying".equals(thread.optString("liveSyncStatus"));
    }
    static boolean terminalStatusReady(JSONObject thread) {
        if (thread == null || !thread.optBoolean("ready") || thread.optBoolean("historyPending") || thread.optBoolean("ownerPending")) return false;
        return thread.has("historyReady") ? thread.optBoolean("historyReady") : thread.optJSONArray("turns") != null;
    }
    /**
     * The live desktop bridge is usable as soon as the selected thread is ready.
     * History may still be backfilled in the background and must not keep the
     * whole connection in a syncing state.
     */
    static boolean liveStatusReady(JSONObject thread) {
        return thread != null && thread.optBoolean("ready");
    }
    static String unavailableReason(JSONObject state, JSONObject thread, boolean sending) {
        if (sending) return "正在提交，请稍候…";
        if (state == null || !state.optBoolean("online")) return "连接中断，正在等待电脑连接";
        if (thread == null) return "正在加载所选聊天，请稍候";
        if (!thread.optBoolean("ready")) return "聊天历史可读，请先在电脑打开该聊天，或点击重新同步";
        if (!thread.optBoolean("writable", true)) return "此聊天仅允许读取，需要在电脑授权后发送";
        return "";
    }
    static JSONObject copyFields(JSONObject source) throws Exception {
        JSONObject result=new JSONObject();java.util.Iterator<String> keys=source.keys();
        while(keys.hasNext()){String key=keys.next();result.put(key,source.get(key));}return result;
    }
    static JSONObject merge(JSONObject previous, JSONObject incoming) throws Exception {
        if(incoming!=null&&"delta".equals(incoming.optString("sync"))&&(previous==null||incoming.optLong("baseVersion",-1)!=previous.optLong("version",-2)))throw new SnapshotRequired("增量同步基线已变化，需要完整同步");
        LinkedHashMap<String, JSONObject> threads = new LinkedHashMap<>();
        for (JSONObject source : new JSONObject[] { previous, incoming }) {
            JSONArray values = source == null ? null : source.optJSONArray("threads");
            if (values == null) continue;
            for (int i = 0; i < values.length(); i++) {
                JSONObject thread = copyFields(values.getJSONObject(i));
                if (source == previous) thread.put("ready", false).put("approvals", new JSONArray()).put("questions", new JSONArray());
                String id = thread.getString("id"); JSONObject old = threads.get(id);
                if (source == incoming && (thread.optBoolean("tasksUnchanged") || thread.optBoolean("metadataOnly"))) {
                    if (old != null && old.has("tasks")) thread.put("tasks", old.get("tasks"));
                    else if (thread.optBoolean("tasksUnchanged")) throw new SnapshotRequired("任务缓存缺失，需要完整同步");
                    thread.remove("tasksUnchanged");
                }
                LinkedHashMap<String, JSONObject> turns = new LinkedHashMap<>();
                for (JSONObject version : new JSONObject[] { old, thread }) {
                    JSONArray entries = version == null ? null : version.optJSONArray("turns"); if (entries == null) continue;
                    for (int j = 0; j < entries.length(); j++) {
                        JSONObject raw = entries.getJSONObject(j); String key = raw.getString("id");
                        JSONObject prior = turns.get(key);
                        JSONObject next = (version == thread && (source == incoming || prior != null)) ? copyFields(raw) : raw;
                        if (prior != null) {
                            if (next.optString("input").isEmpty()) next.put("input", prior.optString("input"));
                            if (next.optJSONArray("agentMessages") == null || next.getJSONArray("agentMessages").length() == 0) next.put("agentMessages", prior.optJSONArray("agentMessages"));
                            if (next.optJSONArray("timeline") == null || next.getJSONArray("timeline").length() == 0) next.put("timeline", prior.optJSONArray("timeline"));
                        }
                        // Incoming order is authoritative, including when repairing
                        // a cached snapshot whose last entry was actually old.
                        turns.remove(key); turns.put(key, next);
                    }
                }
                JSONArray order=thread.optJSONArray("turnOrder");
                JSONArray incomingTurns=thread.optJSONArray("turns");
                boolean unhydratedPlaceholder=old!=null&&!thread.optBoolean("ready")&&!thread.optBoolean("historyReady")&&(incomingTurns==null||incomingTurns.length()==0);
                boolean partialLiveOverHistory=old!=null&&old.optBoolean("historyReady")&&!thread.optBoolean("historyReady");
                boolean partialHistory=source==incoming&&thread.optBoolean("historyPartial");
                if(partialHistory&&thread.optBoolean("historyReady")&&thread.optBoolean("ready")){
                    // The live window is authoritative. Older pages are fetched independently.
                    thread.remove("historyPending");
                    JSONArray tail=thread.optJSONArray("recentTurnOrder");
                    if(tail!=null){
                        LinkedHashMap<String,JSONObject> sorted=new LinkedHashMap<>();
                        JSONArray cached=old==null?null:old.optJSONArray("turns");
                        int overlap=indexOfTurn(cached,tail.optString(0));
                        for(int j=0;j<overlap;j++){
                            String key=cached.getJSONObject(j).getString("id");
                            sorted.put(key,turns.get(key));
                        }
                        for(int j=0;j<tail.length();j++){
                            String turnId=tail.getString(j);
                            JSONObject turn=turns.get(turnId);
                            if(turn==null)throw new SnapshotRequired("近期消息缺失");
                            sorted.remove(turnId);
                            sorted.put(turnId,turn);
                        }
                        turns=sorted;
                    }
                }
                if(source==incoming&&(unhydratedPlaceholder||partialLiveOverHistory||(partialHistory&&!thread.optBoolean("historyReady")&&(old==null||!old.optBoolean("historyReady"))))){
                    thread.put("historyPending", true);
                    if(old!=null&&old.optBoolean("historyReady")){
                        // Retained turns are readable, but cannot confirm this live snapshot.
                        thread.put("historyReady",true);
                        if(!thread.has("historyUpdatedAt")&&old.has("historyUpdatedAt"))thread.put("historyUpdatedAt",old.get("historyUpdatedAt"));
                    }
                }else if(source==incoming&&order!=null){LinkedHashMap<String,JSONObject> ordered=new LinkedHashMap<>();for(int j=0;j<order.length();j++){String key=order.getString(j);JSONObject value=turns.get(key);if(value==null)throw new SnapshotRequired("聊天缓存缺失，需要完整同步");ordered.put(key,value);}turns=ordered;}
                while (turns.size() > 50) turns.remove(turns.keySet().iterator().next());
                thread.put("turns", new JSONArray(turns.values())); threads.put(id, thread);
            }
        }
        // Keep all catalog chats; each chat retains a bounded recent-turn window.
        JSONObject result = new JSONObject().put("threads", new JSONArray(threads.values()));
        if (previous != null) result.put("selectedThreadId", previous.optString("selectedThreadId"));
        if (previous != null) result.put("workspaces", previous.optJSONArray("workspaces"));
        if (incoming != null) result.put("version", incoming.optLong("version")).put("savedAt", System.currentTimeMillis());
        if(incoming!=null&&incoming.has("desktopVersion"))result.put("desktopVersion",incoming.optString("desktopVersion"));else if(previous!=null)result.put("desktopVersion",previous.optString("desktopVersion"));
        JSONObject connections=incoming==null?null:incoming.optJSONObject("connectionAddresses");if(connections==null&&previous!=null)connections=previous.optJSONObject("connectionAddresses");if(connections!=null)result.put("connectionAddresses",connections);
        JSONObject networkPath=incoming==null?null:incoming.optJSONObject("networkPath");if(networkPath==null&&previous!=null)networkPath=previous.optJSONObject("networkPath");if(networkPath!=null)result.put("networkPath",networkPath);
        return result;
    }
    static JSONObject offline(JSONObject value) throws Exception {
        if (value == null) return new JSONObject().put("online", false);
        JSONObject result = copyFields(value); result.put("online", false);
        JSONArray threads = result.optJSONArray("threads");
        if (threads != null) {
            JSONArray offlineThreads = new JSONArray();
            for (int i = 0; i < threads.length(); i++) {
                JSONObject cached = copyFields(threads.getJSONObject(i));
                cached.remove("requestStatus");
                offlineThreads.put(cached.put("ready", false).put("approvals", new JSONArray()).put("questions", new JSONArray()));
            }
            result.put("threads", offlineThreads);
        }
        return result;
    }
    static String failureTitle(String failureReason) {
        if (failureReason == null || failureReason.isEmpty()) return "";
        return "任务已中断";
    }
    static String failureDetail(String failureReason) {
        return failureTitle(failureReason);
    }
    static String turnStopSummary(JSONObject thread) {
        if (!terminalStatusReady(thread) || ConversationStatus.working(thread)) return "";
        if ("systemError".equals(thread.optString("runtimeStatus"))) return "任务已中断";
        JSONArray turns = thread.optJSONArray("turns");
        JSONObject last = turns == null || turns.length() == 0 ? null : turns.optJSONObject(turns.length() - 1);
        if (last == null) return "";
        String status = last.optString("status");
        String failure = last.optString("failureReason");
        if (!failure.isEmpty()) return failureTitle(failure);
        if ("failed".equals(status)) return failureTitle("failed");
        if ("interrupted".equals(status) || "cancelled".equals(status)) return "任务已停止";
        return "";
    }
    static JSONArray alerts(JSONObject previous, JSONObject current) throws Exception {
        LinkedHashMap<String, String> statuses = new LinkedHashMap<>();
        LinkedHashMap<String, Long> liveBaselines = new LinkedHashMap<>();
        JSONArray before = previous == null ? null : previous.optJSONArray("threads");
        if (before != null) for (int i = 0; i < before.length(); i++) {
            JSONArray turns = before.getJSONObject(i).optJSONArray("turns"); if (turns == null) continue;
            JSONObject thread = before.getJSONObject(i); long latest = 0;
            for (int j = 0; j < turns.length(); j++) { JSONObject turn = turns.getJSONObject(j); statuses.put(thread.getString("id") + ":" + turn.getString("id"), turn.optString("status")); latest = Math.max(latest, turn.optLong("startedAtMs")); }
            if (previous.optBoolean("online") && terminalStatusReady(thread) && thread.optBoolean("historyReady")) liveBaselines.put(thread.getString("id"), latest);
        }
        JSONArray result = new JSONArray(), threads = current.optJSONArray("threads");
        if (threads == null) return result;
        for (int i = 0; i < threads.length(); i++) {
            JSONObject thread = threads.getJSONObject(i); String threadId = thread.getString("id");
            if (!terminalStatusReady(thread)) continue;
            JSONArray turns = thread.optJSONArray("turns");
            if (turns != null) for (int j = 0; j < turns.length(); j++) {
                JSONObject turn = turns.getJSONObject(j); String id = turn.getString("id"), status = turn.optString("status");
                String failure=turn.optString("failureReason");boolean failed=!failure.isEmpty()||status.equals("failed"),stopped=status.equals("interrupted")||status.equals("cancelled");
                boolean finished = status.equals("completed") || status.equals("failed") || (!failure.isEmpty() && (status.equals("interrupted") || status.equals("cancelled")));
                boolean newlyFinished = !statuses.containsKey(threadId + ":" + id) && liveBaselines.containsKey(threadId)
                    && turn.optLong("startedAtMs") > liveBaselines.get(threadId);
                if (finished && ("inProgress".equals(statuses.get(threadId + ":" + id)) || newlyFinished))
                    result.put(new JSONObject().put("kind", "result").put("threadId", threadId).put("turnId", id).put("status", status).put("failureReason",failure).put("failureDetail",turn.optString("failureDetail")));
            }
            JSONArray approvals = thread.optJSONArray("approvals");
            if (approvals != null) for (int j = 0; j < approvals.length(); j++) {
                JSONObject approval = approvals.getJSONObject(j);
                if (!approval.optBoolean("submitting")) result.put(new JSONObject().put("kind", "approval").put("threadId", threadId).put("request", approval));
            }
        }
        return result;
    }
}
