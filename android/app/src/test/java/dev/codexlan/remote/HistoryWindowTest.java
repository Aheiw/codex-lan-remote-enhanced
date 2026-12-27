package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static dev.codexlan.remote.TaskPanel.fields;

public class HistoryWindowTest {
    private JSONObject page(int first,int end) {
        JSONArray turns=new JSONArray();
        for(int n=first;n<=end;n++)turns.put(fields("id","t"+n,"input","question "+n));
        return fields("id","chat","turns",turns,"nextCursor",first==1?JSONObject.NULL:"before"+first);
    }
    private JSONObject update(JSONObject previous,int end,boolean delta)throws Exception{
        JSONArray tail=new JSONArray();
        for(int n=end-4;n<=end;n++)tail.put("t"+n);
        JSONObject live=page(delta?end:end-4,end);
        live.remove("nextCursor");
        live.put("recentTurnOrder",tail).put("ready",true).put("historyReady",true).put("historyPartial",true);
        return MobileState.merge(previous,fields("threads",new JSONArray().put(live),"version",end,
            "sync",delta?"delta":"full","baseVersion",end-1));
    }
    private JSONObject chat(JSONObject state)throws Exception{
        return state.getJSONArray("threads").getJSONObject(0);
    }
    private void continuous(JSONObject transcript,int start,int end)throws Exception{
        JSONArray turns=transcript.getJSONArray("turns");
        assertEquals(end-start+1,turns.length());
        for(int i=start;i<=end;i++)assertEquals("t"+i,turns.getJSONObject(i-start).getString("id"));
    }
    @Test public void alignedAppendTrimsOnlyTheOldestTurnAndKeepsLiveFieldsSeparate() throws Exception {
        JSONObject cached = page(1, 50).put("writable", true).put("approvals", new JSONArray().put(fields("id", "old")));
        JSONObject previous = fields("version", 50, "threads", new JSONArray().put(cached));
        JSONObject live = chat(update(previous, 51, true));
        continuous(live, 2, 51);
        continuous(cached, 1, 50);
        assertSame(cached.getJSONArray("turns").getJSONObject(1), live.getJSONArray("turns").getJSONObject(0));
        assertFalse(live.has("writable"));
        assertFalse(live.has("approvals"));
        assertTrue(cached.getBoolean("writable"));
        assertEquals(1, cached.getJSONArray("approvals").length());
    }

    @Test public void matchingTailDoesNotHideAReorderedPrefix() throws Exception {
        JSONObject cached = page(1, 5);
        JSONObject previous = fields("version", 1, "threads", new JSONArray().put(cached));
        JSONArray changes = new JSONArray().put(fields("id", "t1", "input", "edited"))
            .put(fields("id", "t3")).put(fields("id", "t4")).put(fields("id", "t5"));
        JSONObject row = fields("id", "chat", "ready", true, "historyReady", true, "historyPending", true,
            "historyPartial", true, "recentTurnOrder", new JSONArray().put("t3").put("t4").put("t5"), "turns", changes);
        JSONObject delta = fields("sync", "delta", "baseVersion", 1, "version", 2, "threads", new JSONArray().put(row));
        JSONObject live = chat(MobileState.merge(previous, delta));
        continuous(live, 1, 5);
        assertEquals("edited", live.getJSONArray("turns").getJSONObject(0).getString("input"));
        assertEquals("question 1", cached.getJSONArray("turns").getJSONObject(0).getString("input"));
        assertFalse(live.has("historyPending"));
        assertTrue(row.getBoolean("historyPending"));
        assertFalse(changes.getJSONObject(1).has("input"));
    }

    @Test public void equalLengthOrdersStillCheckDuplicatesAndMissingIds() throws Exception {
        JSONObject previous = fields("version", 1, "threads", new JSONArray().put(page(1, 5)));
        for (boolean recent : new boolean[]{false, true}) {
            JSONArray order = new JSONArray();
            if (!recent) order.put("t1");
            order.put("t2").put("t4").put("t2").put("t5");
            JSONObject row = fields("id", "chat", "ready", true, "historyReady", true, "historyPartial", recent,
                recent ? "recentTurnOrder" : "turnOrder", order, "turns", new JSONArray());
            JSONObject delta = fields("sync", "delta", "baseVersion", 1, "version", 2, "threads", new JSONArray().put(row));
            JSONArray turns = chat(MobileState.merge(previous, delta)).getJSONArray("turns");
            assertEquals(4, turns.length());
            assertEquals("t1", turns.getJSONObject(0).getString("id"));
            assertEquals(recent ? "t4" : "t2", turns.getJSONObject(1).getString("id"));
            assertEquals(recent ? "t2" : "t4", turns.getJSONObject(2).getString("id"));
            assertEquals("t5", turns.getJSONObject(3).getString("id"));
            order.put(order.length() - 3, "t3").put(order.length() - 2, "t4").put(order.length() - 1, "missing");
            assertThrows(MobileState.SnapshotRequired.class, () -> MobileState.merge(previous, delta));
        }
    }

    @Test public void ongoingChatOutlivesBothFiveAndFiftyTurnCaches()throws Exception{
        JSONObject state=update(null,45,false),history=page(31,45);
        for(int n=46;n<=155;n++){
            state=update(state,n,true);
            JSONObject live=chat(state);
            history=MobileState.advancePage(history,live);
            assertSame(history,MobileState.advancePage(history,live));
            continuous(MobileState.prependHistory(live,history),31,n);
        }
        assertEquals(50,chat(state).getJSONArray("turns").length());
        assertEquals("before31",history.getString("nextCursor"));
        history=MobileState.prependHistory(history,page(16,30));
        history=MobileState.prependHistory(history,page(1,15));
        continuous(MobileState.prependHistory(chat(state),history),1,155);
    }
    @Test public void latePageIncludesEveryTurnSinceRequestAndKeepsNewerReplies()throws Exception{
        JSONObject state=update(null,15,false),history=page(1,15);
        for(int n=16;n<=30;n++)state=update(state,n,true);
        JSONObject live=chat(state);
        continuous(MobileState.prependHistory(live,history),1,30);
        JSONObject advanced=MobileState.advancePage(history,live);
        continuous(history,1,15);
        continuous(advanced,1,30);
        live.getJSONArray("turns").getJSONObject(19).put("input","new reply");
        assertEquals("new reply",MobileState.prependHistory(live,advanced).getJSONArray("turns").getJSONObject(29).getString("input"));
    }
    @Test public void disconnectedWindowRequiresFreshPageAfterBackgroundGap()throws Exception{
        JSONObject old=page(1,15),live=chat(update(update(null,15,false),106,false));
        continuous(live,102,106);
        assertNull(MobileState.advancePage(old,live));
        JSONObject history=MobileState.advancePage(page(92,106),live);
        for(int end=91;end>=1;end-=15){
            int start=Math.max(1,end-14);
            history=MobileState.prependHistory(history,page(start,end));
            continuous(MobileState.prependHistory(live,history),start,106);
        }
    }
}
