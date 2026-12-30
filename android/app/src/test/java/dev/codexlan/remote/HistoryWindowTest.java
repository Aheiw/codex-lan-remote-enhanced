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
    private JSONObject reply(String turn,String body){
        return fields("id",turn,"status","completed","agentMessages",new JSONArray().put(body),
            "timeline",new JSONArray().put(fields("id","answer","type","message","text",body)));
    }
    private JSONObject reading(){
        JSONObject live=fields("id","chat","ready",true,"historyReady",true,"writable",true,
            "approvals",new JSONArray().put(fields("id","old-request")),
            "turns",new JSONArray().put(reply("t1","previous")).put(reply("t2","complete answer")));
        return fields("version",1,"selectedThreadId","chat","threads",new JSONArray().put(live));
    }
    private void visible(JSONObject live,JSONObject older,String expected)throws Exception{
        JSONObject projected=new SentMessages().project(live,older);
        var rows=ProcessRows.prepare(ChatRows.build(projected,new ChatRows.History()));
        var messages=rows.stream().filter(row->row.type.equals("message")).toList();
        assertFalse(messages.isEmpty());
        ChatRows.Row last=messages.get(messages.size()-1);
        assertEquals("answer",last.data.getString("id"));
        assertEquals(expected,last.data.getString("text"));
    }
    @Test public void legacyReconnectCannotPruneOrMoveTheVisibleTailBeforeOwnerHistory()throws Exception{
        for(boolean partial:new boolean[]{false,true})for(boolean ready:new boolean[]{true,false}){
            JSONObject row=fields("id","chat","ready",ready,"historyReady",true,"ownerPending",ready,
                "historyPartial",partial,partial?"recentTurnOrder":"turnOrder",new JSONArray().put("t1"),
                "turns",new JSONArray().put(reply("t1","previous")));
            JSONObject first=MobileState.merge(reading(),fields("version",2,"threads",new JSONArray().put(row)));
            JSONObject live=chat(first);
            visible(live,null,"complete answer");
            continuous(live,1,2);
            assertFalse(live.has("turnOrder")||live.has("recentTurnOrder"));
            assertFalse(live.optBoolean("writable")||live.has("approvals"));
            assertFalse(MobileState.terminalStatusReady(live));
            JSONObject confirmed=fields("id","chat","ready",true,"historyReady",true,"turnOrder",new JSONArray().put("t1"),
                "turns",new JSONArray().put(reply("t1","edited")));
            JSONObject after=chat(MobileState.merge(first,fields("version",3,"sync","delta","baseVersion",2,
                "threads",new JSONArray().put(confirmed))));
            continuous(after,1,1);
            visible(after,null,"edited");
        }
    }
    @Test public void pendingOwnerKeepsReplyUntilAnExtensionOrAConfirmedRevision()throws Exception{
        JSONObject row=fields("id","chat","ready",true,"activeTurnId","t2","historyReady",true,"ownerPending",true,
            "turns",new JSONArray().put(reply("t2","complete").put("status","inProgress")));
        JSONObject snapshot=fields("version",2,"threads",new JSONArray().put(row));
        JSONObject pending=MobileState.merge(reading(),snapshot);
        visible(chat(pending),null,"complete answer");
        row.put("turns",new JSONArray().put(reply("t2","complete answer plus").put("status","inProgress")));
        JSONObject extended=MobileState.merge(pending,snapshot.put("version",3));
        visible(chat(extended),null,"complete answer plus");
        row.put("ownerPending",false).put("activeTurnId","").put("turnOrder",new JSONArray().put("t2"))
            .put("turns",new JSONArray().put(reply("t2","complete")));
        visible(chat(MobileState.merge(extended,snapshot.put("version",4))),null,"complete");
    }
    @Test public void disconnectedPageNeverReplacesLiveRowsDuringReconnect()throws Exception{
        JSONObject live=chat(reading()).put("ownerPending",true).put("historyPending",true);
        JSONObject old=fields("id","chat","turns",new JSONArray().put(reply("gone","outdated")),"nextCursor","p");
        visible(live,old,"complete answer");
        assertThrows(MobileState.SnapshotRequired.class,()->MobileState.prependHistory(live,old.put("id","other")));
    }
    @Test public void disconnectedPreviewCannotAppendAnOlderWindowButShowsANewActiveTurn()throws Exception{
        JSONObject row=fields("id","chat","ready",true,"historyReady",true,"ownerPending",true,
            "turns",new JSONArray().put(reply("unrelated","outdated")));
        JSONObject snapshot=fields("version",2,"threads",new JSONArray().put(row));
        JSONObject pending=MobileState.merge(reading(),snapshot);
        visible(chat(pending),null,"complete answer");
        row.put("activeTurnId","t3").put("turns",new JSONArray().put(reply("t3","new live").put("status","inProgress")));
        visible(chat(MobileState.merge(pending,snapshot.put("version",3))),null,"new live");
    }
    @Test public void confirmedRemovalCanClearAReplyWithoutChangingTurnId()throws Exception{
        JSONObject row=fields("id","chat","ready",true,"historyReady",true,"turnOrder",new JSONArray().put("t2"),
            "turns",new JSONArray().put(fields("id","t2","status","completed","input","question",
                "timeline",new JSONArray(),"agentMessages",new JSONArray())));
        JSONObject thread=chat(MobileState.merge(reading(),fields("version",2,"threads",new JSONArray().put(row))));
        assertTrue(ChatRows.build(thread).stream().noneMatch(item->item.type.equals("message")));
    }
    @Test public void delayedLargeBodyCannotUndoVisibleTextOrHideOwnerFailure()throws Exception{
        JSONObject turn=reply("t2","old").put("replyPending",true).put("status","failed").put("failureReason","error");
        JSONObject row=fields("id","chat","ready",true,"historyReady",true,"turnOrder",new JSONArray().put("t2"),
            "turns",new JSONArray().put(turn));
        JSONObject snapshot=fields("version",2,"threads",new JSONArray().put(row));
        JSONObject pending=MobileState.merge(reading(),snapshot);
        visible(chat(pending),null,"complete answer");
        assertEquals("failed",chat(pending).getJSONArray("turns").getJSONObject(0).getString("status"));
        assertEquals("old",turn.getJSONArray("timeline").getJSONObject(0).getString("text"));
        turn.remove("replyPending");
        visible(chat(MobileState.merge(pending,snapshot.put("version",3))),null,"old");
    }
    @Test public void earlierPreviewCannotExtendAReplyFromAnotherAttempt()throws Exception{
        JSONObject state=reading();
        chat(state).getJSONArray("turns").getJSONObject(1).put("startedAtMs",20000);
        JSONObject stale=reply("t2","complete answer old").put("startedAtMs",10000);
        JSONObject row=fields("id","chat","ready",true,"historyReady",true,"ownerPending",true,
            "turns",new JSONArray().put(stale));
        JSONObject wire=fields("version",2,"threads",new JSONArray().put(row));
        visible(chat(MobileState.merge(state,wire)),null,"complete answer");
        stale.put("startEstimated",true);
        visible(chat(MobileState.merge(state,wire)),null,"complete answer old");
        stale.remove("startEstimated");
        row.put("ownerPending",false).put("turnOrder",new JSONArray().put("t2"));
        visible(chat(MobileState.merge(state,wire)),null,"complete answer old");
    }
    @Test public void newPendingAttemptDoesNotReuseOldInputOrAnswers()throws Exception{
        JSONObject state=reading();
        JSONObject old=chat(state).getJSONArray("turns").getJSONObject(1).put("startedAtMs",10000).put("input","old");
        JSONObject turn=fields("id","t2","status","failed","failureReason","quota","startedAtMs",20000,
            "replyPending",true,"timeline",new JSONArray(),"agentMessages",new JSONArray());
        JSONObject row=fields("id","chat","ready",true,"historyReady",true,"turnOrder",new JSONArray().put("t2"),
            "turns",new JSONArray().put(turn));
        JSONObject wire=fields("version",2,"threads",new JSONArray().put(row));
        JSONObject merged=chat(MobileState.merge(state,wire));
        JSONObject current=merged.getJSONArray("turns").getJSONObject(0);
        assertEquals("quota",current.getString("failureReason"));
        assertEquals("",current.optString("input"));
        assertEquals(0,current.getJSONArray("agentMessages").length());
        assertEquals(0,MobileState.timeline(current).length());
        old.put("startEstimated",true);
        visible(chat(MobileState.merge(state,wire)),null,"complete answer");
    }
    @Test public void backgroundSummaryDoesNotAttachPreviousBodyToTheNewStart()throws Exception{
        JSONObject state=reading();
        chat(state).getJSONArray("turns").getJSONObject(1).put("startedAtMs",10000).put("input","old");
        JSONObject summary=fields("id","t2","status","inProgress","startedAtMs",20000);
        JSONObject row=fields("id","chat","ready",true,"historyReady",true,"metadataOnly",true,
            "turns",new JSONArray().put(summary));
        JSONObject wire=fields("version",2,"baseVersion",1,"sync","delta","threads",new JSONArray().put(row));
        JSONObject current=chat(MobileState.merge(state,wire)).getJSONArray("turns").getJSONObject(1);
        assertEquals(20000,current.getLong("startedAtMs"));
        assertEquals(0,MobileState.timeline(current).length());
        summary.put("startEstimated",true);
        visible(chat(MobileState.merge(state,wire)),null,"complete answer");
        visible(chat(state),null,"complete answer");
    }
    @Test public void latePrefetchCannotPopulateAnotherAttemptWithOldInputAndTools()throws Exception{
        JSONObject stale=reply("t2","old").put("startedAtMs",10000).put("input","prior question")
            .put("toolResults",new JSONArray().put(fields("type","commandExecution")));
        JSONObject page=fields("id","chat","turns",new JSONArray().put(stale));
        JSONObject summary=fields("id","t2","status","inProgress","startedAtMs",20000);
        JSONObject row=fields("id","chat","ready",true,"metadataOnly",true,"turns",new JSONArray().put(summary));
        JSONObject state=fields("threads",new JSONArray().put(row));
        JSONObject current=chat(MobileState.mergeHistory(state,page)).getJSONArray("turns").getJSONObject(0);
        assertEquals(20000,current.getLong("startedAtMs"));
        assertFalse(current.has("toolResults"));
        assertEquals(0,MobileState.timeline(current).length());
        summary.put("startedAtMs",10000);
        visible(chat(MobileState.mergeHistory(state,page)),null,"old");
    }
    @Test public void provisionalUpdatesCannotEraseTheRetainedBodysConfirmedStart()throws Exception{
        for(boolean estimated:new boolean[]{false,true}){
            JSONObject state=reading();
            chat(state).getJSONArray("turns").getJSONObject(1).put("startedAtMs",10000);
            JSONObject summary=fields("id","t2","status","inProgress");
            if(estimated)summary.put("startedAtMs",10100).put("startEstimated",true);
            JSONObject row=fields("id","chat","ready",true,"historyReady",true,"metadataOnly",true,
                "turns",new JSONArray().put(summary));
            JSONObject wire=fields("version",2,"threads",new JSONArray().put(row));
            JSONObject partial=MobileState.merge(state,wire);
            visible(chat(partial),null,"complete answer");
            JSONObject stale=reply("t2","complete answer old").put("startedAtMs",9000);
            row.put("ownerPending",true).put("metadataOnly",false).put("turns",new JSONArray().put(stale));
            visible(chat(MobileState.merge(partial,wire.put("version",3))),null,"complete answer");
        }
    }
    @Test public void unconfirmedBackgroundSummaryDoesNotClearTheNewerAttempt()throws Exception{
        JSONObject state=reading();
        chat(state).getJSONArray("turns").getJSONObject(1).put("startedAtMs",20000);
        JSONObject stale=fields("id","t2","status","failed","startedAtMs",10000);
        JSONObject row=fields("id","chat","ready",true,"historyReady",true,"metadataOnly",true,
            "ownerPending",true,"turns",new JSONArray().put(stale));
        JSONObject merged=chat(MobileState.merge(state,fields("version",2,"threads",new JSONArray().put(row))));
        visible(merged,null,"complete answer");
        assertEquals("completed",merged.getJSONArray("turns").getJSONObject(1).getString("status"));
    }
    @Test public void lateBackgroundHistoryCannotReplaceRepliesOrResurrectRemovedTurns()throws Exception{
        JSONObject old=fields("id","chat","historyReady",true,"ready",false,"turns",new JSONArray().put(reply("t1","previous")));
        JSONObject offline=MobileState.offline(reading());
        visible(chat(MobileState.mergeHistory(offline,old)),null,"complete answer");
        old.put("turns",new JSONArray().put(reply("t2","complete")));
        visible(chat(MobileState.mergeHistory(offline,old)),null,"complete answer");
        JSONObject confirmed=reading();
        chat(confirmed).put("turnOrder",new JSONArray().put("t1")).put("turns",new JSONArray().put(reply("t1","edited")));
        visible(chat(MobileState.mergeHistory(confirmed,old)),null,"edited");
    }
    @Test public void backgroundStatusUpdatesDoNotMoveOlderTurnsPastTheVisibleReply()throws Exception{
        for(boolean delta:new boolean[]{false,true})for(boolean pending:new boolean[]{false,true}){
            JSONObject previous=reading();
            JSONObject summary=fields("id","t1","status","failed","failureReason","quota");
            JSONObject row=fields("id","chat","metadataOnly",true,"ready",true,"historyReady",!pending,
                "ownerPending",pending,"turns",new JSONArray().put(summary));
            JSONObject wire=fields("version",2,"baseVersion",1,"sync",delta?"delta":"full","threads",new JSONArray().put(row));
            JSONObject background=MobileState.merge(previous,wire);
            JSONObject cached=chat(background);
            continuous(cached,1,2);
            visible(cached,null,"complete answer");
            assertEquals("quota",cached.getJSONArray("turns").getJSONObject(0).getString("failureReason"));
            assertEquals("",MobileState.turnStopSummary(cached));
            assertFalse(cached.has("writable")||cached.has("approvals"));
            assertFalse(summary.has("timeline"));
            assertEquals("completed",chat(previous).getJSONArray("turns").getJSONObject(0).getString("status"));

            JSONObject reconnect=fields("id","chat","ready",true,"ownerPending",true,"turns",new JSONArray());
            JSONObject selected=MobileState.merge(background,fields("version",3,"threads",new JSONArray().put(reconnect)));
            visible(chat(selected),null,"complete answer");
            reconnect.put("ownerPending",false).put("historyReady",true).put("turnOrder",new JSONArray().put("t1"))
                .put("turns",new JSONArray().put(reply("t1","edited")));
            JSONObject revised=chat(MobileState.merge(selected,fields("version",4,"threads",new JSONArray().put(reconnect))));
            continuous(revised,1,1);
            visible(revised,null,"edited");
        }
    }
    @Test public void backgroundStatusStillAppendsNewTurnsAndHonorsExplicitOrder()throws Exception{
        JSONObject row=fields("id","chat","metadataOnly",true,"ready",true,"historyReady",true,
            "turns",new JSONArray().put(fields("id","t3","status","failed","failureReason","quota")));
        JSONObject wire=fields("version",2,"threads",new JSONArray().put(row));
        JSONObject current=MobileState.merge(reading(),wire);
        continuous(chat(current),1,3);
        assertFalse(MobileState.turnStopSummary(chat(current)).isEmpty());
        row.put("turnOrder",new JSONArray().put("t2").put("t1")).put("turns",new JSONArray());
        JSONObject reordered=chat(MobileState.merge(current,wire.put("version",3)));
        assertEquals(2,reordered.getJSONArray("turns").length());
        visible(reordered,null,"previous");
    }
    @Test public void latePrefetchCanOnlyFillDetailsOfTheSameFailure()throws Exception{
        JSONObject stale=reply("t2","complete answer").put("status","failed").put("failureReason","network")
            .put("failureDetail","network timeout").put("startedAtMs",1234);
        JSONObject page=fields("id","chat","turns",new JSONArray().put(stale));
        for(String cause:new String[]{"","quota","network"}){
            JSONObject summary=fields("id","t2","status",cause.isEmpty()?"completed":"failed","startedAtMs",1234);
            if(!cause.isEmpty())summary.put("failureReason",cause);
            JSONObject live=fields("id","chat","ready",true,"metadataOnly",true,"turns",new JSONArray().put(summary));
            JSONObject state=fields("threads",new JSONArray().put(live));
            JSONObject merged=chat(MobileState.mergeHistory(state,page)).getJSONArray("turns").getJSONObject(0);
            assertEquals(cause,merged.optString("failureReason"));
            assertEquals(cause.equals("network")?"network timeout":"",merged.optString("failureDetail"));
            summary.put("startedAtMs",2345);
            merged=chat(MobileState.mergeHistory(state,page)).getJSONArray("turns").getJSONObject(0);
            assertEquals("",merged.optString("failureDetail"));
        }
        assertEquals("network timeout",stale.getString("failureDetail"));
    }

    @Test public void matchingBackgroundSummaryPreservesTheKnownFailureDetailOnlyForTheSameAttempt()throws Exception{
        JSONObject state=reading();
        chat(state).getJSONArray("turns").getJSONObject(1).put("status","failed").put("failureReason","network")
            .put("failureDetail","network timeout").put("startedAtMs",1234);
        JSONObject summary=fields("id","t2","status","failed","failureReason","network","startedAtMs",1234);
        JSONObject row=fields("id","chat","ready",true,"metadataOnly",true,"turns",new JSONArray().put(summary));
        JSONObject wire=fields("version",2,"threads",new JSONArray().put(row));
        for(int start:new int[]{1234,2345}){
            summary.put("startedAtMs",start);
            JSONObject latest=chat(MobileState.merge(state,wire)).getJSONArray("turns").getJSONObject(1);
            assertEquals(start==1234?"network timeout":"",latest.optString("failureDetail"));
        }
        assertFalse(summary.has("failureDetail"));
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
    @Test public void sameTipCannotHideInsertionsOrRestoreRemovedTurnsInTheConfirmedWindow()throws Exception{
        JSONObject state=update(null,10,false),live=chat(state);
        JSONObject stale=page(2,10);
        stale.getJSONArray("turns").put(5,fields("id","removed","input","obsolete"));
        String before=stale.toString();
        continuous(MobileState.prependHistory(live,stale),2,10);
        JSONObject repaired=MobileState.advancePage(stale,live);
        continuous(repaired,2,10);
        assertEquals("before2",repaired.getString("nextCursor"));
        assertSame(repaired,MobileState.advancePage(repaired,live));
        state=update(state,11,true);
        continuous(MobileState.advancePage(repaired,chat(state)),2,11);
        assertEquals(before,stale.toString());
    }
    @Test public void lateCatalogPrefetchStopsAtTheConfirmedWindowEvenWhenItsTipIsDifferent()throws Exception{
        JSONObject state=update(null,10,false);
        JSONObject stale=page(2,11);
        stale.remove("nextCursor");
        stale.getJSONArray("turns").put(5,fields("id","removed","input","obsolete"));
        JSONObject merged=chat(MobileState.mergeHistory(state,stale));
        continuous(merged,2,10);
        assertEquals("question 10",merged.getJSONArray("turns").getJSONObject(8).getString("input"));
        continuous(chat(state),6,10);
    }
    @Test public void theFirstConfirmedIdCanBeMissingOrOutOfOrderOnAnOlderPage()throws Exception{
        JSONObject state=update(null,10,false),live=chat(state);
        for(boolean missing:new boolean[]{true,false}){
            JSONObject stale=page(2,10);
            JSONArray rows=stale.getJSONArray("turns");
            JSONObject first=rows.getJSONObject(4);
            if(missing)rows.remove(4);
            else rows.put(4,rows.getJSONObject(5)).put(5,first);
            JSONObject repaired=MobileState.advancePage(stale,live);
            continuous(repaired,2,10);
            assertSame(repaired,MobileState.advancePage(repaired,live));
            stale.remove("nextCursor");
            continuous(chat(MobileState.mergeHistory(state,stale)),2,10);
        }
    }
    @Test public void repeatedProjectionUsesCurrentRowsAndNeverMutatesThePageOrEarlierFrames()throws Exception{
        SentMessages sent=new SentMessages();
        JSONObject history=page(1,120),live=chat(update(null,120,false));
        String original=history.toString();
        JSONObject first=sent.project(live,history);
        JSONObject edited=chat(update(null,120,false));
        edited.getJSONArray("turns").put(0,reply("t116","changed")).put(4,reply("t120","latest"));
        edited.put("writable",false);
        sent.pending("chat","draft","pending",java.util.Set.of(),new JSONArray());
        JSONObject second=sent.project(edited,history);
        continuous(second,1,120);
        assertSame(history.getJSONArray("turns").getJSONObject(0),second.getJSONArray("turns").getJSONObject(0));
        for(int i=0;i<5;i++)assertSame(edited.getJSONArray("turns").getJSONObject(i),second.getJSONArray("turns").getJSONObject(i+115));
        assertEquals("pending",second.getJSONArray("confirmedMessages").getJSONObject(0).getString("text"));
        assertFalse(second.has("nextCursor")||second.getBoolean("writable"));
        assertEquals("question 120",first.getJSONArray("turns").getJSONObject(119).getString("input"));
        assertEquals(original,history.toString());
        assertThrows(MobileState.SnapshotRequired.class,()->sent.project(chat(update(null,120,false)).put("id","other"),history));
    }
    @Test public void repeatedProjectionChecksTheWholeOverlapAndRejectsDuplicateOrReplacedPages()throws Exception{
        SentMessages sent=new SentMessages();
        JSONObject history=page(1,15),live=chat(update(null,15,false));
        sent.project(live,history);
        JSONObject changed=page(1,15);
        changed.getJSONArray("turns").put(0,reply("t1","edited"));
        assertSame(changed.getJSONArray("turns").getJSONObject(0),sent.project(live,changed).getJSONArray("turns").getJSONObject(0));
        JSONObject duplicate=page(1,15);
        duplicate.getJSONArray("turns").put(0,reply("t2","old"));
        for(int i=0;i<2;i++)continuous(sent.project(live,duplicate),2,15);
        sent.project(live,history);
        JSONObject sparse=MobileState.copyFields(live).put("turns",new JSONArray().put(reply("t3","changed"))
            .put(reply("t12","new")).put(reply("t13","new")).put(reply("t14","new")).put(reply("t15","new")));
        sparse.remove("recentTurnOrder");
        JSONObject projected=sent.project(sparse,history);
        continuous(projected,1,15);
        assertEquals("changed",projected.getJSONArray("turns").getJSONObject(2).getJSONArray("agentMessages").getString(0));
        JSONObject revised=MobileState.copyFields(live).put("recentTurnOrder",new JSONArray().put("t11").put("t14").put("t15"))
            .put("turns",new JSONArray().put(reply("t11","edited")).put(reply("t14","new")).put(reply("t15","new")));
        assertEquals(13,sent.project(revised,history).getJSONArray("turns").length());
        continuous(sent.project(chat(update(null,16,false)),history),1,16);
    }

    @Test public void shortFirstPageDoesNotPullOlderCachedTurnsBackIntoView()throws Exception{
        SentMessages sent=new SentMessages();
        JSONObject history=page(36,50),live=page(1,50);
        live.remove("nextCursor");
        for(int pass=0;pass<3;pass++){
            JSONObject result=sent.project(live,history);
            continuous(result,36,50);
            assertSame(live.getJSONArray("turns").getJSONObject(35),result.getJSONArray("turns").getJSONObject(0));
            assertSame(live.getJSONArray("turns").getJSONObject(49),result.getJSONArray("turns").getJSONObject(14));
        }
        continuous(live,1,50);
        continuous(history,36,50);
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
