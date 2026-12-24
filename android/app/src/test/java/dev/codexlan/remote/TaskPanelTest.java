package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static dev.codexlan.remote.TaskPanel.fields;

public class TaskPanelTest {
    @Test public void nativeApprovalUsesCompactChineseLabel(){
        assertEquals("是，实施此计划",ChatRows.userText("Please implement the plan."));
        assertEquals("Please implement the plan. Details",ChatRows.userText("Please implement the plan. Details"));
    }
    @Test public void dynamicTabsCoverEveryCombinationAndPartialUpdates()throws Exception{
        for(int mask=0;mask<8;mask++){
            JSONObject tasks=fields("agents",new JSONArray(),"plan",fields("version","empty"));
            if((mask&1)!=0)tasks.getJSONArray("agents").put(fields("status","completed"));
            if((mask&2)!=0)tasks.put("plan",fields("body","plan"));
            if((mask&4)!=0)tasks.put("goal",fields("objective","goal"));
            assertEquals(mask,TaskPanel.tabMask(tasks));
            assertEquals(mask,TaskPanel.tabMask(TaskPanel.mergeTasks(tasks,fields("goalReady",false))));
            assertEquals(mask&3,TaskPanel.tabMask(TaskPanel.mergeTasks(tasks,fields("goalReady",true,"goal",JSONObject.NULL))));
        }
        assertEquals(2,TaskPanel.tabMask(fields("plan",fields("steps",new JSONArray().put(fields("status","completed"))))));
    }
    @Test public void staleCacheDoesNotAnchorTheListAheadOfEveryPage()throws Exception{
        JSONObject live=fields("id","chat","turns",new JSONArray().put(fields("id","stale")).put(fields("id","tip","status","completed")),
            "recentTurnOrder",new JSONArray().put("tip"));
        JSONObject page=fields("id","chat","nextCursor","p","turns",new JSONArray().put(fields("id","old")).put(fields("id","tip","status","inProgress")));
        JSONArray merged=MobileState.prependHistory(live,page).getJSONArray("turns");
        assertEquals(2,merged.length());
        assertEquals("old",merged.getJSONObject(0).getString("id"));
        assertEquals("completed",merged.getJSONObject(1).getString("status"));
    }
    @Test public void recentPageAndCacheKeepTheLatestAtTheEnd()throws Exception{
        JSONObject a=fields("id","a"),b=fields("id","b"),c=fields("id","c");
        JSONObject recent=fields("id","one","turns",new JSONArray().put(a).put(b).put(c));
        JSONObject page=fields("id","one","turns",new JSONArray().put(b).put(c));
        JSONArray merged=MobileState.prependHistory(recent,page).getJSONArray("turns");
        assertEquals("a",merged.getJSONObject(0).getString("id"));
        assertEquals("c",merged.getJSONObject(2).getString("id"));
    }
    @Test public void partialWindowCanPagePastFiftyWithoutOverwritingLiveContent()throws Exception{
        JSONArray old=new JSONArray();
        for(int i=0;i<72;i++)old.put(fields("id","t"+i,"input","old"));
        JSONObject row=fields("id","one","ready",true,"historyReady",true,"historyPending",true,"historyPartial",true,
            "turns",new JSONArray().put(fields("id","t71","input","live")));
        JSONObject current=MobileState.merge(null,fields("threads",new JSONArray().put(row))).getJSONArray("threads").getJSONObject(0);
        assertFalse(current.optBoolean("historyPending"));
        JSONObject page=fields("id","one","turns",old);
        JSONArray turns=MobileState.prependHistory(current,page).getJSONArray("turns");
        assertEquals(72,turns.length());
        assertEquals("t0",turns.getJSONObject(0).getString("id"));
        assertEquals("live",turns.getJSONObject(71).getString("input"));
        assertThrows(MobileState.SnapshotRequired.class,()->MobileState.prependHistory(current,page.put("id","two")));
    }
    @Test public void filtersOnlyAtStartAndSupportsChinese(){
        for(String name:new String[]{"goal","plan","fork","compact"}){
            assertTrue(TaskPanel.matches("/",name));
            assertTrue(TaskPanel.matches("／"+name,name));
            assertFalse(TaskPanel.matches("x/"+name,name));
        }
        assertTrue(TaskPanel.matches("/分支","fork"));
        assertTrue(TaskPanel.matches("／目标","goal"));
        assertTrue(TaskPanel.matches("/PL","plan"));
        assertFalse(TaskPanel.matches("/pl","compact"));
        assertFalse(TaskPanel.matches("","plan"));
    }
    @Test public void statusesAndEditedOrder(){
        assertEquals("额度受限",TaskPanel.status("usageLimited"));
        assertEquals("预算用尽",TaskPanel.status("budgetLimited"));
        assertEquals("已完成",TaskPanel.status("complete"));
        JSONObject p=fields("body","正文","steps",new JSONArray().put(fields("step","B")).put(fields("step","A")));
        assertTrue(TaskPanel.planText(p).endsWith("1. B\n2. A"));
    }
    @Test public void labelsOnlyUseEvidenceFromThisTransport(){
        JSONObject path=fields("route","relay");
        assertEquals("已连接 · 局域网 · 直连",NetworkSettings.connectionLabel("已连接电脑","lan",true,path));
        assertEquals("已连接 · EasyTier · 中转",NetworkSettings.connectionLabel("已连接","easytier",true,path));
        assertEquals("已连接 · 皎月连 · 路径未知",NetworkSettings.connectionLabel("已连接","natpierce",true,path));
        assertEquals("已暂停 · EasyTier",NetworkSettings.connectionLabel("已暂停","easytier",false,path));
        JSONObject model=fields("model","cpx-route-12-34/gpt-6.3-astra");
        assertEquals("GPT-6.3 Astra",RequestStatus.modelAndTime(model,0));
        assertTrue(model.optString("model").startsWith("cpx-route-"));
    }
    @Test public void incrementalTasksNeverMoveBetweenChats()throws Exception{
        JSONObject old=fields("version",1,"threads",new JSONArray().put(fields("id","one","tasks",fields("version","a"))));
        JSONObject delta=fields("sync","delta","baseVersion",1,"version",2,"threads",new JSONArray()
            .put(fields("id","one","tasksUnchanged",true))
            .put(fields("id","two","tasks",fields("version","b"))));
        JSONArray rows=MobileState.merge(old,delta).getJSONArray("threads");
        assertEquals("a",rows.getJSONObject(0).getJSONObject("tasks").getString("version"));
        assertEquals("b",rows.getJSONObject(1).getJSONObject("tasks").getString("version"));
        delta.getJSONArray("threads").getJSONObject(0).put("id","missing");
        assertThrows(MobileState.SnapshotRequired.class,()->MobileState.merge(old,delta));
    }
    @Test public void mergeHistoryRetainsAccessModeOnMetadataOnlyLiveRows()throws Exception{
        JSONObject live=fields("id","chat-1","ready",true,"metadataOnly",true,"accessMode","dangerFullAccess","activeTurnId","turn-2","turns",new JSONArray());
        JSONObject history=fields("id","chat-1","turns",new JSONArray().put(fields("id","turn-1","input","hello")));
        JSONObject previous=fields("threads",new JSONArray().put(live));
        JSONObject merged=MobileState.mergeHistory(previous,history).getJSONArray("threads").getJSONObject(0);
        assertEquals("dangerFullAccess",merged.optString("accessMode"));
        assertEquals("turn-2",merged.optString("activeTurnId"));
    }
    @Test public void usagePresentationFormatsPercentageAndErrorBalances()throws Exception{
        JSONObject percentage=fields("kind","percentage","dailyUsedPercent",100.16,"weeklyUsedPercent",32.99,"planName","GPT + Gemini Plus");
        JSONObject subResp=fields("currentProvider","k站订阅","balance",percentage);
        assertEquals("日余 0% · 周67%",UsagePresentation.balanceBadgeText(subResp));
        assertEquals(0,UsagePresentation.remainingPercent(120));
        assertEquals(67,UsagePresentation.remainingPercent(33));

        JSONObject error=fields("kind","error","status",403,"code","GROUP_NOT_ALLOWED","message","分组受限");
        JSONObject errResp=fields("currentProvider","k站余额","balance",error);
        assertEquals("k站余额 --",UsagePresentation.balanceBadgeText(errResp));
        assertEquals("HTTP 403 · GROUP_NOT_ALLOWED：分组受限",UsagePresentation.balanceErrorText(error));
    }
}
