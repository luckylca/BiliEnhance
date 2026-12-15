package io.github.luckylca.bilienhance.data.danmaku;

import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;

/** Source failures are isolated; the first source can be rendered before the second finishes. */
public final class DanmakuSources {
    public static final int MAX_ITEMS=20000;
    public interface Fetcher { SourceResult fetch(String source)throws IOException; }
    public static final class SourceResult {
        public final DanmakuWindowLoader.Result data;public final String status;
        public SourceResult(DanmakuWindowLoader.Result data,String status){this.data=data;this.status=status;}
    }
    public static final class Result {
        public final List<ThirdPartyDanmaku> items;
        public final Map<String,String> statuses;
        public final Map<String,Integer> counts;
        public final boolean incomplete;
        private Result(List<ThirdPartyDanmaku> items,Map<String,String> statuses,Map<String,Integer> counts,boolean incomplete){
            this.items=Collections.unmodifiableList(items);this.statuses=Collections.unmodifiableMap(new LinkedHashMap<>(statuses));
            this.counts=Collections.unmodifiableMap(new LinkedHashMap<>(counts));this.incomplete=incomplete;
        }
    }
    private DanmakuSources(){ }
    public static Result load(Fetcher fetcher,Consumer<Result> update)throws IOException{
        Map<String,ThirdPartyDanmaku> unique=new LinkedHashMap<>();Map<String,String> states=new LinkedHashMap<>();
        Map<String,Integer> counts=new LinkedHashMap<>();boolean incomplete=false,received=false;
        for(String source:new String[]{"animeko","dandanplay"}){
            try{
                SourceResult result=fetcher.fetch(source);
                received|="ready".equals(result.status)||"limited".equals(result.status)||"no_match".equals(result.status);
                states.put(source,result.status);
                counts.put(source,result.data.items.size());incomplete|=result.data.mayBeIncomplete||"limited".equals(result.status);
                for(ThirdPartyDanmaku item:result.data.items){
                    String id=source+":"+item.sourceId;
                    if(unique.size()>=MAX_ITEMS&&!unique.containsKey(id)){incomplete=true;continue;}
                    unique.putIfAbsent(id,new ThirdPartyDanmaku(id,"",item.playTimeMillis,item.rgbColor,item.text,item.location));
                }
            }catch(java.io.InterruptedIOException cancelled){throw cancelled;}
            catch(IOException failed){states.put(source,"unavailable");counts.put(source,0);incomplete=true;}
            Result snapshot=snapshot(unique,states,counts,incomplete);
            if(update!=null&&received)update.accept(snapshot);
        }
        if(!received)throw new IOException("all danmaku sources unavailable");
        return snapshot(unique,states,counts,incomplete);
    }
    private static Result snapshot(Map<String,ThirdPartyDanmaku> rows,Map<String,String> states,Map<String,Integer> counts,boolean incomplete){
        List<ThirdPartyDanmaku> sorted=new ArrayList<>(rows.values());sorted.sort(Comparator.comparingLong(item->item.playTimeMillis));
        return new Result(sorted,states,counts,incomplete);
    }
}
