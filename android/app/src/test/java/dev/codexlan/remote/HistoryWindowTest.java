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
