package dev.codexlan.remote;

/** UI-thread gate: one preparation at a time, with forward progress under streaming. */
final class RenderGate {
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
