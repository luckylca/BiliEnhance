package io.github.luckylca.bilienhance.data.catalog;

import android.os.*;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.danmaku.DanmakuSources;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public final class DanmakuCombinedLiveDeviceTest {
    @Test public void combinedReadReportsEachSourceAndPreservesAvailableRows()throws Exception{
        assumeTrue("Live audit requires opt-in","true".equals(InstrumentationRegistry.getArguments().getString("enableDanmakuAudit")));
        String episode=InstrumentationRegistry.getArguments().getString("episode","1227087");
        DanmakuSources.Result result=CatalogProviderClient.loadDanmakuSources(
                InstrumentationRegistry.getInstrumentation().getTargetContext(),
                CatalogIdentity.fromSource("animeko","subject","400602"),CatalogIdentity.fromSource("animeko","episode",episode),1560000,new CancellationSignal(),null);
        Bundle status=new Bundle();status.putString("stream","\nepisode="+episode+" total="+result.items.size()+" counts="+result.counts
                +" states="+result.statuses+" incomplete="+result.incomplete+"\n");
        InstrumentationRegistry.getInstrumentation().sendStatus(0,status);
        assertTrue(result.counts.getOrDefault("animeko",0)>0);
        if("true".equals(InstrumentationRegistry.getArguments().getString("requireDandanplay")))assertTrue(result.counts.getOrDefault("dandanplay",0)>0);
    }
}
