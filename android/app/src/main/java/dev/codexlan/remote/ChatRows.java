package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/** Presentation data only; prepare off the UI thread, instantiate views on demand. */
final class ChatRows {
    private static final java.util.regex.Pattern MY_REQUEST_HEADER = java.util.regex.Pattern.compile("(?m)^## My request:\\s*");
    private static final java.util.regex.Pattern IMAGE_TAG = java.util.regex.Pattern.compile("<image\\b[^>]*>\\s*(?:</image>)?");
    private static final java.util.regex.Pattern FILE_CITATION = java.util.regex.Pattern.compile(":{1,2}codex-file-citation\\{(?:[^}\\\"'\\r\\n]|\\\"[^\\\"\\r\\n]*\\\"|'[^'\\r\\n]*')*\\}");
    private static final java.util.regex.Pattern AMBIENT_MY_REQUEST = java.util.regex.Pattern.compile("^#{1,6}\\s*My request:\\s*");
    private static final java.util.regex.Pattern NAV_MY_REQUEST = java.util.regex.Pattern.compile("^#+\\s*My request:\\s*");

    static String stripAmbient(String value){
        String text=value.trim();boolean changed=false;
        for(int pass=0;pass<24;pass++){
            String close=null;
            if(text.startsWith("<in-app-browser-context source=\"ambient-ui-state\""))close="</in-app-browser-context>";
            else if(text.startsWith("<external_codex_apps_open_page>"))close="</external_codex_apps_open_page>";
            if(close!=null){int end=text.indexOf(close);if(end<0)break;text=text.substring(end+close.length()).trim();changed=true;continue;}
            if(changed){String next=AMBIENT_MY_REQUEST.matcher(text).replaceFirst("").trim();if(!next.equals(text)){text=next;continue;}}
            break;
        }
        return changed?text:value;
    }
    static String userText(String value){
        String text=stripAmbient(value),wrapper=text.trim();
        if(wrapper.startsWith("# Files mentioned by the user:")||wrapper.startsWith("# Files pasted by the user:")){
            text=wrapper;
            java.util.regex.Matcher request=MY_REQUEST_HEADER.matcher(text);
            if(request.find())text=text.substring(request.end()).trim();
            else text="";
            text=IMAGE_TAG.matcher(text).replaceAll("").trim();
            return text.isEmpty()?"附件":displayText(text);
        }
        return text.isEmpty()?"已同步页面上下文":displayText(text);
    }
    static String displayText(String value){
        String clean=FILE_CITATION.matcher(value).replaceAll("");if(!clean.equals(value))value=clean.trim();
        String trimmed=value.trim();
        if(!trimmed.startsWith("<send_user_message_question_reply>")||!trimmed.endsWith("</send_user_message_question_reply>"))return value;
        try{
            Object parsed=new org.json.JSONTokener(trimmed.substring(34,trimmed.length()-35)).nextValue();
            JSONArray replies=parsed instanceof JSONArray?(JSONArray)parsed:new JSONArray().put(parsed);StringBuilder result=new StringBuilder();
            for(int i=0;i<replies.length();i++){JSONObject reply=replies.getJSONObject(i);if(result.length()>0)result.append("\n\n");String question=reply.optString("question");if(!question.isEmpty())result.append(question).append("\n");result.append("已回复：").append(reply.getString("answer"));}
            return result.toString();
        }catch(Exception ignored){return value;}
    }
    static String navigationText(JSONObject item){
        String value=stripAmbient(item.optString("text")).trim();
        if(value.startsWith("<send_user_message_question_reply>"))try{
            JSONArray replies=new JSONArray(value.substring(value.indexOf('['),value.lastIndexOf(']')+1));StringBuilder answers=new StringBuilder();
            for(int i=0;i<replies.length();i++){String answer=replies.getJSONObject(i).optString("answer");if(!answer.isEmpty()){if(answers.length()>0)answers.append("；");answers.append(answer);}}
            if(answers.length()>0)value=answers.toString();
        }catch(Exception ignored){}
        int contextEnd=value.indexOf("</in-app-browser-context>");if(value.startsWith("<in-app-browser-context")&&contextEnd>=0)value=value.substring(contextEnd+25).trim();
        value=NAV_MY_REQUEST.matcher(value).replaceFirst("").replace('\n',' ').trim();
        return value.substring(0,Math.min(120,value.length()));
    }
    static final class Row {
        final String key, type, signature;
        final JSONObject data;
        Row(String key, String type, JSONObject data) {
            this.key=key; this.type=type; this.data=data; signature=type+":"+data.toString();
        }
    }
    static List<Row> build(JSONObject thread) throws Exception {
        List<Row> rows=new ArrayList<>();
        String chat=thread.optString("id");
        JSONArray turns=thread.optJSONArray("turns");
        if(turns==null || turns.length()==0) rows.add(new Row(chat+":welcome","welcome",new JSONObject()));
        else for(int i=0;i<turns.length();i++) {
            JSONObject turn=turns.getJSONObject(i);
            String prefix=chat+":"+turn.optString("id","turn-"+i)+":";
            JSONArray timeline=MobileState.timeline(turn), tools=new JSONArray();
            int lastMessage=-1;for(int j=0;j<timeline.length();j++)if("message".equals(timeline.getJSONObject(j).optString("type")))lastMessage=j;
            for(int j=0;j<timeline.length();j++) if("tool".equals(timeline.getJSONObject(j).optString("type"))) tools.put(timeline.getJSONObject(j));
            boolean grouped=false;
            for(int j=0;j<timeline.length();j++) {
                JSONObject item=timeline.getJSONObject(j);String type=item.optString("type");
                if("tool".equals(type)) {
                    if(!grouped)rows.add(new Row(prefix+"tools","tools",new JSONObject().put("items",tools)));
                    grouped=true;
                } else if(("user".equals(type)||"message".equals(type))&&(!item.optString("text").isEmpty()||item.optJSONArray("files")!=null&&item.optJSONArray("files").length()>0)) {
                    JSONObject display=item;
                    boolean finalFiles="completed".equals(turn.optString("status"))&&("final_answer".equals(item.optString("phase"))||j==lastMessage&&!"commentary".equals(item.optString("phase")));
                    if("message".equals(type)&&!finalFiles){display=new JSONObject();java.util.Iterator<String> keys=item.keys();while(keys.hasNext()){String key=keys.next();if(!"files".equals(key))display.put(key,item.get(key));}}
                    if("message".equals(type)){display=MobileState.copyFields(display).put("streaming","inProgress".equals(turn.optString("status"))&&j==lastMessage);}
                    rows.add(new Row(prefix+item.optString("id","item-"+j),type,display));
                }
            }
            String status=turn.optString("status"), failure=turn.optString("failureReason");
            if("failed".equals(status)||!failure.isEmpty()||"interrupted".equals(status)||"cancelled".equals(status)){
                boolean isError="failed".equals(status)||!failure.isEmpty();
                String reason=failure.isEmpty()?"failed":failure;
                rows.add(new Row(prefix+"notice","notice",new JSONObject().put("error",isError).put("title",isError?MobileState.failureTitle(reason):"任务已停止").put("detail",isError?MobileState.failureDetail(reason):"此轮执行已被中断，可继续发送消息或重试。")));
            }
            if(i==turns.length()-1&&!"inProgress".equals(status)){
                JSONObject usage=turn.optJSONObject("usage");
                String summary=UsagePresentation.turnSummaryText(usage);
                if(!summary.isEmpty()){
                    rows.add(new Row(prefix+"turn_usage","turn_usage",new JSONObject().put("summary",summary).put("usage",usage)));
                }
            }
        }
        if(MobileState.activeTurnId(thread).isEmpty()&&"systemError".equals(thread.optString("runtimeStatus"))){
            boolean alreadyError=!rows.isEmpty()&&"notice".equals(rows.get(rows.size()-1).type)&&rows.get(rows.size()-1).data.optBoolean("error");
            if(!alreadyError){
                rows.removeIf(row->row.type.equals("welcome"));
                rows.add(new Row(chat+":runtime-error","notice",new JSONObject().put("error",true).put("title","电脑端运行异常").put("detail","电脑端 Codex 会话状态异常，任务已停止，请检查电脑端或重试。")));
            }
        }
        JSONArray confirmed=thread.optJSONArray("confirmedMessages");if(confirmed!=null)for(int i=0;i<confirmed.length();i++){JSONObject item=confirmed.getJSONObject(i);rows.removeIf(row->row.type.equals("welcome"));rows.add(new Row(chat+":sent:"+item.optString("id"),"user",item));}
        JSONArray queued=thread.optJSONArray("queuedMessages");if(queued!=null)for(int i=0;i<queued.length();i++){JSONObject item=queued.getJSONObject(i);rows.removeIf(row->row.type.equals("welcome"));rows.add(new Row(chat+":queued:"+item.optString("id"),"user",new JSONObject().put("queuedId",item.optString("id")).put("text",item.optString("text")).put("files",item.optJSONArray("files")).put("delivery",item.optString("status").equals("outcome-unknown")?"发送状态待确认":"已排队 · 点击立即发送/编辑/撤回")));}
        JSONObject activity=thread.optJSONObject("activity");
        if(thread.optBoolean("ready")&&!thread.optString("activeTurnId").isEmpty())rows.add(new Row(chat+":activity","activity",activity==null?new JSONObject().put("label","正在思考…"):activity));
        JSONArray approvals=thread.optJSONArray("approvals");
        JSONArray questions=thread.optJSONArray("questions");
        if(thread.optBoolean("ready")&&!MobileState.activeTurnId(thread).isEmpty()&&questions!=null)for(int i=0;i<questions.length();i++)rows.add(new Row(chat+":question:"+questions.getJSONObject(i).optString("id"),"question",questions.getJSONObject(i)));
        if(approvals!=null)for(int i=0;i<approvals.length();i++)rows.add(new Row(chat+":approval:"+approvals.getJSONObject(i).optString("id",String.valueOf(i)),"approval",approvals.getJSONObject(i)));
        return rows;
    }
}
