package io.github.luckylca.bilienhance.data.catalog;

import android.os.*;
import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public final class DanmakuSourceSnapshotDeviceTest {
    @Test public void aSnapshotCannotBeReusedUnderAnotherDanmakuSource()throws Exception{
        String token="abcdef0123456789abcdef0123456789";
        CatalogProvider.DanmakuWindowSnapshot snapshot=new CatalogProvider.DanmakuWindowSnapshot(
                CatalogIdentity.fromSource("animeko","episode","123"),0,-1,Collections.singletonList(
                    new ThirdPartyDanmaku("dandan-fixture","",1000,0xffffff,"fixture",ThirdPartyDanmaku.Location.NORMAL)),0,false,"dandanplay","ready");
        synchronized(CatalogProvider.DANMAKU_WINDOWS){CatalogProvider.DANMAKU_WINDOWS.put(token,snapshot);}
        try{
            Bundle args=new Bundle();args.putString("provider","animeko");args.putString("kind","episode");args.putString("remote_key","123");
            args.putString("snapshot_token",token);args.putLong("to_ms",-1);
            assertFalse(new CatalogProvider().fetchDanmakuWindow(args,new CancellationSignal()).getBoolean("ok"));
            args.putString("danmaku_source","dandanplay");
            Bundle valid=new CatalogProvider().fetchDanmakuWindow(args,new CancellationSignal());
            assertTrue(valid.getBoolean("ok"));assertEquals("ready",valid.getString("source_status"));
        }finally{synchronized(CatalogProvider.DANMAKU_WINDOWS){CatalogProvider.DANMAKU_WINDOWS.remove(token);}}
    }
}
