package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.Bundle;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.media.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

/** A real selected DM84 route must not hide a denied segment behind a valid manifest. */
public final class Dm84LineSelectionDeviceTest {
    @Test public void deniedFirstLineIsRejectedAndNextLineCanBeSelected() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (SelectorTestSite bad = new SelectorTestSite(); SelectorTestSite good = new SelectorTestSite()) {
            bad.sourceGroup = good.sourceGroup = "custom"; bad.sourceId = good.sourceId = "dm84";
            bad.hls = good.hls = true; bad.hlsSegmentStatus = 403;
            AnimekoDefaultMediaSources.SourceConfig source = bad.config();
            SourceEpisodeRequest request = SelectorTestSite.request(1);
            AnimekoAutoPlayback.Scan scan = new AnimekoAutoPlayback.Scan(context, Collections.emptyList(),
                    request.subject.identity, request.episode.identity, false, true);
            AnimekoAutoPlayback.Entry entry = new AnimekoAutoPlayback.Entry(source); scan.entries.add(entry);
            try {
                AnimekoWebSelectorAdapter a = new AnimekoWebSelectorAdapter(source);
                AnimekoWebSelectorAdapter b = new AnimekoWebSelectorAdapter(good.config());
                scan.discover(entry, a, a.discoverEpisode(request, "", null, ignored -> { }).get(0), request);
                scan.discover(entry, b, b.discoverEpisode(request, "", null, ignored -> { }).get(0), request);
                List<Bundle> before = scan.snapshot().<Bundle>getParcelableArrayList("sources").get(0).<Bundle>getParcelableArrayList("variants");
                String denied = before.get(0).getString("playback_url"), usable = before.get(1).getString("playback_url");
                scan.finish(entry, "ready", "");
                Bundle selected = scan.resolveNativePlayback(null);
                assertFalse(selected.isEmpty());
                assertEquals("A manifest alone must not qualify the denied line", usable, selected.getString("candidate_id"));
                Bundle failed = scan.snapshot().<Bundle>getParcelableArrayList("sources").get(0).<Bundle>getParcelableArrayList("variants").stream().filter(row -> denied.equals(row.getString("playback_url")))
                        .findFirst().orElseThrow(AssertionError::new);
                assertEquals("failed", failed.getString("resolution_state"));
                assertEquals("media_probe", failed.getString("resolution_stage"));
                assertEquals("HTTP 403", failed.getString("resolution_detail"));
                assertTrue(good.media.get() > 0);
            } finally { scan.close(); }
        }
    }
}
