package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;

/** UI-thread gate: one preparation at a time, with forward progress under streaming. */
final class RenderGate {
    static boolean replyChanged(JSONObject before, JSONObject after) {
        JSONObject old = liveMessage(before), next = liveMessage(after);
        if (old == next) return false;
        return old == null || next == null || !old.optString("id").equals(next.optString("id"))
            || !old.optString("text").equals(next.optString("text"));
    }
    private static JSONObject liveMessage(JSONObject thread) {
        if (thread == null || !thread.optBoolean("ready")) return null;
        JSONArray turns = thread.optJSONArray("turns");
        JSONObject turn = turns == null ? null : turns.optJSONObject(turns.length() - 1);
        if (turn == null || !"inProgress".equals(turn.optString("status"))
                || !turn.optString("id").equals(MobileState.activeTurnId(thread))) return null;
        JSONArray timeline = turn.optJSONArray("timeline");
        JSONObject last = timeline == null ? null : timeline.optJSONObject(timeline.length() - 1);
        return last != null && "message".equals(last.optString("type")) ? last : null;
    }
    private boolean running;
    private int appliedRevision=-1;
    private String selectedChat="";
    private int selectionGeneration;
    boolean begin(){if(running)return false;running=true;return true;}
    void selectChat(String chat){
        String next=chat==null?"":chat;
        if(!selectedChat.equals(next)){selectedChat=next;selectionGeneration++;}
    }
    int selectionGeneration(){return selectionGeneration;}
    void invalidate(){selectionGeneration++;}
    boolean isCurrent(int expectedSelectionGeneration,boolean isVisible){
        return isVisible&&expectedSelectionGeneration==selectionGeneration;
    }
    boolean complete(int revision,int expectedSelectionGeneration,boolean samePage){
        running=false;
        if(!isCurrent(expectedSelectionGeneration,samePage)||revision<=appliedRevision)return false;
        appliedRevision=revision;return true;
    }
    void failed(){running=false;}
}
