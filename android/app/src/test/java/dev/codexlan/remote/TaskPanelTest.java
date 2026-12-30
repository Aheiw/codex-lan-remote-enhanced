package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static dev.codexlan.remote.TaskPanel.fields;

public class TaskPanelTest {
    private static JSONObject contextTurn(String id, int used) {
        JSONObject usage = fields("total", 60000, "contextUsed", used, "contextLimit", 200000,
            "model", "model-a", "provider", "p");
        return fields("id", id, "status", "completed", "usage", usage);
    }

    @Test public void contextChangeUsesAdjacentCallCountsNotTotalsOrLivePercent() throws Exception {
        JSONObject first = contextTurn("a", 12500), last = contextTurn("b", 13001);
        JSONObject thread = fields("turns", new JSONArray().put(first).put(last), "tasks", fields("contextPercent", 2.5));
        JSONObject usage = last.getJSONObject("usage");
        usage.put("contextPercent", 6.5);
        String overview = UsagePresentation.contextOverview(thread);
        assertTrue(overview.startsWith("已用 2.5%\n"));
        assertTrue(overview.contains("上下文 13.001k/200k (6.5%)"));
        assertTrue(overview.contains("最近两轮 12.5k → 13.001k（+0.501k）"));
        assertEquals("上下文 13.001k/200k (6.5%) · 当前 2.5%", UsagePresentation.composerStatusText(usage, 2.5));
        usage.put("contextUsed", 12500).remove("contextPercent");
        assertEquals("最近两轮 12.5k → 12.5k（持平）", UsagePresentation.contextChange(thread));
        usage.put("contextUsed", 0);
        assertEquals("", UsagePresentation.contextChange(thread));
        usage.put("contextPercent", 0);
        assertEquals("最近两轮 12.5k → 0k（-12.5k）", UsagePresentation.contextChange(thread));
        assertFalse(UsagePresentation.contextOverview(thread).contains("压缩"));
    }

    @Test public void contextChangeDoesNotBridgeMissingUsageStaleHistoryOrDifferentModels() throws Exception {
        JSONObject first = contextTurn("a", 1000);
        for (Object[] mismatch : new Object[][]{
            {"model", "model-b"}, {"provider", "different"}, {"contextLimit", 200001},
            {"contextLimit", JSONObject.NULL}, {"contextUsed", 123.5}, {"contextUsed", "2000"},
            {"contextUsed", JSONObject.NULL}, {"contextUsed", -1}
        }) {
            JSONObject last = contextTurn("b", 2000);
            last.getJSONObject("usage").put((String) mismatch[0], mismatch[1]);
            assertEquals("", UsagePresentation.contextChange(fields("turns", new JSONArray().put(first).put(last))));
        }
        JSONObject last = contextTurn("b", 2000);
        JSONArray pair = new JSONArray().put(first).put(last);
        assertEquals("", UsagePresentation.contextChange(fields("turns", pair, "historyPending", true)));
        assertEquals("", UsagePresentation.contextChange(fields("turns", pair, "metadataOnly", true)));
        assertEquals("", UsagePresentation.contextChange(fields("turns", pair, "historyPartial", true,
            "recentTurnOrder", new JSONArray().put("b"))));
        assertEquals("", UsagePresentation.contextChange(fields("turns", new JSONArray().put(first).put(first))));
        assertEquals("", UsagePresentation.contextChange(fields("turns", new JSONArray().put(first)
            .put(fields("id", "gap", "status", "completed")).put(last))));
        pair.put(fields("id", "next", "status", "inProgress"));
        assertEquals("", UsagePresentation.contextChange(fields("turns", pair)));
        assertEquals("", UsagePresentation.contextChange(fields("turns", new JSONArray().put(last))));
    }

    @Test public void compactionTimeNeedsAnExplicitCompletedDesktopItem() throws Exception {
        long time = 1_800_000_012_345L;
        JSONObject compact = fields("status", "completed", "turnId", "t");
        JSONObject tasks = fields("compaction", compact);
        assertEquals("", UsagePresentation.compactionText(null));
        assertEquals("最近压缩 · 已完成", UsagePresentation.compactionText(tasks));
        for (Object invalid : new Object[]{0, -1, time / 1000, time * 1000, String.valueOf(time), time + 0.5}) {
            compact.put("completedAtMs", invalid);
            assertEquals("最近压缩 · 已完成", UsagePresentation.compactionText(tasks));
        }
        compact.put("completedAtMs", time);
        String expected = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA)
            .format(new java.util.Date(time));
        assertEquals("最近压缩 " + expected, UsagePresentation.compactionText(tasks));
        compact.put("status", "failed");
        assertEquals("最近压缩 · 失败", UsagePresentation.compactionText(tasks));
        compact.put("status", "inProgress");
        assertEquals("最近压缩 · 执行中", UsagePresentation.compactionText(tasks));
        assertFalse(UsagePresentation.contextOverview(fields("tasks", tasks)).contains(expected));
    }

    private static JSONObject idleChat() {
        return fields("id", "a", "ready", true, "writable", true, "tasksSupported", true,
            "tasks", fields("version", "v1"), "turns", new JSONArray().put(contextTurn("tip", 1000)));
    }

    @Test public void compactConfirmationIsBoundToComputerSelectionTurnAndTaskVersion() throws Exception {
        JSONObject shown = idleChat(), live = idleChat();
        JSONObject latest = fields("computer", "pc", "online", true, "selectedThreadId", "a",
            "threads", new JSONArray().put(live));
        var target = TaskPanel.CompactTarget.capture(shown, latest, "pc", "a", 1, 2);
        assertNotNull(target);
        assertEquals(target, TaskPanel.CompactTarget.capture(shown, latest, "pc", "a", 1, 2));
        assertNotEquals(target, TaskPanel.CompactTarget.capture(shown, latest, "pc", "a", 2, 2));
        assertNotEquals(target, TaskPanel.CompactTarget.capture(shown, latest, "pc", "a", 1, 3));
        assertNull(TaskPanel.CompactTarget.capture(shown, latest, "other", "a", 1, 2));
        assertNull(TaskPanel.CompactTarget.capture(shown, latest, "pc", "b", 1, 2));
        live.getJSONArray("turns").put(contextTurn("next", 1200));
        assertNull(TaskPanel.CompactTarget.capture(shown, latest, "pc", "a", 1, 2));
        shown.getJSONArray("turns").put(contextTurn("next", 1200));
        assertNotEquals(target, TaskPanel.CompactTarget.capture(shown, latest, "pc", "a", 1, 2));
        live.getJSONObject("tasks").put("version", "v2");
        assertNull(TaskPanel.CompactTarget.capture(shown, latest, "pc", "a", 1, 2));
    }

    @Test public void compactRejectsBusyOrRevokedSnapshotsOnEitherSide() throws Exception {
        for (Object[] blocked : new Object[][]{
            {"ready", false}, {"writable", false}, {"tasksSupported", false}, {"metadataOnly", true},
            {"historyPending", true}, {"approvals", new JSONArray().put(fields())}, {"questions", new JSONArray().put(fields())},
            {"ownerPending", true}, {"ownerWorking", true}, {"activeTurnId", "t"}, {"runtimeStatus", "active"},
            {"tasks", fields("version", "v1", "compaction", fields("status", "inProgress"))}
        }) {
            JSONObject changed = idleChat().put((String) blocked[0], blocked[1]);
            JSONObject latest = fields("online", true, "computer", "pc", "threads", new JSONArray().put(changed));
            assertNull(TaskPanel.CompactTarget.capture(idleChat(), latest, "pc", "a", 1, 2));
            latest.put("threads", new JSONArray().put(idleChat()));
            assertNull(TaskPanel.CompactTarget.capture(changed, latest, "pc", "a", 1, 2));
        }
        JSONObject latest = fields("online", false, "computer", "pc", "threads", new JSONArray().put(idleChat()));
        assertNull(TaskPanel.CompactTarget.capture(idleChat(), latest, "pc", "a", 1, 2));
        latest.put("online", true).put("catalogAuthoritative", true).put("catalog", new JSONArray());
        assertNull(TaskPanel.CompactTarget.capture(idleChat(), latest, "pc", "a", 1, 2));
    }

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
    @Test public void disappearingTabsFallBackAndReappearingTabsDoNotStealSelection(){
        for(int mask=0;mask<16;mask++){
            for(int selected:new int[]{0,1,2,4,8}){
                int visible=TaskPanel.visibleTab(mask,selected);
                if(mask==0)assertEquals(0,visible);
                else{
                    assertEquals(1,Integer.bitCount(visible));
                    assertTrue((mask&visible)!=0);
                    if((mask&selected)!=0)assertEquals(selected,visible);
                    assertEquals(visible,TaskPanel.visibleTab(15,visible));
                }
            }
        }
        assertEquals(8,TaskPanel.visibleTab(8,1));
        assertEquals(2,TaskPanel.visibleTab(6,8));
        assertEquals(2,TaskPanel.visibleTab(14,2));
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
        assertTrue(TaskPanel.matches(new StringBuilder("／创建聊天分支"), "fork"));
        assertTrue(TaskPanel.matches(new StringBuilder("/COMPACT"), "compact"));
        assertFalse(TaskPanel.matches("/compact!", "compact"));
        assertFalse(TaskPanel.matches("/pl","compact"));
        assertFalse(TaskPanel.matches("","plan"));
    }
    @Test public void longSlashInputsAreRejectedWithoutCopyingTheEditor() {
        for (char slash : new char[]{'/', '／'}) {
            CharSequence editor = new CharSequence() {
                public int length() { return 120001; }
                public char charAt(int index) { assertEquals(0, index); return slash; }
                public CharSequence subSequence(int start, int end) { throw new AssertionError("copied draft range"); }
                @Override public String toString() { throw new AssertionError("copied draft"); }
            };
            assertFalse(TaskPanel.matches(editor, "compact"));
        }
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
