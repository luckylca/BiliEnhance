package io.github.luckylca.bilienhance.data.catalog;

import android.os.Bundle;
import android.os.CancellationSignal;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.danmaku.DanmakuWindowLoader;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public final class DanmakuLiveAuditDeviceTest {
    @Test public void exactEpisodeReturnsReadOnlyPagedSourceData() throws Exception {
        assumeTrue("Live danmaku audit requires opt-in","true".equals(InstrumentationRegistry.getArguments().getString("enableDanmakuAudit")));
        String episode=InstrumentationRegistry.getArguments().getString("episode","1227089");
        DanmakuWindowLoader.Result loaded=CatalogProviderClient.loadAnimekoDanmaku(
                InstrumentationRegistry.getInstrumentation().getTargetContext(),
                CatalogIdentity.fromSource("animeko","episode",episode),1560000,new CancellationSignal());
        Bundle status=new Bundle();status.putString("stream","\nsource=animeko episode="+episode+" count="+loaded.items.size()
                +" windows="+loaded.windowsFetched+" incomplete="+loaded.mayBeIncomplete+" filtered="+loaded.hadFilteredRows
                +" firstMs="+(loaded.items.isEmpty()?-1:loaded.items.get(0).playTimeMillis)
                +" lastMs="+(loaded.items.isEmpty()?-1:loaded.items.get(loaded.items.size()-1).playTimeMillis)+"\n");
        InstrumentationRegistry.getInstrumentation().sendStatus(0,status);
        assertFalse("Known episode returned no rows from the configured source",loaded.items.isEmpty());
    }
}
