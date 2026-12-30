package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.HashMap;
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

    static JSONObject rowById(JSONArray rows, String id) {
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && id.equals(row.optString("id"))) return row;
        }
        return null;
    }
    static boolean catalogContains(JSONArray catalog,String id){
        return rowById(catalog, id) != null;
    }
    static String replacementSelection(JSONArray catalog,String missing){
        if(catalog!=null)for(int i=0;i<catalog.length();i++){JSONObject row=catalog.optJSONObject(i);if(row!=null&&!row.optString("id").isEmpty()&&!row.optString("id").equals(missing))return row.optString("id");}return "";
    }
    private static HashMap<String, Boolean> catalogMembership(JSONArray catalog, JSONArray threads, String selected) {
        HashMap<String, Boolean> matches = new HashMap<>();
        int count = threads == null ? 0 : threads.length();
        if (catalog.length() <= 2 * (count + 1)) {
            for (int i = 0; i < catalog.length(); i++) {
                JSONObject row = catalog.optJSONObject(i);
                if (row == null) continue;
                String id = row.optString("id");
                if (!id.isEmpty()) matches.put(id, true);
            }
            return matches;
        }
        // For sparse snapshots, index only the IDs this frame needs. A duplicate catalog
        // entry must not count as a second match or end the scan early.
        if (!selected.isEmpty()) matches.put(selected, false);
        for (int i = 0; i < count; i++) {
            JSONObject row = threads.optJSONObject(i);
            if (row == null) continue;
            String id = row.optString("id");
            if (!id.isEmpty()) matches.put(id, false);
        }
        int remaining = matches.size();
        for (int i = 0; i < catalog.length() && remaining > 0; i++) {
            JSONObject row = catalog.optJSONObject(i);
            if (row != null && Boolean.FALSE.equals(matches.replace(row.optString("id"), true))) remaining--;
        }
        return matches;
    }
    static JSONObject pruneCatalog(JSONObject state, JSONArray catalog) throws Exception {
        if (state == null || catalog == null) return state;
        JSONArray before = state.optJSONArray("threads"), kept = new JSONArray();
        String selected = state.optString("selectedThreadId");
        HashMap<String, Boolean> matches = catalogMembership(catalog, before, selected);
        for (int i = 0; before != null && i < before.length(); i++) {
            JSONObject row = before.optJSONObject(i);
            if (row != null && Boolean.TRUE.equals(matches.get(row.optString("id")))) kept.put(row);
        }
        JSONObject result = copyFields(state).put("threads", kept).put("catalog", catalog).put("catalogAuthoritative", true);
        if (!selected.isEmpty() && !Boolean.TRUE.equals(matches.get(selected))) {
            result.put("selectedThreadId", replacementSelection(catalog, selected)).put("recoveredSelectionFrom", selected);
        }
        return result;
    }
    static JSONObject applyCatalog(JSONObject state, JSONObject response) throws Exception {
        JSONObject result = pruneCatalog(state, response.getJSONArray("threads"));
        result.put("workspaces", response.optJSONArray("workspaces"));
        result.put("workspaceGrant", WorkspaceCatalog.readGrant(response, state.optString("computer")));
        if (response.has("canCreateThreads")) result.put("canCreateThreads", response.optBoolean("canCreateThreads"));
        else result.remove("canCreateThreads");
        result.put("canManageThreads", response.optBoolean("canManageThreads", result.optBoolean("canManageThreads")));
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
        int projectOrder = Integer.MAX_VALUE;
        boolean exists=false;
        if(catalog!=null)for(int i=0;i<catalog.length();i++){
            JSONObject row=catalog.optJSONObject(i);if(row==null)continue;
            if(threadId.equals(row.optString("id")))exists=true;
            if(baseThreadId!=null&&baseThreadId.equals(row.optString("id")))base=row;
            if (baseThreadId != null && baseThreadId.equals(row.optString("groupId")))
                projectOrder = row.optInt("groupOrder", Integer.MAX_VALUE);
            nextCatalog.put(row);
        }
        String cleanName=(name==null||name.trim().isEmpty())?"新聊天":name.trim();
        JSONArray spaces=state.optJSONArray("workspaces");
        if(spaces!=null)for(int i=0;i<spaces.length();i++){
            JSONObject space=spaces.optJSONObject(i);
            if(space != null && ("project:"+space.optString("id")).equals(baseThreadId)) {
                base=new JSONObject().put("groupId",baseThreadId).put("groupName",space.optString("name"))
                    .put("workspaceId",space.optString("id")).put("groupOrder", projectOrder);
                break;
            }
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
    private static boolean sameAttempt(JSONObject current, JSONObject cached) {
        long start = current.optLong("startedAtMs"), previous = cached.optLong("startedAtMs");
        return start <= 0 || previous <= 0 || start == previous
            || current.optBoolean("startEstimated") || cached.optBoolean("startEstimated");
    }
    private static boolean sameFailure(JSONObject current, JSONObject cached) {
        return "failed".equals(current.optString("status")) && "failed".equals(cached.optString("status"))
            && current.optString("failureReason").equals(cached.optString("failureReason")) && sameAttempt(current, cached);
    }
    static JSONObject mergeHistory(JSONObject previous,JSONObject history) throws Exception {
        return mergeHistory(previous, history, false);
    }
    static JSONObject mergeHistory(JSONObject previous,JSONObject history,boolean reload) throws Exception {
        JSONObject result=copyFields(previous);JSONArray before=previous.optJSONArray("threads"),after=new JSONArray();boolean found=false;
        if(before!=null)for(int i=0;i<before.length();i++){
            JSONObject row=before.getJSONObject(i);
            if(row.optString("id").equals(history.optString("id"))){found=true;
                if(row.optBoolean("ready")&&!row.optBoolean("metadataOnly")){
                    // A catalog read begun before an edit must not restore removed turns.
                    row=row.has("turnOrder") ? copyFields(row) : prependHistory(row,history);
                }
                else{
                    JSONObject live=row;
                    JSONArray liveTurns = live.optJSONArray("turns");
                    JSONArray stored = history.optJSONArray("turns");
                    boolean liveTipMissing = false;
                    if (reload && stored != null) {
                        // A full preview replaces the cached window. Retain the live tip
                        // when it is newer than disk or still receiving output.
                        JSONObject tip = liveTurns == null ? null : liveTurns.optJSONObject(liveTurns.length()-1);
                        liveTurns = new JSONArray();
                        if (tip != null && live.optBoolean("ready")) {
                            liveTipMissing = indexOfTurn(stored, tip.optString("id")) < 0;
                            if (!liveTipMissing && !"inProgress".equals(tip.optString("status"))) {
                                tip = copyFields(tip);
                                tip.remove("timeline");
                                tip.remove("agentMessages");
                            }
                            liveTurns.put(tip);
                        }
                    }
                    boolean behind = liveTipMissing || indexOfTurn(liveTurns,lastId(stored)) >= 0;
                    LinkedHashMap<String,JSONObject> turns=new LinkedHashMap<>();
                    if(liveTurns!=null)for(int j=0;j<liveTurns.length();j++){
                        JSONObject turn=liveTurns.getJSONObject(j);
                        turns.put(turn.getString("id"),turn);
                    }
                    if(stored!=null)for(int j=0;j<stored.length();j++){
                        JSONObject turn=stored.getJSONObject(j);
                        String id=turn.getString("id");
                        JSONObject prior=turns.get(id);
                        if(prior!=null && !sameAttempt(prior,turn))continue;
                        if(!behind)turns.remove(id);
                        turns.put(id,previewTurn(prior,turn));
                    }
                    if(behind){
                        // A late page may add a prefix, but never move its tip past newer rows.
                        for(int j=0;j<liveTurns.length();j++){
                            String id=liveTurns.getJSONObject(j).getString("id");
                            turns.put(id,turns.remove(id));
                        }
                    }
                    // Stored content fills the cache; the latest live status always wins.
                    if (live.optBoolean("ready") && liveTurns != null) for (int j=0; j<liveTurns.length(); j++) {
                        JSONObject current = liveTurns.getJSONObject(j);
                        String id = current.optString("id");
                        if (!turns.containsKey(id)) continue;
                        JSONObject cached = copyFields(turns.get(id));
                        if (current.has("status") && !sameFailure(current, cached)) {
                            cached.remove("failureReason");
                            cached.remove("failureDetail");
                        }
                        for (String field : new String[]{"status","failureReason","startedAtMs","usage"}) {
                            if (current.has(field)) cached.put(field, current.get(field));
                        }
                        if (current.has("startedAtMs")) cached.put("startEstimated", current.opt("startEstimated"));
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
    // A matching tip alone does not prove that the page still has the right middle.
    // Only search the full page when the confirmed suffix differs.
    private static int historyPrefixLength(JSONObject live, JSONArray older) throws Exception {
        int count = older == null ? 0 : older.length();
        JSONArray order = live.optJSONArray("recentTurnOrder");
        if (count == 0 || order == null || order.length() == 0 || !live.optBoolean("historyPartial")
                || !terminalStatusReady(live) || live.optBoolean("metadataOnly")) return count;
        int start = count - order.length();
        if (start >= 0) {
            int i = 0;
            while (i < order.length() && order.getString(i).equals(older.getJSONObject(start + i).getString("id"))) i++;
            if (i == order.length()) return count;
        }
        java.util.HashSet<String> window = new java.util.HashSet<>();
        for (int i = 0; i < order.length(); i++) window.add(order.getString(i));
        for (int i = 0; i < count; i++) if (window.contains(older.getJSONObject(i).getString("id"))) return i;
        return count;
    }
    // Keep the selected chat's paged history connected as the five-turn window advances.
    // Never mutate an array already handed to the render or pagination worker.
    static JSONObject advancePage(JSONObject page,JSONObject live)throws Exception{
        if(live==null||!live.optBoolean("ready")||live.optBoolean("metadataOnly")
            ||live.optBoolean("historyPending")||!live.optBoolean("historyPartial"))return page;
        if(!live.getString("id").equals(page.getString("id")))throw new SnapshotRequired("聊天已变化");
        JSONArray recent=live.optJSONArray("turns"),older=page.optJSONArray("turns");
        String tip=lastId(older);
        if(recent==null||recent.length()==0)return page;
        if(!tip.isEmpty() && tip.equals(lastId(recent)) && historyPrefixLength(live,older)==older.length())return page;
        if(indexOfTurn(recent,tip)<0)return null;
        return copyFields(page).put("turns",prependHistory(live,page).getJSONArray("turns"));
    }
    // Published pages are immutable. Remember only that the last page had unique
    // IDs, not its content or the live rows that happened to overlap it.
    static final class PageProjection {
        private WeakReference<JSONArray> distinct;

        private void remember(JSONArray page) {
            if (distinct == null || distinct.get() != page) distinct = new WeakReference<>(page);
        }

        private JSONArray aligned(JSONArray older, JSONArray recent) throws Exception {
            if (distinct == null || distinct.get() != older || recent == null || recent.length() == 0) return null;
            // A short first page may start inside the live cache. In that case
            // the extra cached prefix must not become a new scroll anchor.
            int offset = older.length() - recent.length();
            for (int i = 0; i < recent.length(); i++) {
                String id = recent.getJSONObject(i).getString("id");
                if (offset + i >= 0 && !id.equals(older.getJSONObject(offset + i).getString("id"))) return null;
            }
            JSONArray merged = new JSONArray();
            for (int i = 0; i < offset; i++) merged.put(older.get(i));
            for (int i = Math.max(0, -offset); i < recent.length(); i++) merged.put(recent.get(i));
            return merged;
        }
    }

    static JSONObject prependHistory(JSONObject live,JSONObject page)throws Exception{
        return prependHistory(live, page, null);
    }
    static JSONObject prependHistory(JSONObject live,JSONObject page,PageProjection projection)throws Exception{
        if(!live.getString("id").equals(page.getString("id")))throw new SnapshotRequired("聊天已变化");
        JSONArray recent=live.optJSONArray("turns"),older=page.optJSONArray("turns");
        int count=historyPrefixLength(live,older);
        String replaceFrom=older!=null && count<older.length() ? live.getJSONArray("recentTurnOrder").getString(0) : null;
        if(page.has("nextCursor")&&!live.has("nextCursor")&&older!=null&&older.length()>0){
            if (projection != null && replaceFrom == null) {
                JSONArray merged = projection.aligned(older, recent);
                if (merged != null) return copyFields(live).put("turns", merged);
            }
            // The page starts at the desktop tip. Old, disconnected cache prefixes
            // must not become a permanent scroll anchor ahead of every new page.
            int join=indexOfTurn(recent,lastId(older));
            if(join<0 && recent!=null && recent.length()>0)return live;
            int appendFrom=replaceFrom==null ? join+1 : indexOfTurn(recent,replaceFrom);
            int hint = Math.min(count, 2048);
            LinkedHashMap<String,JSONObject> turns=new LinkedHashMap<>(hint + hint / 3 + 1);
            for(int i=0;i<count;i++){
                JSONObject item=older.getJSONObject(i);
                turns.put(item.getString("id"),item);
            }
            if (projection != null && replaceFrom == null && turns.size() == count) projection.remember(older);
            if(recent!=null)for(int i=0;i<recent.length();i++){
                JSONObject item=recent.getJSONObject(i);
                String id=item.getString("id");
                if(i>=appendFrom||turns.containsKey(id))turns.put(id,item);
            }
            return copyFields(live).put("turns",new JSONArray(turns.values()));
        }
        // Cached turns can extend further back than a freshly fetched first page.
        LinkedHashMap<String,JSONObject> turns=new LinkedHashMap<>();
        java.util.HashSet<String> pageIds=new java.util.HashSet<>();
        if(replaceFrom!=null)pageIds.add(replaceFrom);
        for(int i=0;i<count;i++)pageIds.add(older.getJSONObject(i).getString("id"));
        boolean overlap=false;
        if(recent!=null)for(int i=0;i<recent.length();i++){
            JSONObject turn=recent.getJSONObject(i);
            if(pageIds.contains(turn.getString("id"))){overlap=true;break;}
            turns.put(turn.getString("id"),turn);
        }
        if(!overlap)turns.clear();
        for(int i=0;i<count;i++){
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
        return composerAction(state, thread, sending, hasDraftText(draft), mode);
    }
    static boolean hasDraftText(CharSequence draft) {
        // Same boundary as String.trim(), without copying the editor on each partial IME commit.
        if (draft == null) return false;
        for (int i = 0; i < draft.length(); i++) {
            if (draft.charAt(i) > ' ') return true;
        }
        return false;
    }
    static boolean queueMessageAvailable(JSONObject message) {
        if (message == null || !(message.opt("id") instanceof String id) || id.isEmpty()) return false;
        String status = message.optString("status");
        return !"sending".equals(status) && !"outcome-unknown".equals(status);
    }
    static boolean canResumeQueue(JSONObject thread, JSONObject first) {
        return thread.optBoolean("queueResumeSupported") && queueMessageAvailable(first)
            && thread.optBoolean("ready") && thread.optBoolean("writable", true)
            && !thread.optBoolean("ownerPending") && activeTurnId(thread).isEmpty() && !ConversationStatus.working(thread);
    }
    static String composerAction(JSONObject state, JSONObject thread, boolean sending, boolean hasText, String mode) {
        if (!unavailableReason(state,thread,sending).isEmpty()) return "none";
        boolean active=!activeTurnId(thread).isEmpty();
        if (!active && !hasText && terminalStatusReady(thread) && !ConversationStatus.working(thread)) {
            JSONArray queue = thread.optJSONArray("queuedMessages");
            if (queue != null && queue.length() > 0) return canResumeQueue(thread, queue.optJSONObject(0)) ? "queue-resume" : "none";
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
    private static JSONObject toolRow(JSONObject tool) throws Exception {
        return copyFields(tool).put("toolType", tool.optString("type")).put("type", "tool");
    }
    static JSONArray timeline(JSONObject turn) throws Exception {
        JSONArray ordered=turn.optJSONArray("timeline");
        if(ordered!=null && ordered.length()>0){
            if (turn.optString("input").isEmpty()) return ordered;
            for(int i=0;i<ordered.length();i++)if("user".equals(ordered.getJSONObject(i).optString("type")))return ordered;
            JSONArray result=new JSONArray().put(new JSONObject().put("id","legacy-input").put("type","user").put("text",turn.optString("input")));
            for(int i=0;i<ordered.length();i++)result.put(ordered.get(i));return result;
        }
        JSONArray result=new JSONArray(), replies=turn.optJSONArray("agentMessages"), tools=turn.optJSONArray("toolResults"), types=turn.optJSONArray("itemTypes");
        if(!turn.optString("input").isEmpty())result.put(new JSONObject().put("type","user").put("text",turn.optString("input")));
        // Legacy itemTypes only names the tool type. Consume each type in FIFO
        // order, then append unmatched results in their original global order.
        int reply=0;
        JSONObject[] remaining = new JSONObject[tools == null ? 0 : tools.length()];
        HashMap<String, ArrayDeque<Integer>> byType = new HashMap<>();
        for (int j = 0; j < remaining.length; j++) {
            remaining[j] = tools.getJSONObject(j);
            byType.computeIfAbsent(remaining[j].optString("type"), key -> new ArrayDeque<>()).add(j);
        }
        if(types!=null)for(int i=0;i<types.length();i++){
            String type=types.optString(i);
            if("agentMessage".equals(type) && replies!=null && reply<replies.length())result.put(new JSONObject().put("type","message").put("text",replies.getString(reply++)));
            else {
                ArrayDeque<Integer> indices = byType.get(type);
                if (indices == null || indices.isEmpty()) continue;
                int j = indices.removeFirst();
                result.put(toolRow(remaining[j]));
                remaining[j] = null;
            }
        }
        if(replies!=null)while(reply<replies.length())result.put(new JSONObject().put("type","message").put("text",replies.getString(reply++)));
        for (JSONObject tool : remaining) if (tool != null) result.put(toolRow(tool));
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
        return forDisplay(thread, serviceSelection, connecting, null);
    }
    static JSONObject forDisplay(JSONObject thread, String serviceSelection, boolean connecting, JSONObject previous) throws Exception {
        JSONObject visible = copyFields(thread);
        boolean selected = thread.optString("id").equals(serviceSelection);
        if (connecting || !selected) visible.put("historyPending", true);
        if (!selected || previous == null || !serviceSelection.equals(previous.opt("id"))) return visible;
        boolean pending = !terminalStatusReady(visible);
        if (pending) {
            // A preview may still contain the previous body. Only a confirmed
            // window can advance the revision used for display comparisons.
            visible.put("historyRevision",previous.opt("historyRevision"));
        } else if (previous.optLong("historyRevision") != thread.optLong("historyRevision")) return visible;
        retainReply(visible, previous, pending);
        return visible;
    }
    // Keep the wire snapshot intact: the next append and prefix proof depend
    // on its exact text. A later revision can still carry an older stop.
    private static void retainReply(JSONObject visible, JSONObject previous, boolean pending) throws Exception {
        JSONArray turns = visible.optJSONArray("turns"), prior = previous.optJSONArray("turns");
        if (turns == null || prior == null || turns == prior) return;
        JSONObject next = turns.optJSONObject(turns.length()-1), before = prior.optJSONObject(prior.length()-1);
        if (next == null || before == null || next == before) return;
        String status = next.optString("status");
        boolean completed = "completed".equals(before.optString("status"));
        if (completed) {
            if (!"completed".equals(status) && !"interrupted".equals(status) && !"cancelled".equals(status)) return;
            if (!next.optString("failureReason").isEmpty() || !before.optString("failureReason").isEmpty()) return;
        } else {
            if (!"inProgress".equals(status) || !"inProgress".equals(before.optString("status"))) return;
            if (!pending && terminalStatusReady(previous) && !previous.optBoolean("retainingReply")
                    && visible.optLong("revision") >= previous.optLong("revision")) return;
            String active = activeTurnId(visible);
            if (!(pending && active.isEmpty()) && !active.equals(next.optString("id"))) return;
        }
        if (next.optString("id").isEmpty() || !next.optString("id").equals(before.optString("id"))
                || !sameAttempt(next,before) || !next.optString("input").equals(before.optString("input"))) return;
        JSONArray old = before.optJSONArray("timeline"), timeline = next.optJSONArray("timeline");
        JSONArray replies = next.optJSONArray("agentMessages");
        JSONObject message = old == null ? null : old.optJSONObject(old.length()-1);
        if (message == null || !"message".equals(message.optString("type")) || timeline == null || replies == null
                || !(message.opt("id") instanceof String id) || id.isEmpty()
                || !(message.opt("text") instanceof String text) || text.isEmpty()) return;
        JSONObject last = timeline.optJSONObject(timeline.length()-1);
        JSONObject displayTurn;
        if (last != null && "message".equals(last.optString("type")) && id.equals(last.opt("id"))) {
            String prefix = last.optString("text");
            if (prefix.length() >= text.length() || !text.startsWith(prefix)) return;
            displayTurn = copyFields(next).put("timeline", withLast(timeline, copyFields(last).put("text",text)))
                .put("agentMessages", withLast(replies,text));
        } else {
            // Only an exact truncation of the final message is recoverable.
            if (timeline.length() != old.length()-1) return;
            for (int i = 0; i < timeline.length(); i++) {
                JSONObject item = timeline.getJSONObject(i), saved = old.getJSONObject(i);
                if (!item.optString("type").equals(saved.optString("type")) || !item.optString("id").equals(saved.optString("id"))
                        || !item.optString("text").equals(saved.optString("text"))) return;
            }
            JSONArray rows = new JSONArray(), bodies = new JSONArray();
            for (int i = 0; i < timeline.length(); i++) rows.put(timeline.get(i));
            for (int i = 0; i < replies.length(); i++) bodies.put(replies.get(i));
            displayTurn = copyFields(next).put("timeline",rows.put(new JSONObject().put("type","message").put("id",id).put("text",text)))
                .put("agentMessages",bodies.put(text));
        }
        if (completed) displayTurn.put("status","completed");
        visible.put("turns",withLast(turns,displayTurn)).put("retainingReply",true);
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
        JSONObject result=new JSONObject();Iterator<String> keys=source.keys();
        while(keys.hasNext()){String key=keys.next();result.put(key,source.get(key));}return result;
    }
    // Cache one digest by immutable string identity, never by a mutable JSON row or message ID.
    private static final class VerifiedReply extends java.lang.ref.WeakReference<String> {
        final int length;
        final String digest;
        VerifiedReply(String text, int length, String digest) {
            super(text);
            this.length = length;
            this.digest = digest;
        }
    }
    private static volatile VerifiedReply verifiedReply;
    private static void restorePrefix(JSONObject turn, JSONObject prior) throws Exception {
        JSONObject proof = turn.optJSONObject("replyPrefix");
        int length = proof != null && proof.opt("length") instanceof Integer n ? n : 0;
        JSONArray old = prior == null ? null : prior.optJSONArray("timeline"), timeline = turn.optJSONArray("timeline");
        JSONObject base = old == null ? null : old.optJSONObject(old.length() - 1);
        JSONObject last = timeline == null ? null : timeline.optJSONObject(timeline.length() - 1);
        if (length < 4095 || length > 262144 || base == null || last == null || !turn.has("repliesFromTimeline")
            || !"inProgress".equals(turn.optString("status")) || !"inProgress".equals(prior.optString("status"))
            || !"message".equals(base.optString("type")) || !"message".equals(last.optString("type"))
            || !(base.opt("id") instanceof String id) || id.isEmpty() || !id.equals(last.opt("id"))
            || !(base.opt("text") instanceof String text) || !(last.opt("text") instanceof String suffix)
            || text.length() < length || text.length() > 262144 || suffix.length() > 4096 || length + suffix.length() > 262144
            || Character.isHighSurrogate(text.charAt(length - 1))) throw new SnapshotRequired("回复前缀缺失");
        // A boundary may move left by one UTF-16 unit only to keep a pair together.
        boolean aligned = length % 4096 == 0 && suffix.length() < 4096;
        boolean splitPair = length % 4096 == 4095 && suffix.length() >= 2 && Character.isSurrogatePair(suffix.charAt(0), suffix.charAt(1));
        if (!aligned && !splitPair) throw new SnapshotRequired("回复前缀边界无效");
        VerifiedReply cached = verifiedReply;
        String prefix = text.substring(0, length);
        String digest = cached != null && cached.length == length && cached.get() == text ? cached.digest : Digests.sha256(prefix);
        if (!digest.equals(proof.opt("sha256"))) throw new SnapshotRequired("回复前缀已变化");
        // Avoid growing a temporary StringBuilder around the full reply on every update.
        String body = prefix.concat(suffix);
        verifiedReply = new VerifiedReply(body, length, digest);
        // The incoming frame and the previous snapshot may both still be in use.
        JSONArray restored = new JSONArray();
        for (int i = 0; i < timeline.length() - 1; i++) restored.put(timeline.get(i));
        restored.put(copyFields(last).put("text", body));
        turn.put("timeline", restored).remove("replyPrefix");
    }
    private static void restoreReplies(JSONObject turn) throws Exception {
        JSONArray timeline = turn.optJSONArray("timeline"), replies = new JSONArray();
        for (int i = 0; timeline != null && i < timeline.length(); i++) {
            JSONObject item = timeline.optJSONObject(i);
            if (item != null && "message".equals(item.optString("type")) && item.opt("text") instanceof String text) replies.put(text);
        }
        if (replies.length() == 0 || !Integer.valueOf(replies.length()).equals(turn.opt("repliesFromTimeline"))) throw new SnapshotRequired("回复内容缺失，需要完整同步");
        turn.remove("repliesFromTimeline");
        turn.put("agentMessages", replies);
    }
    private static JSONArray withLast(JSONArray rows, Object last) throws Exception {
        JSONArray copy = new JSONArray();
        for (int i=0; i<rows.length()-1; i++) copy.put(rows.get(i));
        return copy.put(last);
    }
    private static boolean wholeText(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isSurrogate(c)) continue;
            if (++i == text.length() || !Character.isSurrogatePair(c, text.charAt(i))) return false;
        }
        return true;
    }
    private static JSONObject appendReply(JSONObject previous, JSONObject row) throws Exception {
        String chat = row.optString("id");
        JSONArray threads = previous.optJSONArray("threads");
        JSONObject prior = null;
        for (int i=0; threads!=null && i<threads.length(); i++) {
            JSONObject candidate = threads.getJSONObject(i);
            if (chat.equals(candidate.optString("id"))) { prior = candidate; break; }
        }
        JSONObject change = row.optJSONObject("replyAppend");
        String selected = previous.optString("selectedThreadId");
        if (prior == null || change == null || row.length() != 3 || chat.isEmpty() || !chat.equals(selected)
                || !previous.optBoolean("online") || prior.optBoolean("metadataOnly") || !terminalStatusReady(prior)
                || !prior.optBoolean("historyReady") || prior.optJSONArray("approvals") != null && prior.optJSONArray("approvals").length() > 0
                || prior.optJSONArray("questions") != null && prior.optJSONArray("questions").length() > 0
                || !(change.opt("base") instanceof Number base) || !base.equals(prior.opt("revision"))
                || !(row.opt("revision") instanceof Number revision) || revision.longValue() <= base.longValue()
                || !(revision instanceof Integer || revision instanceof Long) || !(base instanceof Integer || base instanceof Long) || base.longValue() < 0)
            throw new SnapshotRequired("回复版本已变化");
        JSONArray turns = prior.optJSONArray("turns");
        JSONObject turn = turns == null ? null : turns.optJSONObject(turns.length()-1);
        JSONArray timeline = turn == null ? null : turn.optJSONArray("timeline");
        JSONArray replies = turn == null ? null : turn.optJSONArray("agentMessages");
        JSONObject item = timeline == null ? null : timeline.optJSONObject(timeline.length()-1);
        if (item == null || !"inProgress".equals(turn.optString("status")) || !"message".equals(item.optString("type"))
                || !(turn.opt("id") instanceof String key) || key.isEmpty() || !key.equals(change.opt("turn")) || !key.equals(activeTurnId(prior))
                || !(item.opt("id") instanceof String id) || id.isEmpty() || !id.equals(change.opt("id"))
                || !(item.opt("text") instanceof String text) || text.isEmpty() || replies == null || !text.equals(replies.opt(replies.length()-1))
                || !Integer.valueOf(text.length()).equals(change.opt("length"))
                || !(change.opt("text") instanceof String suffix) || suffix.isEmpty() || suffix.length() > 4096
                || text.length() + suffix.length() > 262144 || !wholeText(suffix) || !wholeText(text)
                || !Digests.sha256(text).equals(change.opt("sha256"))) throw new SnapshotRequired("回复增量不匹配");
        String body = text.concat(suffix);
        JSONObject next = copyFields(turn).put("timeline", withLast(timeline, copyFields(item).put("text", body)))
            .put("agentMessages", withLast(replies, body));
        return copyFields(prior).put("turns", withLast(turns, next)).put("revision", revision);
    }

    // A recent window retains the cached prefix before its anchor. Check both parts:
    // merging an update to an older turn can move it to the end of the map.
    private static boolean matchesTurnOrder(LinkedHashMap<String, JSONObject> turns, JSONArray cached,
                                            int prefix, JSONArray order) throws Exception {
        if (turns.size() != prefix + order.length()) return false;
        Iterator<String> keys = turns.keySet().iterator();
        for (int i = 0; i < prefix; i++) {
            if (!keys.next().equals(cached.getJSONObject(i).getString("id"))) return false;
        }
        for (int i = 0; i < order.length(); i++) {
            if (!keys.next().equals(order.getString(i))) return false;
        }
        return true;
    }

    private static LinkedHashMap<String, JSONObject> applyTurnOrder(LinkedHashMap<String, JSONObject> turns,
            JSONArray order, JSONObject old, boolean recent) throws Exception {
        JSONArray cached = recent && old != null ? old.optJSONArray("turns") : null;
        int prefix = cached == null ? 0 : Math.max(0, indexOfTurn(cached, order.optString(0)));
        if (matchesTurnOrder(turns, cached, prefix, order)) return turns;

        int count = Math.min(turns.size(), prefix + order.length());
        LinkedHashMap<String, JSONObject> sorted = new LinkedHashMap<>(count + count / 3 + 1);
        for (int i = 0; i < prefix; i++) {
            String key = cached.getJSONObject(i).getString("id");
            sorted.put(key, turns.get(key));
        }
        for (int i = 0; i < order.length(); i++) {
            String key = order.getString(i);
            JSONObject value = turns.get(key);
            if (value == null) throw new SnapshotRequired(recent ? "近期消息缺失" : "聊天缓存缺失，需要完整同步");
            // Only a recent window moves repeated IDs to their last position.
            if (recent) sorted.remove(key);
            sorted.put(key, value);
        }
        return sorted;
    }

    // Before the owner confirms the window, only a matching extension proves
    // that a preview still contains the reply the reader has already seen.
    private static JSONObject previewTurn(JSONObject prior,JSONObject next)throws Exception{
        if(prior==null)return next;
        JSONArray before=timeline(prior);
        JSONArray after=null;
        int cursor=0;
        for(int i=0;i<before.length();i++){
            JSONObject item=before.getJSONObject(i);
            if(!"message".equals(item.optString("type"))||item.optString("text").isEmpty())continue;
            if(after==null)after=timeline(next);
            boolean found=false;
            while(cursor<after.length()){
                JSONObject candidate=after.getJSONObject(cursor++);
                if("message".equals(candidate.optString("type"))&&item.optString("id").equals(candidate.optString("id"))
                        && candidate.optString("text").startsWith(item.optString("text"))){
                    found=true;
                    break;
                }
            }
            if(!found)return prior;
        }
        return next;
    }

    static JSONObject merge(JSONObject previous, JSONObject incoming) throws Exception {
        return merge(previous, incoming, false);
    }
    static JSONObject merge(JSONObject previous, JSONObject incoming, boolean reload) throws Exception {
        boolean delta = incoming != null && "delta".equals(incoming.optString("sync"));
        if(delta&&(previous==null||incoming.optLong("baseVersion",-1)!=previous.optLong("version",-2)))throw new SnapshotRequired("增量同步基线已变化，需要完整同步");
        JSONArray updates = delta && previous != incoming ? incoming.optJSONArray("threads") : null;
        LinkedHashMap<String, JSONObject> threads = new LinkedHashMap<>();
        for (JSONObject source : new JSONObject[] { previous, incoming }) {
            JSONArray values = source == null ? null : source.optJSONArray("threads");
            if (values == null) continue;
            for (int i = 0; i < values.length(); i++) {
                JSONObject thread = values.getJSONObject(i);
                if (source == incoming && thread.has("replyAppend")) {
                    if (!delta || i != 0) throw new SnapshotRequired("回复增量位置无效");
                    JSONObject appended = appendReply(previous, thread);
                    threads.put(appended.getString("id"), appended);
                    continue;
                }
                String id = thread.getString("id"); JSONObject old = threads.get(id);
                JSONArray incomingTurns = thread.optJSONArray("turns");
                boolean boundedCache = delta && source == previous && old == null && incomingTurns != null && incomingTurns.length() <= 50;
                // An aligned update must replace this read-only history source before return.
                // Any cached row that could survive the merge still needs its live state cleared.
                JSONObject replacement = boundedCache && updates != null ? updates.optJSONObject(i) : null;
                if (replacement != null && id.equals(replacement.opt("id"))) {
                    threads.put(id, thread);
                    continue;
                }
                thread = copyFields(thread);
                if (source == previous) thread.put("ready", false).put("approvals", new JSONArray()).put("questions", new JSONArray());
                if (boundedCache) {
                    threads.put(id, thread);
                    continue;
                }
                boolean background = source == incoming && thread.optBoolean("metadataOnly");
                if (source == incoming && (thread.optBoolean("tasksUnchanged") || background)) {
                    if (old != null && old.has("tasks")) thread.put("tasks", old.get("tasks"));
                    else if (thread.optBoolean("tasksUnchanged")) throw new SnapshotRequired("任务缓存缺失，需要完整同步");
                    thread.remove("tasksUnchanged");
                }
                // An empty background delta changes metadata only. Never copy online permissions from the cache.
                if (delta && background && old != null
                    && thread.optBoolean("historyReady") && !thread.optBoolean("historyPartial") && !thread.has("turnOrder")
                    && incomingTurns != null && incomingTurns.length() == 0 && old.optJSONArray("turns") != null) {
                    threads.put(id, thread.put("turns", old.getJSONArray("turns")));
                    continue;
                }
                boolean provisional = source == incoming
                    && (thread.optBoolean("ownerPending") || !thread.optBoolean("ready", true)
                        || !thread.optBoolean("historyReady", true));
                boolean preview = provisional && !background;
                if (preview) {
                    thread.remove("turnOrder");
                    thread.remove("recentTurnOrder");
                    thread.put("historyPending", true);
                }
                JSONArray cachedTurns = old == null ? null : old.optJSONArray("turns");
                boolean previewOverCache = preview && cachedTurns != null && cachedTurns.length() > 0;
                boolean confirmed = source == incoming && !preview && !background
                    && thread.optBoolean("ready") && thread.optBoolean("historyReady")
                    && (thread.has("turnOrder") || thread.has("recentTurnOrder"));
                // Most deltas replace an existing turn. Bound the hint even for a legacy snapshot.
                int count = Math.min(50, Math.max(cachedTurns == null ? 0 : cachedTurns.length(),
                    incomingTurns == null ? 0 : incomingTurns.length()));
                LinkedHashMap<String, JSONObject> turns = new LinkedHashMap<>(count + count / 3 + 1);
                for (JSONObject version : new JSONObject[] { old, thread }) {
                    JSONArray entries = version == thread ? incomingTurns : cachedTurns;
                    if (entries == null) continue;
                    for (int j = 0; j < entries.length(); j++) {
                        JSONObject raw = entries.getJSONObject(j); String key = raw.getString("id");
                        JSONObject prior = turns.get(key);
                        boolean existing = prior != null;
                        JSONObject next = (version == thread && (source == incoming || prior != null)) ? copyFields(raw) : raw;
                        if (version == thread && source == incoming) {
                            if (next.has("replyPrefix")) {
                                JSONArray order = thread.optJSONArray(thread.optBoolean("historyPartial") ? "recentTurnOrder" : "turnOrder");
                                if (!delta || i != 0 || j != entries.length() - 1 || thread.optBoolean("metadataOnly")
                                    || !key.equals(thread.optString("activeTurnId", key))
                                    || (order != null && !key.equals(order.optString(order.length() - 1)))) throw new SnapshotRequired("回复增量位置无效");
                                restorePrefix(next, prior);
                            }
                            if (next.has("repliesFromTimeline")) restoreReplies(next);
                            if (previewOverCache && prior == null && !key.equals(activeTurnId(thread))) continue;
                        }
                        boolean completeBody = confirmed && next.optJSONArray("timeline") != null && next.optJSONArray("agentMessages") != null;
                        if (prior != null && version == thread && source == incoming && (!completeBody || next.optBoolean("replyPending"))) {
                            // A preview cannot supersede a different attempt. An owner
                            // update can, but must not borrow any of its cached fields.
                            if (!sameAttempt(next, prior)) {
                                if (provisional) continue;
                                prior = null;
                            } else if ((next.optLong("startedAtMs") <= 0 || next.optBoolean("startEstimated"))
                                    && prior.optLong("startedAtMs") > 0 && !prior.optBoolean("startEstimated")) {
                                next.put("startedAtMs", prior.getLong("startedAtMs"));
                                next.remove("startEstimated");
                            }
                            if (prior != null && (preview || next.optBoolean("replyPending")) && previewTurn(prior, next) == prior) {
                                if (preview) continue;
                                // Only the large body is provisional. Apply the owner's new status.
                                next.put("timeline",prior.optJSONArray("timeline")).put("agentMessages",prior.optJSONArray("agentMessages"));
                                if (prior.has("input")) next.put("input",prior.get("input"));
                            }
                        }
                        if (prior != null && !completeBody) {
                            if (background && !next.has("failureDetail") && prior.has("failureDetail") && sameFailure(next, prior))
                                next.put("failureDetail", prior.get("failureDetail"));
                            if (next.optString("input").isEmpty()) next.put("input", prior.optString("input"));
                            if (next.optJSONArray("agentMessages") == null || next.getJSONArray("agentMessages").length() == 0) next.put("agentMessages", prior.optJSONArray("agentMessages"));
                            if (next.optJSONArray("timeline") == null || next.getJSONArray("timeline").length() == 0) next.put("timeline", prior.optJSONArray("timeline"));
                        }
                        // A background status is not an ordering signal. Update it in
                        // place unless the gateway supplies an explicit order below.
                        if (existing && !preview && !background) turns.remove(key);
                        turns.put(key, next);
                    }
                }
                JSONArray order=thread.optJSONArray("turnOrder");
                boolean unhydratedPlaceholder=old!=null&&!thread.optBoolean("ready")&&!thread.optBoolean("historyReady")&&(incomingTurns==null||incomingTurns.length()==0);
                boolean partialLiveOverHistory=old!=null&&old.optBoolean("historyReady")&&!thread.optBoolean("historyReady");
                boolean partialHistory=source==incoming&&thread.optBoolean("historyPartial");
                if(!preview&&partialHistory&&thread.optBoolean("historyReady")&&thread.optBoolean("ready")){
                    // The live window is authoritative. Older pages are fetched independently.
                    thread.remove("historyPending");
                    JSONArray tail=thread.optJSONArray("recentTurnOrder");
                    if (tail != null) turns = applyTurnOrder(turns, tail, reload && !delta && !background ? null : old, true);
                }
                if(source==incoming&&(unhydratedPlaceholder||partialLiveOverHistory||(partialHistory&&!thread.optBoolean("historyReady")&&(old==null||!old.optBoolean("historyReady"))))){
                    thread.put("historyPending", true);
                    if(old!=null&&old.optBoolean("historyReady")){
                        // Retained turns are readable, but cannot confirm this live snapshot.
                        thread.put("historyReady",true);
                        if(!thread.has("historyUpdatedAt")&&old.has("historyUpdatedAt"))thread.put("historyUpdatedAt",old.get("historyUpdatedAt"));
                    }
                } else if (source == incoming && order != null) {
                    turns = applyTurnOrder(turns, order, old, false);
                }
                while (turns.size() > 50) turns.remove(turns.keySet().iterator().next());
                thread.put("turns", new JSONArray(turns.values())); threads.put(id, thread);
            }
        }
        // Keep all catalog chats; each chat retains a bounded recent-turn window.
        JSONObject result = new JSONObject().put("threads", new JSONArray(threads.values()));
        if (previous != null) result.put("selectedThreadId", previous.optString("selectedThreadId"));
        if (previous != null) result.put("workspaces", previous.optJSONArray("workspaces"));
        if (previous != null && previous.has("workspaceGrant"))
            result.put("workspaceGrant", previous.optJSONObject("workspaceGrant"));
        if (previous != null && previous.has("canCreateThreads")) result.put("canCreateThreads", previous.optBoolean("canCreateThreads"));
        if (incoming != null) result.put("version", incoming.optLong("version")).put("savedAt", System.currentTimeMillis());
        if(incoming!=null&&incoming.has("desktopVersion"))result.put("desktopVersion",incoming.optString("desktopVersion"));else if(previous!=null)result.put("desktopVersion",previous.optString("desktopVersion"));
        JSONObject connections=incoming==null?null:incoming.optJSONObject("connectionAddresses");if(connections==null&&previous!=null)connections=previous.optJSONObject("connectionAddresses");if(connections!=null)result.put("connectionAddresses",connections);
        JSONObject networkPath=incoming==null?null:incoming.optJSONObject("networkPath");if(networkPath==null&&previous!=null)networkPath=previous.optJSONObject("networkPath");if(networkPath!=null)result.put("networkPath",networkPath);
        return result;
    }
    static JSONObject offline(JSONObject value) throws Exception {
        if (value == null) return new JSONObject().put("online", false);
        JSONObject result = copyFields(value); result.put("online", false);
        result.remove("workspaceGrant");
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
    static final class Changes {
        final JSONArray alerts = new JSONArray();
        boolean turnFinished;
    }

    private static boolean onlyLatestTurnBodyChanged(JSONArray before, JSONArray after) throws Exception {
        if (before == after || before.length() == 0 || before.length() != after.length()) return false;
        int last = before.length() - 1;
        for (int i = 0; i < last; i++) if (before.get(i) != after.get(i)) return false;
        JSONObject oldLast = before.getJSONObject(last), newLast = after.getJSONObject(last);
        return oldLast != newLast
            && oldLast.optString("id").equals(newLast.optString("id"))
            && oldLast.optString("status").equals(newLast.optString("status"));
    }

    static Changes changes(JSONObject previous, JSONObject current) throws Exception {
        Changes result = new Changes();
        JSONArray threads = current.optJSONArray("threads");
        if (threads == null) return result;
        JSONArray before = previous == null ? null : previous.optJSONArray("threads");
        boolean aligned = before != null && before.length() == threads.length();
        if (aligned) for (int i = 0; i < threads.length(); i++) {
            if (!before.getJSONObject(i).getString("id").equals(threads.getJSONObject(i).getString("id"))) {
                aligned = false;
                break;
            }
        }
        HashMap<String, JSONObject> byId = aligned || before == null ? null : new HashMap<>();
        if (byId != null) for (int i = 0; i < before.length(); i++) {
            JSONObject thread = before.getJSONObject(i);
            byId.put(thread.getString("id"), thread);
        }
        for (int i = 0; i < threads.length(); i++) {
            JSONObject thread = threads.getJSONObject(i); String threadId = thread.getString("id");
            JSONObject prior = before == null ? null : aligned ? before.getJSONObject(i) : byId.get(threadId);
            String active = activeTurnId(prior);
            if (!active.isEmpty() && !active.equals(activeTurnId(thread))) result.turnFinished = true;
            if (!terminalStatusReady(thread)) continue;
            JSONArray oldTurns = prior == null ? null : prior.optJSONArray("turns");
            JSONArray turns = thread.optJSONArray("turns");
            // A shared turn array cannot contain a transition, but approvals can still change.
            if (oldTurns != null && turns != null && turns != oldTurns
                    && !onlyLatestTurnBodyChanged(oldTurns, turns)) {
                boolean live = previous.optBoolean("online") && terminalStatusReady(prior) && prior.optBoolean("historyReady");
                HashMap<String, String> statuses = new HashMap<>();
                long latest = 0;
                for (int j = 0; j < oldTurns.length(); j++) {
                    JSONObject turn = oldTurns.getJSONObject(j);
                    statuses.put(turn.getString("id"), turn.optString("status"));
                    if (live) latest = Math.max(latest, turn.optLong("startedAtMs"));
                }
                for (int j = 0; j < turns.length(); j++) {
                    JSONObject turn = turns.getJSONObject(j);
                    String id = turn.getString("id"), priorStatus = statuses.get(id);
                    boolean newlyFinished = priorStatus == null && live && turn.optLong("startedAtMs") > latest;
                    if (!newlyFinished && !"inProgress".equals(priorStatus)) continue;
                    String status = turn.optString("status"), failure = turn.optString("failureReason");
                    if (status.equals("completed") || status.equals("failed")
                            || (!failure.isEmpty() && (status.equals("interrupted") || status.equals("cancelled")))) {
                        result.alerts.put(new JSONObject().put("kind", "result").put("threadId", threadId).put("turnId", id)
                            .put("status", status).put("failureReason", failure).put("failureDetail", turn.optString("failureDetail")));
                    }
                }
            }
            JSONArray approvals = thread.optJSONArray("approvals");
            if (approvals != null) for (int j = 0; j < approvals.length(); j++) {
                JSONObject approval = approvals.getJSONObject(j);
                if (!approval.optBoolean("submitting")) result.alerts.put(new JSONObject().put("kind", "approval").put("threadId", threadId).put("request", approval));
            }
        }
        return result;
    }
}
