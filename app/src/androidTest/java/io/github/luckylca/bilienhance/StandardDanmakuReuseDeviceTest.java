package io.github.luckylca.bilienhance;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.StandardEpisodeMappingStore;

import org.junit.Test;

import java.io.File;

/**
 * The native player's identity gate refuses another source's ordinal without a proven work match.
 * These are data-interface checks, not visible playback evidence.
 */
public final class StandardDanmakuReuseDeviceTest {

    private static final String TAG = "BiliCacheFixTest";

    @Test
    public void anOrdinalFromAnotherSourceDoesNotAuthorizeAnUnmatchedWork() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        NativeCatalogDanmakuBridge.setApplicationContext(context);

        File dir = new File(context.getFilesDir(), "catalog-mappings");
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(dir);
        store.load();

        CatalogIdentity wedm = CatalogIdentity.fromSource("animeko_src_wedm", "episode",
                "devicetest-ordinal-alpha");
        CatalogIdentity senzhiwu = CatalogIdentity.fromSource("animeko_src_senzhiwu-dongman",
                "episode", "devicetest-ordinal-beta");
        CatalogIdentity standard = CatalogIdentity.fromSource("animeko", "episode", "1227099");
        // Only the wedm row exists; the senzhiwu one is deliberately absent.
        store.remove(senzhiwu);
        store.put(wedm, CatalogIdentity.fromSource("animeko_src_wedm", "subject",
                "devicetest-ordinal-subject"), 7d, standard, System.currentTimeMillis());
        store.remove(wedm);
        store.remove(senzhiwu);
        store.put(wedm, CatalogIdentity.fromSource("animeko_src_wedm", "subject",
                "devicetest-ordinal-subject"), 7d, standard, System.currentTimeMillis());

        // A fresh instance stands in for the player's own store, which is built lazily on first use.
        StandardEpisodeMappingStore playerView = new StandardEpisodeMappingStore(dir);
        playerView.load();
        assertEquals(standard, playerView.standardEpisodeAtSort(
                CatalogIdentity.fromSource("animeko_src_wedm", "subject", "devicetest-ordinal-subject"), 7d, "", 0L));
        assertEquals(null, playerView.standardFor(senzhiwu));

        NativeCatalogPlaybackBridge.PlaybackSelection selection =
                new NativeCatalogPlaybackBridge.PlaybackSelection("devicetest-ordinal-route",
                        CatalogIdentity.fromSource("animeko_src_senzhiwu-dongman", "subject",
                                "devicetest-ordinal-subject"),
                        senzhiwu, "葬送的芙莉莲", 1_500_000L, 7d);
        CatalogIdentity resolved = NativeCatalogDanmakuBridge.danmakuEpisodeFor(selection);
        Log.i(TAG, "danmakuOrdinalReuse resolved=" + (resolved == null ? "none" : resolved.key));
        assertEquals("Another source needs its own exact canonical mapping", null, resolved);

        store.remove(wedm);
    }

    @Test
    public void aShiftedOrdinalIsRefusedWhenTheEpisodeDoesNotMatch() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        NativeCatalogDanmakuBridge.setApplicationContext(context);
        File dir = new File(context.getFilesDir(), "catalog-mappings");
        StandardEpisodeMappingStore store = new StandardEpisodeMappingStore(dir);
        store.load();

        CatalogIdentity site = CatalogIdentity.fromSource("animeko_src_senzhiwu-dongman", "episode",
                "devicetest-guard-row");
        CatalogIdentity standard = CatalogIdentity.fromSource("animeko", "episode", "1227098");
        CatalogIdentity siteSubject = CatalogIdentity.fromSource(site.provider, "subject", "devicetest-guard-subject");
        store.put(site, siteSubject, 5d, standard, System.currentTimeMillis(), "第05集", 1_560_000L);

        StandardEpisodeMappingStore playerView = new StandardEpisodeMappingStore(dir);
        playerView.load();
        assertEquals("same episode, same label", standard,
                playerView.standardEpisodeAtSort(siteSubject, 5d, "葬送的芙莉莲 第05集", 1_500_000L));
        assertEquals("a special numbered into the main run must not borrow it", null,
                playerView.standardEpisodeAtSort(siteSubject, 5d, "特别篇 冒险结束", 2_400_000L));
        assertEquals("a label difference alone survives when durations agree", standard,
                playerView.standardEpisodeAtSort(siteSubject, 5d, "第05集", 1_500_000L));

        store.remove(site);
    }
}
