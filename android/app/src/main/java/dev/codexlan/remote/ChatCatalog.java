package dev.codexlan.remote;

import org.json.*;
import java.util.*;

final class ChatCatalog {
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

        List<JSONObject> rows(JSONObject state) throws Exception {
            JSONArray nextCatalog = state.optJSONArray("catalog");
            JSONArray nextThreads = state.optJSONArray("threads");
            boolean nextAuthoritative = nextCatalog != null
                && (nextCatalog.length() > 0 || state.optBoolean("catalogAuthoritative"));
            if (initialized && catalog == nextCatalog && threads == nextThreads && authoritative == nextAuthoritative) {
                return rows;
            }
            rows = buildRows(state);
            catalog = nextCatalog;
            threads = nextThreads;
            authoritative = nextAuthoritative;
            initialized = true;
            return rows;
        }
    }

    static List<JSONObject> rows(JSONObject state) throws Exception {
        return buildRows(state);
    }

    static List<JSONObject> rows(JSONObject state, Cache cache) throws Exception {
        return cache == null ? buildRows(state) : cache.rows(state);
    }

    private static List<JSONObject> buildRows(JSONObject state) throws Exception {
        LinkedHashMap<String,JSONObject> rows=new LinkedHashMap<>();
        JSONArray catalog=state.optJSONArray("catalog");
        boolean authoritative=catalog!=null&&(catalog.length()>0||state.optBoolean("catalogAuthoritative"));
        if(catalog!=null){
            for(int i=0;i<catalog.length();i++){
                JSONObject next=catalog.getJSONObject(i);String id=next.getString("id");
                rows.put(id,MobileState.copyFields(next));
            }
        }
        JSONArray threads=state.optJSONArray("threads");
        if(threads!=null){
            for(int i=0;i<threads.length();i++){
                JSONObject next=threads.getJSONObject(i);String id=next.getString("id");JSONObject row=rows.get(id);
                if(row==null){
                    if(!authoritative)rows.put(id,MobileState.copyFields(next));
                }else for(String field:new String[]{"name","ready","historyReady","historyPending","metadataOnly","activeTurnId","runtimeStatus","ownerPending","ownerWorking","requestStatus"})if(next.has(field))row.put(field,next.get(field));
            }
        }
        ArrayList<JSONObject> result=new ArrayList<>(rows.values());
        result.sort(Comparator.comparingInt((JSONObject row)->row.optInt("groupOrder",Integer.MAX_VALUE)).thenComparing(row->row.optString("groupId","chats")).thenComparingInt(row->row.optInt("order",Integer.MAX_VALUE)));
        return result;
    }
}
