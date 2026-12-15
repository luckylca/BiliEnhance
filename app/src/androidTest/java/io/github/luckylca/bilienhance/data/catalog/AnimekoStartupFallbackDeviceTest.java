package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.Bundle;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.media.AnimekoDefaultMediaSources;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class AnimekoStartupFallbackDeviceTest {
    @Test public void failedAutomaticPlaybackExhaustsOnlineRoutesWithoutSelectingBt() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        AnimekoDefaultMediaSources.SourceConfig source =
                AnimekoDefaultMediaSources.loadPinnedBundled(context).sources.stream()
                        .filter(config -> config.isSiteSource())
                        .findFirst().orElseThrow(AssertionError::new);
        AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context,
                Collections.emptyList(), CatalogIdentity.fromSource("animeko", "subject", "315574"),
                CatalogIdentity.fromSource("animeko", "episode", "996731"));
        AnimekoAutoPlayback.Entry entry = new AnimekoAutoPlayback.Entry(source);
        scan.entries.add(entry);
        AnimekoAutoPlayback.Entry bt = new AnimekoAutoPlayback.Entry(
                AnimekoDefaultMediaSources.loadPinnedBundled(context).sources.stream()
                        .filter(config -> "rss".equals(config.factoryId)).findFirst().orElseThrow(AssertionError::new));
        scan.entries.add(bt);
        try {
            String original = "http://127.0.0.1:18765/original";
            String first = "http://127.0.0.1:18765/first";
            String second = "http://127.0.0.1:18765/second";
            publish(scan, entry, original, "web-selector");
            publish(scan, entry, first, "web-selector");
            publish(scan, entry, second, "web-selector");
            publish(scan, entry, "http://127.0.0.1:18765/fourth", "web-selector");
            publish(scan, bt, "http://127.0.0.1:18765/bt", "rss");
            scan.finish(entry, "ready", "");
            scan.finish(bt, "ready", "");
            assertTrue(scan.resolveNativePlayback("unknown", null).isEmpty());
            assertEquals(original, scan.resolveNativePlayback(null).getString("playback_url"));
            assertEquals(first, scan.resolveNativePlayback(original, null).getString("playback_url"));
            assertEquals(second, scan.resolveNativePlayback(first, null).getString("playback_url"));
            String fourth = scan.resolveNativePlayback(second, null).getString("playback_url");
            assertEquals("http://127.0.0.1:18765/fourth", fourth);
            assertTrue(scan.resolveNativePlayback(fourth, null).isEmpty());
        } finally {
            scan.close();
        }
    }

    private static void publish(AnimekoAutoPlayback.Scan scan, AnimekoAutoPlayback.Entry entry,
            String url, String kind) {
        Bundle variant = new Bundle();
        variant.putString("playback_url", url);
        variant.putString("source_kind", kind);
        assertTrue(scan.publish(entry, variant));
    }
}
