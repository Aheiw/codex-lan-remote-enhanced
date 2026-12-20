package dev.codexlan.remote;

import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ProcessRowsTest {
    private static List<ChatRows.Row> rows(JSONArray timeline) throws Exception {
        JSONObject turn = new JSONObject().put("id","t").put("status","inProgress").put("timeline",timeline);
        return ProcessRows.prepare(ChatRows.build(new JSONObject().put("id","chat").put("activeTurnId","t")
            .put("turns",new JSONArray().put(turn))));
    }

    private static JSONObject item(String id, String type) throws Exception {
        return new JSONObject().put("id",id).put("type",type).put("text",id);
    }

    @Test public void bodyCollapsesEarlierWorkAndLeavesNewThinkingOpen() throws Exception {
        JSONArray timeline = new JSONArray().put(item("first","reasoningSummary"))
            .put(item("cmd","tool").put("exitCode",1)).put(item("latest","reasoningSummary"));
        List<ChatRows.Row> before = rows(timeline);
        ChatRows.Row header = before.get(0);
        assertTrue(ProcessRows.expanded(header, Map.of()));
        assertEquals(1,header.data.getInt("failed"));
        assertFalse(before.get(1).data.getBoolean("defaultOpen"));
        assertTrue(before.get(3).data.getBoolean("defaultOpen"));
        assertEquals(1, ProcessRows.visible(before,Map.of(header.key,false)).size());
        timeline.put(item("empty","message").put("text"," "));
        assertTrue(ProcessRows.expanded(rows(timeline).get(0),Map.of()));
        timeline.put(item("answer","message")).put(item("next","reasoningSummary"));
        List<ChatRows.Row> after = rows(timeline);
        List<ChatRows.Row> visible = ProcessRows.visible(after,Map.of(header.key,true));
        assertEquals(3,visible.size());
        assertEquals("process",visible.get(0).type);
        assertEquals("message",visible.get(1).type);
        assertTrue(visible.get(2).data.getBoolean("defaultOpen"));
        assertEquals(6,ProcessRows.visible(after,Map.of(after.get(0).key,true)).size());
    }

    @Test public void commandsOnlyHaveAFooterAndNeverHideApprovalOrAnswer() throws Exception {
        JSONArray timeline = new JSONArray();
        for (int i=0;i<8;i++) timeline.put(item("command"+i,"tool"));
        timeline.put(item("reply","message"));
        List<ChatRows.Row> prepared = rows(timeline);
        prepared.add(new ChatRows.Row("approval","approval",new JSONObject()));
        List<ChatRows.Row> collapsed = ProcessRows.visible(prepared,Map.of());
        assertEquals("message",collapsed.get(1).type);
        assertEquals("approval",collapsed.get(collapsed.size()-1).type);
        List<ChatRows.Row> opened = ProcessRows.visible(prepared,Map.of(prepared.get(0).key,true));
        assertEquals("processEnd",opened.get(9).type);
        assertEquals("message",opened.get(10).type);
    }

    @Test public void standaloneThoughtClosesAtVisibleText() throws Exception {
        JSONArray timeline = new JSONArray().put(item("summary","reasoningSummary"));
        assertTrue(rows(timeline).get(0).data.getBoolean("defaultOpen"));
        assertFalse(rows(timeline.put(item("reply","message"))).get(0).data.getBoolean("defaultOpen"));
    }
}
