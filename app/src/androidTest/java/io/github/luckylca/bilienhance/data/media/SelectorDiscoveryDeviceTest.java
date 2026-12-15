package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import org.json.JSONObject;
import org.junit.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

/** Local fixture contracts: discovery never opens player pages; Media3 owns HLS fetching. */
public final class SelectorDiscoveryDeviceTest {
    @Test public void longRunningShowsAreNotTruncatedBeforeTheirSixHundredthEpisode() throws Exception {
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.episodes = 600;
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = new AnimekoWebSelectorAdapter(site.config())
                    .discoverEpisode(SelectorTestSite.request(600), "", null, ignored -> { });
            assertEquals(1, rows.size());
            assertEquals(600, rows.get(0).episode.sort, 0);
            assertEquals(0, site.players.get());
        }
    }
    @Test public void annualPartFallsBackToCombinedTitleAndSelectsSeries77() throws Exception {
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.subjectTitle = "凡人修仙传";
            site.exactSearch = true;
            site.episodes = 124;
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(site.config());
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = adapter.discoverEpisode(
                    annualRequest(), "2023", null, ignored -> { });
            assertEquals(1, rows.size());
            assertEquals(77, rows.get(0).episode.sort, 0);
            assertEquals("凡人修仙传", rows.get(0).subject.name);
            assertTrue("Full part title failed before the separate base query", site.searches.get() >= 2);
            assertEquals(0, site.players.get());
            assertEquals(0, site.media.get());
        }
    }

    @Test public void annualPartDoesNotPlayOldSeasonLocal1When77IsAbsent() throws Exception {
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.subjectTitle = "凡人修仙传";
            site.exactSearch = true;
            site.episodes = 76;
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(site.config());
            assertTrue(adapter.discoverEpisode(annualRequest(), "2023", null, ignored -> { }).isEmpty());
            assertEquals(0, site.players.get());
        }
    }

    private static SourceEpisodeRequest annualRequest() {
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "406306");
        CatalogModels.Subject info = new CatalogModels.Subject(subject, "凡人修仙传 新年番", "",
                "", "", "", "2023-11-25", 2, 48, 0);
        CatalogModels.Episode first = new CatalogModels.Episode(
                CatalogIdentity.fromSource("animeko", "episode", "1202370"), subject,
                0, 77, "星海飞驰1", "", "", "", "", 0);
        CatalogModels.Episode last = new CatalogModels.Episode(
                CatalogIdentity.fromSource("animeko", "episode", "1202417"), subject,
                0, 124, "星海飞驰48", "", "", "", "", 0);
        return new SourceEpisodeRequest(info, first, 1, List.of(first, last),
                Map.of("1202370", 1, "1202417", 48), Set.of("凡人修仙传 第三季"), false);
    }

    @Test public void sourceWideUserAgentIsPreservedForSelectedMedia() throws Exception {
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.userAgent = "FixtureSiteAgent/1";
            site.videoUserAgent = "DifferentVideoDefault/2";
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(site.config());
            AnimekoWebSelectorAdapter.MatchedEpisode episode = adapter.discoverEpisode(
                    SelectorTestSite.request(1), "", null, ignored -> { }).get(0);
            assertEquals("FixtureSiteAgent/1", adapter.resolveMatchedEpisode(episode, null).userAgent);
        }
    }
    @Test public void searchIntervalDoesNotDelayTheFollowingDetailRequest() throws Exception {
        try (SelectorTestSite site = new SelectorTestSite()) {
            site.searchInterval = 3_000;
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(site.config());
            long started = android.os.SystemClock.elapsedRealtime();
            assertEquals(1, adapter.discoverEpisode(SelectorTestSite.request(1), "", null, ignored -> { }).size());
            long elapsed = android.os.SystemClock.elapsedRealtime() - started;
            assertEquals(1, site.searches.get());
            assertEquals(1, site.details.get());
            assertTrue("Search interval was incorrectly applied to detail IO: " + elapsed, elapsed < 2_500);
            long secondSearch = android.os.SystemClock.elapsedRealtime();
            assertEquals(1, adapter.searchSubjects("different-keyword", null).size());
            assertTrue("Separate online searches still need the configured interval",
                    android.os.SystemClock.elapsedRealtime() - secondSearch >= 2_500);
            assertEquals(2, site.searches.get());
        }
    }
    @Test public void discoveryDefersPlayerPageAndCdnUntilSelection() throws Exception {
        try (SelectorTestSite site = new SelectorTestSite()) {
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(site.config());
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = adapter.discoverEpisode(
                    SelectorTestSite.request(1), "", null, ignored -> { });
            assertEquals(1, rows.size());
            assertEquals(1, site.searches.get());
            assertEquals(1, site.details.get());
            assertEquals(0, site.players.get());
            assertEquals(0, site.media.get());
            AnimekoWebSelectorAdapter.ResolvedStream stream = adapter.resolveMatchedEpisode(rows.get(0), null);
            assertNotNull(stream);
            assertEquals("mp4", stream.format);
            assertEquals(1, site.players.get());
            assertEquals("No preflight CDN GET before the actual player", 0, site.media.get());
        }
    }

    @Test public void persistedPagesBypassSearchAndStalePagesRefreshOnline() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        try (SelectorTestSite site = new SelectorTestSite()) {
            AnimekoWebSelectorAdapter first = new AnimekoWebSelectorAdapter(site.config(), context);
            assertEquals(1, first.discoverEpisode(SelectorTestSite.request(1), "", null, ignored -> { }).size());
            AnimekoWebSelectorAdapter reopened = new AnimekoWebSelectorAdapter(site.config(), context);
            assertEquals(1, reopened.discoverEpisode(SelectorTestSite.request(1), "", null, ignored -> { }).size());
            assertEquals("Persistent page hit precedes the short-lived search cache", 0,
                    reopened.sourceDiagnostics().searchCalls);
            site.episodes = 2;
            AnimekoWebSelectorAdapter newEpisode = new AnimekoWebSelectorAdapter(site.config(), context);
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = newEpisode.discoverEpisode(
                    SelectorTestSite.request(2), "", null, ignored -> { });
            assertEquals(1, rows.size());
            assertEquals(2, rows.get(0).episode.sort, 0);
            // The stale episode page must refresh, while its search result may
            // still be fresh. Validate the new episode and second detail fetch.
            assertTrue(site.searches.get() >= 1 && site.searches.get() <= 2);
            assertEquals(2, site.details.get());
            assertEquals(0, site.players.get());
        }
    }

    @Test public void legacyResolutionStillPerformsItsMediaPreflight() throws Exception {
        try (SelectorTestSite site = new SelectorTestSite()) {
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(site.config());
            assertEquals(1, adapter.resolveEpisode(SelectorTestSite.request(1), "", null, ignored -> { }).size());
            assertEquals(1, site.players.get());
            assertEquals("Legacy IJK admission retains its existing preflight", 1, site.media.get());
        }
    }

    @Test public void media3HlsUsesOriginAndHeadersWithoutOpeningProxyPlaylist() throws Exception {
        try (SelectorTestSite site = new SelectorTestSite()) {
            String origin = site.base() + "/index.m3u8";
            String route = AuthorizedMediaProxy.createHlsRoute(site.config().stableKey(), "1", "2",
                    origin, "FixtureAgent", site.base() + "/play", "quality=1080");
            try {
                AuthorizedMediaProxy.RouteMedia media = AuthorizedMediaProxy.playerMedia(route, "m3u8");
                assertEquals(origin, media.url);
                assertEquals("FixtureAgent", media.headers.get("User-Agent"));
                assertEquals("quality=1080", media.headers.get("Cookie"));
                assertEquals(site.base() + "/play", media.headers.get("Referer"));
                assertEquals(0, site.media.get());
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

}
