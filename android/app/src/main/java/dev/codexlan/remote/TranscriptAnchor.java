package dev.codexlan.remote;

/** Reading intent survives asynchronous row measurement; geometry alone cannot change it. */
final class TranscriptAnchor {
    boolean following=true;
    long id=Long.MIN_VALUE;
    int position,top;
    void latest(){following=true;id=Long.MIN_VALUE;}
    void read(boolean atBottom,long id,int position,int top){this.following=atBottom;this.id=id;this.position=Math.max(0,position);this.top=top;}
    static int visibleChildIndex(int[] tops,int paddingTop){
        for(int i=0;i<tops.length;i++)if(tops[i]>=paddingTop)return i;
        return 0;
    }
    int resolve(long[] ids){
        if(ids.length==0)return -1;
        if(following)return ids.length-1;
        for(int i=0;i<ids.length;i++)if(ids[i]==id)return i;
        // A trimmed or replaced item stays near its former position, never defaults to history start.
        return Math.min(position,ids.length-1);
    }
}
