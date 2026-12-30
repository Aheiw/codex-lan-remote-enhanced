package dev.codexlan.remote;

import org.json.*;
import java.util.*;

final class ChatCatalog {
    private static boolean authoritative(JSONObject state, JSONArray catalog) {
        return state.optBoolean("catalogAuthoritative") || catalog != null && catalog.length() > 0;
    }

    static boolean contains(JSONObject state, String computer, String id) {
        if (state == null || id.isEmpty() || computer.isEmpty() || !computer.equals(state.optString("computer"))) return false;
        JSONArray catalog = state.optJSONArray("catalog");
        return MobileState.catalogContains(authoritative(state, catalog) ? catalog : state.optJSONArray("threads"), id);
    }

    /**
     * SessionService publishes new source arrays when catalog or thread rows
     * change. Reusing the last projection avoids copying and sorting the same
     * sidebar data for unrelated status broadcasts.
     */
    static final class Cache {
        private JSONArray catalog;
        private JSONArray threads;
        private boolean authoritative;
        private boolean initialized;
        private List<JSONObject> rows;
        private Set<String> dismissed;
        private String computer;

        List<JSONObject> rows(JSONObject state) throws Exception {
            return rows(state, Collections.emptySet());
        }

        List<JSONObject> rows(JSONObject state, Set<String> hidden) throws Exception {
            JSONArray nextCatalog = state.optJSONArray("catalog");
            JSONArray nextThreads = state.optJSONArray("threads");
            boolean nextAuthoritative = authoritative(state, nextCatalog);
            String owner = state.optString("computer");
            if (initialized && catalog == nextCatalog && threads == nextThreads && authoritative == nextAuthoritative
                    && owner.equals(computer) && hidden.equals(dismissed)) {
                return rows;
            }
            rows = buildRows(state, hidden);
            dismissed = hidden;
            computer = owner;
            catalog = nextCatalog;
            threads = nextThreads;
            authoritative = nextAuthoritative;
            initialized = true;
            return rows;
        }
    }

    static List<JSONObject> rows(JSONObject state) throws Exception {
        return buildRows(state, Collections.emptySet());
    }

    static List<JSONObject> rows(JSONObject state, Cache cache) throws Exception {
        return cache == null ? rows(state) : cache.rows(state);
    }

    static List<JSONObject> buildRows(JSONObject state, Set<String> dismissed) throws Exception {
        LinkedHashMap<String,JSONObject> rows=new LinkedHashMap<>();
        JSONArray catalog=state.optJSONArray("catalog");
        boolean authoritative=authoritative(state,catalog);
        String computer = state.optString("computer");
        if(catalog!=null){
            for(int i=0;i<catalog.length();i++){
                JSONObject next=catalog.getJSONObject(i);String id=next.getString("id");
                JSONObject row = MobileState.copyFields(next);
                row.remove("taskSignal");
                rows.put(id,row);
            }
        }
        JSONArray threads=state.optJSONArray("threads");
        if(threads!=null){
            for(int i=0;i<threads.length();i++){
                JSONObject next=threads.getJSONObject(i);String id=next.getString("id");JSONObject row=rows.get(id);
                if(row==null){
                    if (authoritative) continue;
                    row = MobileState.copyFields(next);
                    row.remove("approvals");
                    row.remove("questions");
                    row.remove("turns");
                    rows.put(id, row);
                }else for(String field:new String[]{"name","ready","historyReady","historyPending","metadataOnly","activeTurnId","runtimeStatus","ownerPending","ownerWorking","requestStatus"})if(next.has(field))row.put(field,next.get(field));
                ConversationStatus.Task signal = ConversationStatus.signal(next, computer, dismissed);
                if (signal == ConversationStatus.Task.NONE) row.remove("taskSignal");
                else row.put("taskSignal", signal.name());
            }
        }
        ArrayList<JSONObject> result=new ArrayList<>(rows.values());
        result.sort(Comparator.comparingInt((JSONObject row)->row.optInt("groupOrder",Integer.MAX_VALUE)).thenComparing(row->row.optString("groupId","chats")).thenComparingInt(row->row.optInt("order",Integer.MAX_VALUE)));
        return result;
    }
}
