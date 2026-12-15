package io.github.luckylca.bilienhance;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.*;
import java.io.File;
import org.junit.Test;
import static org.junit.Assert.*;

/** A matching episode number is not proof that two works share their danmaku. */
public final class DanmakuIdentityIntegrityDeviceTest {
    @Test public void providerDoesNotBorrowAnotherWorksOrdinal() throws Exception { check(false); }
    @Test public void nativeBridgeDoesNotBorrowAnotherWorksOrdinal() throws Exception { check(true); }

    private void check(boolean nativeBridge) throws Exception {
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        StandardEpisodeMappingStore store=new StandardEpisodeMappingStore(new File(context.getFilesDir(),"catalog-mappings"));
        store.load();
        CatalogIdentity recorded=CatalogIdentity.fromSource("animeko_src_wedm","episode","fixture-danmaku-integrity-recorded");
        CatalogIdentity requested=CatalogIdentity.fromSource("animeko_src_senzhiwu-dongman","episode","fixture-danmaku-integrity-requested");
        CatalogIdentity subject=CatalogIdentity.fromSource("animeko_src_wedm","subject","fixture-work-a");
        store.put(recorded,subject,777.25,CatalogIdentity.fromSource("animeko","episode","1227087"),System.currentTimeMillis());
        try {
            if(nativeBridge) {
                NativeCatalogDanmakuBridge.setApplicationContext(context);
                NativeCatalogPlaybackBridge.PlaybackSelection selection=new NativeCatalogPlaybackBridge.PlaybackSelection(
                    "fixture-danmaku-integrity-route",CatalogIdentity.fromSource(requested.provider,"subject","fixture-work-b"),
                    requested,"Another work",1500000,777.25);
                assertNull("The same ordinal in another work cannot authorize danmaku",NativeCatalogDanmakuBridge.danmakuEpisodeFor(selection));
            } else assertNull("Provider must not reuse a foreign work's ordinal",
                    CatalogProviderClient.lookupStandardEpisode(context,requested,777.25,"",0));
        } finally { store.load(); store.remove(recorded); }
    }
}
