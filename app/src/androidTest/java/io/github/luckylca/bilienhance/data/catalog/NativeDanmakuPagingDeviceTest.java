package io.github.luckylca.bilienhance.data.catalog;

import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import io.github.luckylca.bilienhance.data.danmaku.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

/** The same paged reader used by the native bridge, without a public-network dependency. */
public final class NativeDanmakuPagingDeviceTest {
    static final String TOKEN="0123456789abcdef0123456789abcdef";
    static List<ThirdPartyDanmaku> rows(int count) {
        List<ThirdPartyDanmaku> rows=new ArrayList<>();
        for(int i=0;i<count;i++)rows.add(new ThirdPartyDanmaku("fixture-"+i,"",i,0xffffff,"row-"+i,ThirdPartyDanmaku.Location.NORMAL));
        return rows;
    }
    static CatalogProviderClient.DanmakuWindowPage page(List<ThirdPartyDanmaku> rows,int offset,boolean truncated,String token) {
        int end=Math.min(rows.size(),offset+150);
        return new CatalogProviderClient.DanmakuWindowPage(rows.subList(offset,end),token,
                end==rows.size()?-1:end,rows.size(),0,truncated);
    }
    @Test public void moreThan600RowsReachTheNativeReaderAndLateTimeline() throws Exception {
        List<ThirdPartyDanmaku> rows=rows(750);AtomicInteger pages=new AtomicInteger();
        DanmakuWindowLoader.Result loaded=CatalogProviderClient.loadAnimekoDanmaku((from,to,token,offset)->{
            pages.incrementAndGet();return page(rows,offset,false,TOKEN);
        },1000,null);
        assertEquals(750,loaded.items.size());assertEquals(5,pages.get());assertFalse(loaded.mayBeIncomplete);
        // Seek close to a late row: it remains schedulable rather than being cut at row600.
        DanmakuTimeline.Batch late=new DanmakuTimeline().poll("fixture|late",Collections.singletonList(loaded.items.get(749)),749,1);
        assertEquals("fixture-749",late.items.get(0).sourceId);
    }
    @Test public void saturatedSourceWindowsAreSplitBeyondThe2000RowResponseLimit() throws Exception {
        List<ThirdPartyDanmaku> all=rows(2500);
        DanmakuWindowLoader.Result loaded=CatalogProviderClient.loadAnimekoDanmaku((from,to,token,offset)->{
            List<ThirdPartyDanmaku> matching=new ArrayList<>();
            for(ThirdPartyDanmaku row:all)if(row.playTimeMillis>=from&&(to<0||row.playTimeMillis<=to))matching.add(row);
            boolean truncated=matching.size()>=2000;
            return page(matching.subList(0,Math.min(2000,matching.size())),offset,truncated,TOKEN);
        },2500,null);
        assertEquals(2500,loaded.items.size());assertFalse(loaded.mayBeIncomplete);assertTrue(loaded.windowsFetched>1);
    }
    @Test public void snapshotChangeFailsInsteadOfMixingPagesFromTwoResponses() throws Exception {
        List<ThirdPartyDanmaku> rows=rows(300);
        try {
            CatalogProviderClient.loadAnimekoDanmaku((f,t,k,o)->page(rows,o,false,o==0?TOKEN:"abcdef0123456789abcdef0123456789"),1000,null);
            fail("Mixed snapshots accepted");
        }catch(IOException expected){assertEquals("danmaku window changed during paging",expected.getMessage());}
    }
    @Test public void emptyNonAdvancingPageCannotCauseAnInfiniteIpcLoop() throws Exception {
        AtomicInteger calls=new AtomicInteger();
        try {
            CatalogProviderClient.loadAnimekoDanmaku((f,t,k,o)->{
                calls.incrementAndGet();return new CatalogProviderClient.DanmakuWindowPage(Collections.emptyList(),TOKEN,0,1,0,false);
            },1000,null);fail();
        }catch(IOException expected){assertEquals(1,calls.get());}
    }
    @Test public void cancellationStopsBeforeTheFirstPage() throws Exception {
        CancellationSignal signal=new CancellationSignal();signal.cancel();AtomicInteger calls=new AtomicInteger();
        try{CatalogProviderClient.loadAnimekoDanmaku((f,t,k,o)->{calls.incrementAndGet();return page(rows(1),0,false,TOKEN);},1000,signal);fail();}
        catch(OperationCanceledException expected){assertEquals(0,calls.get());}
    }
}
