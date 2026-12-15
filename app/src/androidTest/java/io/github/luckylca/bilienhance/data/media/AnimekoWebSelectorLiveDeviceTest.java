package io.github.luckylca.bilienhance.data.media;

import android.app.Application;
import android.content.Context;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import io.github.luckylca.bilienhance.data.catalog.AnimekoMediaSourceCatalog;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

/** Read-only live CSS1 probe routed through the production :catalog process boundary. */
public final class AnimekoWebSelectorLiveDeviceTest {
    private static final String TAG = "BiliCacheFix/Css1Probe";
    private static final String ANIMEKO_SUBJECT_ID = "400602";

    @Test public void searchApiAndDetailOriginRemainDistinct() throws Exception {
        String feed = "{\"mediaSources\":[{\"id\":\"test-selector\","
                + "\"factoryId\":\"web-selector\",\"version\":2,\"arguments\":{"
                + "\"name\":\"Example\",\"searchConfig\":{"
                + "\"searchUrl\":\"https://api.example/search?q={keyword}\","
                + "\"rawBaseUrl\":\"https://site.example\","
                + "\"subjectFormatId\":\"json-path-indexed\","
                + "\"selectorSubjectFormatJsonPathIndexed\":{"
                + "\"selectNames\":\"$.info.rows[*].vod_name\","
                + "\"selectLinks\":\"$.info.rows[*].vod_id\","
                + "\"linkTemplate\":\"/GV{value}/\"}}}}]}";
        AnimekoDefaultMediaSources.SourceConfig source = AnimekoDefaultMediaSources.parseFeed(
                "css1", feed.getBytes(StandardCharsets.UTF_8)).get(0);
        org.json.JSONObject body = new org.json.JSONObject("{\"info\":{\"rows\":["
                + "{\"vod_id\":\"123\",\"vod_name\":\"Example\"}]}}");
        List<AnimekoWebSelectorAdapter.SourceSubject> result =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://api.example/search?q=Example", body);
        assertEquals(1, result.size());
        assertEquals("https://site.example/GV123/", result.get(0).url);

        org.json.JSONObject missingFields = new org.json.JSONObject("{\"info\":{\"rows\":["
                + "{\"vod_id\":\"1\"},{\"vod_id\":\"2\",\"vod_name\":\"Second\"},"
                + "{\"vod_name\":\"Missing link\"},"
                + "{\"vod_id\":\"4\",\"vod_name\":\"Fourth\"}]}}");
        List<AnimekoWebSelectorAdapter.SourceSubject> aligned =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://api.example/search", missingFields);
        assertEquals(2, aligned.size());
        assertEquals("Second", aligned.get(0).name);
        assertEquals("https://site.example/GV2/", aligned.get(0).url);
        assertEquals("Fourth", aligned.get(1).name);
        assertEquals("https://site.example/GV4/", aligned.get(1).url);
    }

    @Test public void mainProcessCannotCreateSelectorWebView() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String catalogProcess = context.getPackageName() + ":catalog";
        assumeFalse("This guard check must run outside the catalog process",
                catalogProcess.equals(Application.getProcessName()));
        try {
            AnimekoSelectorWebViewResolver.requireCatalogProcess(context);
            fail("Selector WebView guard allowed a non-catalog process");
        } catch (IOException expected) {
            assertEquals("selector WebView restricted to catalog process",
                    expected.getMessage());
        }
    }

    @Test public void authorizedWebSelectorsResolveInsideCatalogProcess() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subjectIdentity = CatalogIdentity.fromSource("animeko", "subject",
                ANIMEKO_SUBJECT_ID);
        CatalogModels.Subject subject = CatalogProviderClient.detail(
                context, subjectIdentity, null);
        CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                context, subjectIdentity, 0, null);
        CatalogModels.Episode targetEpisode = null;
        for (CatalogModels.Episode episode : page.items) {
            if (episode.type == 0 && Math.abs(episode.sort - 1.0) < 0.0001) {
                targetEpisode = episode;
                break;
            }
        }
        assertNotNull("Exact Animeko main episode was unavailable", targetEpisode);

        long startedAt = android.os.SystemClock.uptimeMillis();
        CatalogProviderClient.AnimekoWebSelectorProbe probe =
                CatalogProviderClient.probeAnimekoWebSelectors(context, subject.identity,
                        targetEpisode.identity, null);
        long callerElapsedMs = android.os.SystemClock.uptimeMillis() - startedAt;
        Log.i(TAG, "catalogProcessProbe attempted=" + probe.attempted
                + " completed=" + probe.completed + " failed=" + probe.failed
                + " timedOut=" + probe.timedOut + " failureCategories="
                + probe.failureCategories + " streams=" + probe.streams
                + " episodeRows=" + probe.episodeRows + " exactEpisodes="
                + probe.exactEpisodes + " episodeWebViewAttempts="
                + probe.episodeWebViewAttempts + " episodeWebViewRows="
                + probe.episodeWebViewRows + " episodeWebViewErrors="
                + probe.episodeWebViewErrors + " activeElapsedMs="
                + probe.activeElapsedMs + " callerElapsedMs=" + callerElapsedMs);

        assertEquals("The bundled CSS1 snapshot should have 19 web selectors",
                19, probe.attempted);
        assertEquals("Every pinned selector should complete or time out within the batch bound",
                probe.attempted, probe.completed + probe.timedOut);
        int categorizedFailures = 0;
        for (Map.Entry<String, Integer> entry : probe.failureCategories.entrySet()) {
            assertTrue("Unexpected source failure category",
                    io.github.luckylca.bilienhance.data.media.AnimekoSourceFailureCategory
                            .isKnown(entry.getKey()));
            assertTrue("Failure category count must be positive", entry.getValue() > 0);
            categorizedFailures += entry.getValue();
        }
        assertEquals("Every failed or batch-timed-out source needs a safe category",
                probe.failed + probe.timedOut, categorizedFailures);
        assertTrue("The source resolver exceeded its active execution bound",
                probe.activeElapsedMs < 60_000L);
        assumeTrue("External CSS1 sites returned no exact E1 media in this run; "
                + "see catalogProcessProbe counters", probe.streams > 0);
        assertTrue("Resolved streams had no exact episode mapping", probe.exactEpisodes > 0);
        assertTrue("Resolved streams had no episode rows", probe.episodeRows > 0);
    }

    @Test public void bundledCss1SearchReportsWhichSitesReturnResults() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(
                context, AnimekoMediaSourceCatalog.SEARCH_PROVIDER, "葬送的芙莉莲", 0, null);
        java.util.TreeMap<String, Integer> hits = new java.util.TreeMap<>();
        java.util.TreeMap<String, CatalogModels.Subject> representatives = new java.util.TreeMap<>();
        for (CatalogModels.Subject subject : page.items) {
            String sourceId = subject.identity.provider.startsWith("animeko_src_")
                    ? subject.identity.provider.substring("animeko_src_".length()) : "unknown";
            String key = sourceId + ":" + subject.platform;
            hits.put(key, hits.getOrDefault(key, 0) + 1);
            representatives.putIfAbsent(sourceId, subject);
        }
        Log.i(TAG, "sourceSearchResults query=known-catalog-title rows=" + page.items.size()
                + " sitesWithResults=" + hits.size() + " partial=" + !page.totalKnown
                + " sites=" + hits);
        for (Map.Entry<String, CatalogModels.Subject> entry : representatives.entrySet()) {
            String sourceId = entry.getKey();
            CatalogModels.Subject sourceResult = entry.getValue();
            String stage = "detail";
            boolean detailRead = false;
            boolean coverAvailable = false;
            int synopsisChars = 0;
            int episodeCount = -1;
            try {
                CatalogModels.Subject detail = CatalogProviderClient.detail(context,
                        sourceResult.identity, "葬送的芙莉莲", null);
                detailRead = true;
                coverAvailable = detail.coverUrl != null && !detail.coverUrl.isEmpty();
                synopsisChars = detail.summary == null ? 0 : detail.summary.length();
                stage = "episodes";
                CatalogModels.Page<CatalogModels.Episode> episodes =
                        CatalogProviderClient.episodes(context, detail.identity,
                                0, "葬送的芙莉莲", null);
                episodeCount = episodes.items.size();
                CatalogModels.Episode first = null;
                for (CatalogModels.Episode episode : episodes.items) {
                    if (episode.type == 0 && Math.abs(episode.sort - 1.0) < 0.0001) {
                        first = episode;
                        break;
                    }
                }
                if (first == null) {
                    Log.i(TAG, "sourceFlow source=" + sourceId + " detail=true episodes="
                            + episodes.items.size() + " exactE1=false playback=false"
                            + " cover=" + (detail.coverUrl != null
                                && !detail.coverUrl.isEmpty())
                            + " synopsisChars=" + (detail.summary == null
                                ? 0 : detail.summary.length()));
                    continue;
                }
                stage = "resolve_playback";
                CatalogProviderClient.ResolvedPlayback playback =
                        CatalogProviderClient.resolveAnimekoSourceNativePlayback(context,
                                detail.identity, first.identity, "葬送的芙莉莲", null);
                String sourceKind = playback.variants.isEmpty() ? "unknown"
                        : playback.variants.get(0).sourceKind;
                Log.i(TAG, "sourceFlow source=" + sourceId + " detail=true episodes="
                        + episodes.items.size() + " exactE1=true playbackRoute=true format="
                        + playback.format + " sourceKind=" + sourceKind
                        + " cover=" + coverAvailable
                        + " synopsisChars=" + synopsisChars);
            } catch (Exception error) {
                Log.i(TAG, "sourceFlow source=" + sourceId + " failed="
                        + safeSourcePlaybackFailure(error) + " stage=" + stage
                        + " detail=" + detailRead + " episodes=" + episodeCount
                        + " cover=" + coverAvailable + " synopsisChars=" + synopsisChars);
            }
        }
    }

    @Test public void sourceDetailProvidesCoverSynopsisAndSelectableEpisodes() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String query = "海贼王";
        CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(
                context, AnimekoMediaSourceCatalog.SEARCH_PROVIDER, query, 0, null);
        CatalogModels.Subject selected = null;
        for (CatalogModels.Subject row : page.items) {
            if ("叽哔动漫".equals(row.platform)) {
                selected = row;
                break;
            }
        }
        assertNotNull("叽哔动漫 did not return the requested source result", selected);

        CatalogModels.Subject detail = CatalogProviderClient.detail(context,
                selected.identity, query, null);
        CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                context, detail.identity, 0, query, null);
        boolean loopbackCover =
                io.github.luckylca.bilienhance.data.comments.AniListAvatarProxy
                        .isLoopbackUrl(detail.coverUrl);
        Log.i(TAG, "sourceDetail source=jibi-dongman remoteKey="
                + selected.identity.remoteKey + " cover=" + loopbackCover
                + " synopsisChars=" + detail.summary.length()
                + " episodeCount=" + episodes.items.size()
                + " firstEpisodeSelected=" + (!episodes.items.isEmpty()));
        assertTrue("Source detail did not return a proxied cover", loopbackCover);
        assertTrue("Source detail did not return a synopsis", detail.summary.length() >= 8);
        assertTrue("Source detail did not return selectable episodes",
                !episodes.items.isEmpty());
        CatalogModels.Episode firstMainEpisode = null;
        for (CatalogModels.Episode episode : episodes.items) {
            assertEquals(detail.identity, episode.subjectIdentity);
            assertEquals(detail.identity.provider, episode.identity.provider);
            if (firstMainEpisode == null && episode.type == 0
                    && Math.abs(episode.sort - 1.0) < 0.0001) firstMainEpisode = episode;
        }
        if (firstMainEpisode != null) {
            try {
                CatalogProviderClient.ResolvedPlayback playback =
                        CatalogProviderClient.resolveAnimekoSourceNativePlayback(context,
                                detail.identity, firstMainEpisode.identity, query, null);
                Log.i(TAG, "sourcePlaybackResolution source=jibi-dongman resolved=true"
                        + " format=" + playback.format + " durationKnown="
                        + (playback.durationMs > 0));
            } catch (Exception error) {
                Log.i(TAG, "sourcePlaybackResolution source=jibi-dongman resolved=false"
                        + " error=" + error.getClass().getSimpleName());
            }
        }
    }

    /**
     * Decisive, UI-free playback regression: a third-party source episode must resolve to an
     * opaque loopback route that really returns an HLS manifest and media bytes.
     *
     * <p>This is the check that would have caught the escaped-path bug: the route resolved, the
     * player opened it, and every manifest fetch answered 404, so the official player buffered
     * forever with zero bytes moved while the logs still said "resolved".
     */
    @Test public void sourceEpisodeResolvesToReadableNativeMediaRoute() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String query = "海贼王";
        CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(
                context, AnimekoMediaSourceCatalog.SEARCH_PROVIDER, query, 0, null);
        assertTrue("Third-party source search returned no rows", !page.items.isEmpty());

        String lastFailure = "no source row produced an exact episode";
        int attempted = 0;
        for (CatalogModels.Subject row : page.items) {
            if (attempted >= 5) break;
            attempted++;
            CatalogModels.Episode first;
            CatalogModels.Subject detail;
            try {
                detail = CatalogProviderClient.detail(context, row.identity, query, null);
                CatalogModels.Page<CatalogModels.Episode> episodes =
                        CatalogProviderClient.episodes(context, detail.identity, 0, query, null);
                first = null;
                for (CatalogModels.Episode episode : episodes.items) {
                    if (episode.type == 0 && Math.abs(episode.sort - 1.0) < 0.0001) {
                        first = episode;
                        break;
                    }
                }
            } catch (Exception unavailable) {
                lastFailure = "detail_or_episodes:" + unavailable.getClass().getSimpleName();
                continue;
            }
            if (first == null) {
                lastFailure = "no_exact_first_episode";
                Log.i(TAG, "sourcePlaybackAttempt source=" + row.platform
                        + " outcome=" + lastFailure);
                continue;
            }
            CatalogProviderClient.ResolvedPlayback playback;
            try {
                playback = CatalogProviderClient.resolveAnimekoSourceNativePlayback(
                        context, detail.identity, first.identity, query, null);
            } catch (Exception unavailable) {
                lastFailure = "resolve:" + (unavailable.getMessage() == null
                        ? unavailable.getClass().getSimpleName() : unavailable.getMessage());
                Log.i(TAG, "sourcePlaybackAttempt source=" + row.platform
                        + " outcome=" + lastFailure);
                continue;
            }
            URL playbackUrl = new URL(playback.playbackUrl);
            assertEquals("Native media route escaped the catalog loopback proxy",
                    "127.0.0.1", playbackUrl.getHost());
            if ("m3u8".equals(playback.format)) {
                byte[] manifest = readLocal(playbackUrl, null);
                String text = new String(manifest, StandardCharsets.UTF_8).trim();
                assertTrue("Resolved HLS route did not return a manifest",
                        text.startsWith("#EXTM3U"));
                String segmentPath = null;
                for (String line : text.split("\\r?\\n")) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                    segmentPath = trimmed;
                    break;
                }
                assertNotNull("Resolved HLS manifest had no media segment", segmentPath);
                byte[] segment = readLocal(new URL(playbackUrl, segmentPath), null);
                assertTrue("Resolved HLS segment returned no bytes", segment.length > 0);
                Log.i(TAG, "sourcePlaybackBytes source=" + row.platform + " format=m3u8"
                        + " manifestBytes=" + manifest.length + " segmentBytes="
                        + segment.length + " durationKnown=" + (playback.durationMs > 0));
                return;
            }
            if ("mp4".equals(playback.format)) {
                byte[] head = readLocal(playbackUrl, "bytes=0-4095");
                assertTrue("Resolved MP4 route returned no bytes", head.length > 0);
                Log.i(TAG, "sourcePlaybackBytes source=" + row.platform + " format=mp4"
                        + " bytes=" + head.length + " durationKnown=" + (playback.durationMs > 0));
                return;
            }
            lastFailure = "unsupported_format:" + playback.format;
        }
        fail("No third-party source produced a readable native media route: " + lastFailure);
    }

    /**
     * Reads the first media segment of one resolved source route and reports what the platform
     * itself can parse from it. A player that keeps buffering while the proxy delivers bytes is
     * usually being handed a segment the local decoder cannot use; the track list separates that
     * from a transport or playlist problem. Codec metadata only, never media bytes.
     */
    @Test public void sourceEpisodeFirstSegmentReportsPlatformReadableTracks() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String query = "海贼王";
        CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(
                context, AnimekoMediaSourceCatalog.SEARCH_PROVIDER, query, 0, null);
        assumeFalse("Third-party source search returned no rows", page.items.isEmpty());

        CatalogModels.Subject chosen = null;
        for (CatalogModels.Subject row : page.items) {
            if (row.platform != null && row.platform.contains("森之屋")) {
                chosen = row;
                break;
            }
        }
        assumeTrue("No 森之屋动漫 row was returned for this query", chosen != null);

        CatalogModels.Subject detail =
                CatalogProviderClient.detail(context, chosen.identity, query, null);
        CatalogModels.Page<CatalogModels.Episode> episodes =
                CatalogProviderClient.episodes(context, detail.identity, 0, query, null);
        CatalogModels.Episode first = null;
        for (CatalogModels.Episode episode : episodes.items) {
            if (episode.type == 0 && Math.abs(episode.sort - 1.0) < 0.0001) {
                first = episode;
                break;
            }
        }
        assumeTrue("No exact first episode was returned", first != null);

        CatalogProviderClient.ResolvedPlayback playback =
                CatalogProviderClient.resolveAnimekoSourceNativePlayback(
                        context, detail.identity, first.identity, query, null);
        assumeTrue("The chosen source did not resolve to HLS", "m3u8".equals(playback.format));

        URL playbackUrl = new URL(playback.playbackUrl);
        assertEquals("Native media route escaped the catalog loopback proxy",
                "127.0.0.1", playbackUrl.getHost());
        String text = new String(readLocal(playbackUrl, null), StandardCharsets.UTF_8).trim();
        String segmentPath = null;
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            segmentPath = trimmed;
            break;
        }
        assertNotNull("Resolved HLS manifest had no media segment", segmentPath);
        byte[] segment = readLocal(new URL(playbackUrl, segmentPath), null);
        assertTrue("Resolved HLS segment returned no bytes", segment.length > 0);

        File probe = new File(context.getCacheDir(), "bcf-segment-probe.bin");
        try (FileOutputStream output = new FileOutputStream(probe)) {
            output.write(segment);
        }
        String video = "none";
        String audio = "none";
        int trackCount = 0;
        int firstSampleBytes = -1;
        android.media.MediaExtractor extractor = new android.media.MediaExtractor();
        try {
            extractor.setDataSource(probe.getAbsolutePath());
            trackCount = extractor.getTrackCount();
            for (int index = 0; index < trackCount; index++) {
                android.media.MediaFormat format = extractor.getTrackFormat(index);
                String mime = format.getString(android.media.MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/")) {
                    video = mime;
                    extractor.selectTrack(index);
                    java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(512 * 1024);
                    firstSampleBytes = extractor.readSampleData(buffer, 0);
                } else if (mime.startsWith("audio/")) {
                    audio = mime;
                }
            }
        } finally {
            extractor.release();
            // The probe file only exists to hand bytes to the platform parser.
            //noinspection ResultOfMethodCallIgnored
            probe.delete();
        }
        Log.i(TAG, "sourceSegmentTracks source=" + chosen.platform + " bytes=" + segment.length
                + " trackCount=" + trackCount + " video=" + video + " audio=" + audio
                + " firstVideoSampleBytes=" + firstSampleBytes
                + " durationKnown=" + (playback.durationMs > 0));
        assertTrue("The resolved segment exposed no track the platform can parse",
                trackCount > 0);
    }

    /**
     * Every HLS route the provider is willing to hand to the official player must start with real
     * media. The provider enforces that with a first-segment container gate; this test reads the
     * bytes over the loopback proxy exactly as the player would and re-checks the invariant from
     * outside the :catalog process.
     */
    @Test public void sourceRoutesNeverResolveToUndecodableFirstSegment() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String query = "海贼王";
        CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(
                context, AnimekoMediaSourceCatalog.SEARCH_PROVIDER, query, 0, null);
        assertTrue("Third-party source search returned no rows", !page.items.isEmpty());

        int resolved = 0;
        int unavailable = 0;
        int attempted = 0;
        for (CatalogModels.Subject row : page.items) {
            if (attempted >= 8) break;
            attempted++;
            CatalogModels.Subject detail;
            CatalogModels.Episode first = null;
            try {
                detail = CatalogProviderClient.detail(context, row.identity, query, null);
                CatalogModels.Page<CatalogModels.Episode> episodes =
                        CatalogProviderClient.episodes(context, detail.identity, 0, query, null);
                for (CatalogModels.Episode episode : episodes.items) {
                    if (episode.type == 0 && Math.abs(episode.sort - 1.0) < 0.0001) {
                        first = episode;
                        break;
                    }
                }
            } catch (Exception failure) {
                unavailable++;
                continue;
            }
            if (first == null) {
                unavailable++;
                continue;
            }
            CatalogProviderClient.ResolvedPlayback playback;
            try {
                playback = CatalogProviderClient.resolveAnimekoSourceNativePlayback(
                        context, detail.identity, first.identity, query, null);
            } catch (Exception rejected) {
                unavailable++;
                Log.i(TAG, "sourceFirstSegment source=" + row.platform
                        + " outcome=rejected:" + rejected.getClass().getSimpleName());
                continue;
            }
            resolved++;
            if (!"m3u8".equals(playback.format)) {
                Log.i(TAG, "sourceFirstSegment source=" + row.platform
                        + " format=" + playback.format + " container=progressive");
                continue;
            }
            String container = firstLoopbackSegmentContainer(new URL(playback.playbackUrl), 0);
            Log.i(TAG, "sourceFirstSegment source=" + row.platform
                    + " format=m3u8 container=" + container);
            assertTrue("HLS route resolved with an undecodable first segment: " + container
                            + " (source " + row.platform + ")",
                    "mpegts".equals(container) || "mp4".equals(container)
                            || "webm".equals(container));
        }
        Log.i(TAG, "sourceFirstSegmentSummary resolved=" + resolved
                + " unavailable=" + unavailable);
    }

    /** Follow a loopback playlist to its first media segment and classify that segment's bytes. */
    private static String firstLoopbackSegmentContainer(URL playlistUrl, int depth)
            throws IOException {
        if (depth > 2) return "none";
        String text = new String(readLocal(playlistUrl, null), StandardCharsets.UTF_8);
        String first = null;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            first = line;
            break;
        }
        if (first == null) return "none";
        URL child = new URL(playlistUrl, first);
        byte[] head = readLocal(child, "bytes=0-1023");
        if (head.length == 0) return "none";
        if (head[0] == 0x47) return "mpegts";
        if (head.length > 12 && head[4] == 'f' && head[5] == 't' && head[6] == 'y'
                && head[7] == 'p') return "mp4";
        if (head.length > 4 && (head[0] & 0xFF) == 0x1A && (head[1] & 0xFF) == 0x45
                && (head[2] & 0xFF) == 0xDF && (head[3] & 0xFF) == 0xA3) return "webm";
        if (head[0] == '#' || head[0] == '<')
            return firstLoopbackSegmentContainer(child, depth + 1);
        return "unknown";
    }

    private static byte[] readLocal(URL url, String range) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(8_000);
            connection.setReadTimeout(20_000);
            connection.setInstanceFollowRedirects(false);
            if (range != null) connection.setRequestProperty("Range", range);
            int status = connection.getResponseCode();
            assertTrue("Loopback proxy answered HTTP " + status,
                    status == HttpURLConnection.HTTP_OK
                            || status == HttpURLConnection.HTTP_PARTIAL);
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                    if (output.size() > 4 * 1024 * 1024) break;
                }
                return output.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    @Test public void bundledCss1SearchAvailabilityBySource() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        byte[] feed;
        try (InputStream input = context.getAssets().open("animeko-default-sources/css1.json");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > 4 * 1024 * 1024)
                    throw new IOException("pinned CSS1 asset exceeds expected size");
                output.write(buffer, 0, count);
            }
            feed = output.toByteArray();
        }
        List<AnimekoDefaultMediaSources.SourceConfig> sources =
                AnimekoDefaultMediaSources.parseFeed("css1", feed);
        ArrayList<AnimekoDefaultMediaSources.SourceConfig> runnable = new ArrayList<>();
        for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
            if ("web-selector".equals(source.factoryId) || "json-api".equals(source.factoryId))
                runnable.add(source);
        }
        assertEquals("The pinned CSS1 snapshot should contain 22 executable sources",
                22, runnable.size());

        ExecutorService workers = Executors.newFixedThreadPool(5);
        CompletionService<String> completed = new ExecutorCompletionService<>(workers);
        try {
            for (AnimekoDefaultMediaSources.SourceConfig source : runnable) {
                completed.submit(() -> {
                    long startedAt = android.os.SystemClock.uptimeMillis();
                    try {
                        CatalogModels.Page<CatalogModels.Subject> page =
                                CatalogProviderClient.search(context,
                                        AnimekoMediaSourceCatalog.providerId(source),
                                        "葬送的芙莉莲", 0, null);
                        return "siteSearch source=" + source.id + " name=" + source.name
                                + " status=responded rows=" + page.items.size()
                                + " elapsedMs="
                                + (android.os.SystemClock.uptimeMillis() - startedAt);
                    } catch (Exception error) {
                        return "siteSearch source=" + source.id + " name=" + source.name
                                + " status=error error=" + sanitizedFailureType(error)
                                + " stage=search elapsedMs="
                                + (android.os.SystemClock.uptimeMillis() - startedAt);
                    }
                });
            }
            int received = 0;
            ArrayList<String> results = new ArrayList<>();
            long deadline = android.os.SystemClock.elapsedRealtime() + 90_000L;
            while (received < runnable.size()) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                Future<String> future = completed.poll(remaining, TimeUnit.MILLISECONDS);
                if (future == null) break;
                received++;
                try {
                    results.add(future.get());
                } catch (Exception error) {
                    results.add("siteSearch status=worker_error error="
                            + error.getClass().getSimpleName());
                }
            }
            Log.i(TAG, "siteSearchSummary results=" + results
                    + " submitted=" + runnable.size()
                    + " completed=" + received + " timedOut="
                    + (runnable.size() - received));
            assertTrue("At least one per-source query should complete", received > 0);
        } finally {
            workers.shutdownNow();
            workers.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test public void bundledCss1SearchAlternateTitlesForZeroResultSites() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        byte[] feed;
        try (InputStream input = context.getAssets().open("animeko-default-sources/css1.json");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > 4 * 1024 * 1024)
                    throw new IOException("pinned CSS1 asset exceeds expected size");
                output.write(buffer, 0, count);
            }
            feed = output.toByteArray();
        }
        List<AnimekoDefaultMediaSources.SourceConfig> sources =
                AnimekoDefaultMediaSources.parseFeed("css1", feed);
        String[] zeroResultSourceIds = {
                "girigiri-ai-dongman", "xifan-dongman", "dida-yingshi", "jibi-dongman",
                "senzhiwu-dongman", "haixing-dongman", "dilidili", "fanqie-dongman",
                "hanime1-1080p", "hanime1-720p", "wedm", "yinghua-dongman",
                "rebo-zhijia"
        };
        String[][] queries = {
                {"cn-short", "芙莉莲"},
                {"english", "Frieren"},
                {"japanese", "葬送のフリーレン"}
        };
        ExecutorService workers = Executors.newFixedThreadPool(5);
        CompletionService<String> completed = new ExecutorCompletionService<>(workers);
        int submitted = 0;
        try {
            for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
                boolean selected = false;
                for (String sourceId : zeroResultSourceIds)
                    if (sourceId.equals(source.id)) selected = true;
                if (!selected) continue;
                for (String[] query : queries) {
                    String queryKey = query[0];
                    String queryText = query[1];
                    completed.submit(() -> {
                        long startedAt = android.os.SystemClock.uptimeMillis();
                        try {
                            CatalogModels.Page<CatalogModels.Subject> page =
                                    CatalogProviderClient.search(context,
                                            AnimekoMediaSourceCatalog.providerId(source),
                                            queryText, 0, null);
                            return "alternateTitleSearch source=" + source.id + " name="
                                    + source.name + " query=" + queryKey + " status=responded"
                                    + " rows=" + page.items.size()
                                    + " elapsedMs="
                                    + (android.os.SystemClock.uptimeMillis() - startedAt);
                        } catch (Exception error) {
                            return "alternateTitleSearch source=" + source.id + " name="
                                    + source.name + " query=" + queryKey + " status=error"
                                    + " error=" + sanitizedFailureType(error) + " elapsedMs="
                                    + (android.os.SystemClock.uptimeMillis() - startedAt);
                        }
                    });
                    submitted++;
                }
            }
            int received = 0;
            long deadline = android.os.SystemClock.elapsedRealtime() + 120_000L;
            while (received < submitted) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                Future<String> future = completed.poll(remaining, TimeUnit.MILLISECONDS);
                if (future == null) break;
                received++;
                try {
                    Log.i(TAG, future.get());
                } catch (Exception error) {
                    Log.i(TAG, "alternateTitleSearch status=worker_error error="
                            + error.getClass().getSimpleName());
                }
            }
            Log.i(TAG, "alternateTitleSearchSummary submitted=" + submitted
                    + " completed=" + received + " timedOut=" + (submitted - received));
            assertEquals("Every previous zero-result site should get all title variants",
                    zeroResultSourceIds.length * queries.length, submitted);
            assertEquals("Every alternate-title query should complete", submitted, received);
            assertTrue("At least one alternate-title query should complete", received > 0);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test public void bundledCss1SearchCommonTitleAcrossSources() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        byte[] feed;
        try (InputStream input = context.getAssets().open("animeko-default-sources/css1.json");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > 4 * 1024 * 1024)
                    throw new IOException("pinned CSS1 asset exceeds expected size");
                output.write(buffer, 0, count);
            }
            feed = output.toByteArray();
        }
        List<AnimekoDefaultMediaSources.SourceConfig> sources =
                AnimekoDefaultMediaSources.parseFeed("css1", feed);
        ArrayList<AnimekoDefaultMediaSources.SourceConfig> runnable = new ArrayList<>();
        for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
            if ("web-selector".equals(source.factoryId) || "json-api".equals(source.factoryId))
                runnable.add(source);
        }
        ExecutorService workers = Executors.newFixedThreadPool(5);
        CompletionService<String> completed = new ExecutorCompletionService<>(workers);
        try {
            for (AnimekoDefaultMediaSources.SourceConfig source : runnable) {
                completed.submit(() -> {
                    long startedAt = android.os.SystemClock.uptimeMillis();
                    try {
                        CatalogModels.Page<CatalogModels.Subject> page =
                                CatalogProviderClient.search(context,
                                        AnimekoMediaSourceCatalog.providerId(source),
                                        "海贼王", 0, null);
                        return "commonTitleSearch source=" + source.id + " name="
                                + source.name + " status=responded rows=" + page.items.size()
                                + " elapsedMs="
                                + (android.os.SystemClock.uptimeMillis() - startedAt);
                    } catch (Exception error) {
                        return "commonTitleSearch source=" + source.id + " name="
                                + source.name + " status=error error="
                                + sanitizedFailureType(error) + " elapsedMs="
                                + (android.os.SystemClock.uptimeMillis() - startedAt);
                    }
                });
            }
            int received = 0;
            long deadline = android.os.SystemClock.elapsedRealtime() + 90_000L;
            while (received < runnable.size()) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                Future<String> future = completed.poll(remaining, TimeUnit.MILLISECONDS);
                if (future == null) break;
                received++;
                try {
                    Log.i(TAG, future.get());
                } catch (Exception error) {
                    Log.i(TAG, "commonTitleSearch status=worker_error error="
                            + error.getClass().getSimpleName());
                }
            }
            Log.i(TAG, "commonTitleSearchSummary submitted=" + runnable.size()
                    + " completed=" + received + " timedOut="
                    + (runnable.size() - received));
            assertEquals("All pinned CSS1 source searches should complete",
                    runnable.size(), received);
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * Read the cover route states left behind by the live official-search UI.
     *
     * <p>The states live in the still-running {@code :catalog} process, so this reports what the
     * real Bilibili image loader did with the opaque loopback cover URLs: {@code SERVED} means the
     * bytes were actually delivered, {@code PENDING} means nothing ever requested the route.
     */
    @Test public void liveSearchCoverRoutesReportWhatTheNativeLoaderDid() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        java.util.TreeMap<String, Integer> byState = new java.util.TreeMap<>();
        int total = 0;
        for (String line : CatalogProviderClient.coverDiagnostics(context)) {
            Log.i(TAG, "coverRoute " + line);
            total++;
            int at = line.indexOf("state=");
            if (at < 0) continue;
            int end = line.indexOf(' ', at);
            String state = end < 0 ? line.substring(at + 6) : line.substring(at + 6, end);
            byState.merge(state, 1, Integer::sum);
        }
        Log.i(TAG, "coverRouteSummary total=" + total + " byState=" + byState);
    }

    /**
     * The aggregate third-party search must be able to serve a second page.
     *
     * <p>A slow batch is partial almost every time (the sources are given a 22 s deadline and the
     * module itself keeps other searches in flight), and a partial batch used to report
     * {@code hasMore=false} regardless of how many rows it had collected, so the native third-party
     * tab could never page past its first hundred rows. The total may legitimately stay unknown for
     * a partial batch; whether more rows are in hand is a different question.
     */
    @Test public void aggregateSourceSearchCanPageBeyondTheFirstPage() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogModels.Page<CatalogModels.Subject> first = CatalogProviderClient.search(context,
                AnimekoMediaSourceCatalog.SEARCH_PROVIDER, "海贼王", 0, null);
        int firstRows = first.items.size();
        java.util.HashSet<String> firstKeys = new java.util.HashSet<>();
        for (CatalogModels.Subject item : first.items) firstKeys.add(item.identity.key);
        Log.i(TAG, "sourcePaging firstRows=" + firstRows + " hasMore=" + first.hasMore
                + " totalKnown=" + first.totalKnown + " nextOffset=" + first.nextOffset());
        if (!first.hasMore) {
            Log.i(TAG, "sourcePaging secondPage=notOffered firstRows=" + firstRows);
            org.junit.Assume.assumeTrue("not enough source results to exercise a second page", false);
        }
        CatalogModels.Page<CatalogModels.Subject> second = CatalogProviderClient.search(context,
                AnimekoMediaSourceCatalog.SEARCH_PROVIDER, "海贼王", first.nextOffset(), null);
        int shared = 0;
        for (CatalogModels.Subject item : second.items)
            if (firstKeys.contains(item.identity.key)) shared++;
        Log.i(TAG, "sourcePaging secondPage=offered offset=" + first.nextOffset()
                + " secondRows=" + second.items.size() + " sharedWithFirst=" + shared
                + " hasMore=" + second.hasMore);
        assertTrue("a second page must contain rows", second.items.size() > 0);
        assertTrue("a second page must not repeat the first page",
                shared < second.items.size());
        CatalogModels.Page<CatalogModels.Subject> repeated = CatalogProviderClient.search(context,
                AnimekoMediaSourceCatalog.SEARCH_PROVIDER, "海贼王", first.nextOffset(), null);
        assertEquals("repeated page must use the same result snapshot", second.items.size(),
                repeated.items.size());
        for (int i = 0; i < second.items.size(); i++)
            assertEquals(second.items.get(i).identity, repeated.items.get(i).identity);
    }

    /**
     * Episode classification health per source. The module has to decide, for every episode row,
     * whether it is a main episode or an extra, and it then requires a main episode numbered 1 to
     * exist before it can offer a default. A misclassification therefore shows up as a detail page
     * whose episode list has no usable first episode.
     *
     * <p>Only counts are logged; episode titles stay in the test process.
     */
    @Test public void pinnedSourcesReportEpisodeClassificationHealth() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        byte[] feed;
        try (InputStream input = context.getAssets().open("animeko-default-sources/css1.json");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > 4 * 1024 * 1024)
                    throw new IOException("pinned CSS1 asset exceeds expected size");
                output.write(buffer, 0, count);
            }
            feed = output.toByteArray();
        }
        List<AnimekoDefaultMediaSources.SourceConfig> sources =
                AnimekoDefaultMediaSources.parseFeed("css1", feed);
        ArrayList<AnimekoDefaultMediaSources.SourceConfig> runnable = new ArrayList<>();
        for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
            if ("web-selector".equals(source.factoryId) || "json-api".equals(source.factoryId))
                runnable.add(source);
        }
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CompletionService<String> completed = new ExecutorCompletionService<>(workers);
        try {
            for (AnimekoDefaultMediaSources.SourceConfig source : runnable) {
                completed.submit(() -> episodeTypesOne(context, source));
            }
            int received = 0;
            long deadline = android.os.SystemClock.elapsedRealtime() + 600_000L;
            while (received < runnable.size()) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                Future<String> future = completed.poll(remaining, TimeUnit.MILLISECONDS);
                if (future == null) break;
                received++;
                try {
                    Log.i(TAG, future.get());
                } catch (Exception error) {
                    Log.i(TAG, "episodeTypeCensus status=worker_error error="
                            + error.getClass().getSimpleName());
                }
            }
            Log.i(TAG, "episodeTypeCensusSummary submitted=" + runnable.size()
                    + " completed=" + received + " timedOut=" + (runnable.size() - received));
        } finally {
            workers.shutdownNow();
        }
    }

    private static String episodeTypesOne(Context context,
                                          AnimekoDefaultMediaSources.SourceConfig source) {
        String head = "episodeTypeCensus source=" + source.id;
        try {
            CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(context,
                    AnimekoMediaSourceCatalog.providerId(source), "海贼王", 0, null);
            if (page.items.isEmpty()) return head + " outcome=no_rows";
            CatalogModels.Subject detail = CatalogProviderClient.detail(context, page.items.get(0)
                    .identity, "海贼王", null);
            CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                    context, detail.identity, 0, "海贼王", null);
            int type0 = 0, type1 = 0, type2plus = 0, hasSort1 = 0, zeroSort = 0;
            java.util.HashMap<String, Integer> sortGroups = new java.util.HashMap<>();
            // A title that the module calls a special only because it contains the letters "sp"
            // somewhere inside a longer word - the shape that turns a main episode into an extra.
            int spSubstringOnly = 0;
            for (CatalogModels.Episode episode : episodes.items) {
                if (episode.type == 0) type0++;
                else if (episode.type == 1) type1++;
                else type2plus++;
                if (Math.abs(episode.sort - 1.0) < 0.0001) hasSort1++;
                if (episode.sort == 0.0) zeroSort++;
                if (spSubstringOnly(episode.title)) spSubstringOnly++;
                // The same episode arriving from a second play line must not be listed twice.
                sortGroups.merge(episode.type + "@" + episode.sort, 1, Integer::sum);
            }
            StringBuilder sorts = new StringBuilder();
            for (int index = 0; index < episodes.items.size() && index < 8; index++) {
                if (sorts.length() > 0) sorts.append(',');
                sorts.append(episodes.items.get(index).type).append(':')
                        .append(episodes.items.get(index).sort);
            }
            int duplicateGroups = 0, duplicateRows = 0;
            for (Integer count : sortGroups.values()) {
                if (count > 1) { duplicateGroups++; duplicateRows += count - 1; }
            }
            return head + " outcome=rows rows=" + episodes.items.size()
                    + " type0=" + type0 + " type1=" + type1 + " type2plus=" + type2plus
                    + " sort1=" + hasSort1 + " sort0=" + zeroSort
                    + " spSubstringOnly=" + spSubstringOnly
                    + " duplicateSortGroups=" + duplicateGroups
                    + " duplicateRows=" + duplicateRows + " firstSorts=" + sorts;
        } catch (Throwable error) {
            return head + " outcome=failed error=" + sanitizedFailureType(error);
        }
    }

    /**
     * True when the module's {@code contains("sp")} rule would fire but the title carries no real
     * special marker, i.e. the letters "sp" only appear inside a longer word.
     */
    private static boolean spSubstringOnly(String title) {
        String value = title == null ? "" : title.toLowerCase(java.util.Locale.ROOT);
        if (!value.contains("sp")) return false;
        if (value.contains("ova") || value.contains("oad") || value.contains("特别篇")
                || value.contains("特別篇") || value.contains("番外")) return false;
        return !java.util.regex.Pattern.compile("(?<![a-z])sp(?![a-z])").matcher(value).find();
    }

    /**
     * Cover health for every pinned source, measured as real bytes rather than as a URL being
     * present: the search row's cover must be an opaque loopback URL, fetching it must answer 200,
     * and the payload must actually be an image. A row that carries a cover URL the loader cannot
     * render is exactly the "cover looks broken" report, and only the bytes distinguish it.
     */
    @Test public void everyPinnedSourceServesRealCoverBytes() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        byte[] feed;
        try (InputStream input = context.getAssets().open("animeko-default-sources/css1.json");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > 4 * 1024 * 1024)
                    throw new IOException("pinned CSS1 asset exceeds expected size");
                output.write(buffer, 0, count);
            }
            feed = output.toByteArray();
        }
        List<AnimekoDefaultMediaSources.SourceConfig> sources =
                AnimekoDefaultMediaSources.parseFeed("css1", feed);
        ArrayList<AnimekoDefaultMediaSources.SourceConfig> runnable = new ArrayList<>();
        for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
            if ("web-selector".equals(source.factoryId) || "json-api".equals(source.factoryId))
                runnable.add(source);
        }
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CompletionService<String> completed = new ExecutorCompletionService<>(workers);
        try {
            for (AnimekoDefaultMediaSources.SourceConfig source : runnable) {
                completed.submit(() -> coverOneSource(context, source));
            }
            int received = 0;
            int real = 0;
            long deadline = android.os.SystemClock.elapsedRealtime() + 300_000L;
            while (received < runnable.size()) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                Future<String> future = completed.poll(remaining, TimeUnit.MILLISECONDS);
                if (future == null) break;
                received++;
                try {
                    String line = future.get();
                    if (line.contains("image=")) real++;
                    Log.i(TAG, line);
                } catch (Exception error) {
                    Log.i(TAG, "coverCensus status=worker_error error="
                            + error.getClass().getSimpleName());
                }
            }
            Log.i(TAG, "coverCensusSummary submitted=" + runnable.size()
                    + " completed=" + received + " realImages=" + real
                    + " timedOut=" + (runnable.size() - received));
            // The proxy records a precise state per image; report it so a failing cover is
            // attributed to a concrete cause rather than to "the cover is missing".
            for (String line : CatalogProviderClient.coverDiagnostics(context)) {
                if (line.startsWith("count state=") || line.startsWith("server="))
                    Log.i(TAG, "coverDiagnostic " + line);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private static String coverOneSource(Context context,
                                         AnimekoDefaultMediaSources.SourceConfig source) {
        String head = "coverCensus source=" + source.id + " name=" + source.name;
        String coverUrl;
        try {
            CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(context,
                    AnimekoMediaSourceCatalog.providerId(source), "海贼王", 0, null);
            coverUrl = null;
            for (CatalogModels.Subject item : page.items) {
                if (item.coverUrl != null && !item.coverUrl.isEmpty()) {
                    coverUrl = item.coverUrl;
                    break;
                }
            }
            if (coverUrl == null) return head + " outcome=no_cover_url";
        } catch (Throwable error) {
            return head + " outcome=search_failed error=" + sanitizedFailureType(error);
        }
        if (!coverUrl.startsWith("http://127.0.0.1:"))
            return head + " outcome=not_proxied scheme=" + coverUrl.substring(0,
                    Math.min(6, coverUrl.length()));
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(coverUrl).openConnection();
            connection.setConnectTimeout(8_000);
            connection.setReadTimeout(20_000);
            connection.setInstanceFollowRedirects(false);
            int status = connection.getResponseCode();
            byte[] body;
            try (InputStream input = status >= 400 ? connection.getErrorStream()
                    : connection.getInputStream()) {
                body = input == null ? new byte[0] : readCapped(input, 4 * 1024 * 1024);
            }
            String image = imageKindOf(body);
            if (image == null)
                return head + " outcome=not_an_image status=" + status + " bytes=" + body.length;
            return head + " outcome=served status=" + status + " bytes=" + body.length
                    + " image=" + image;
        } catch (Throwable error) {
            return head + " outcome=fetch_failed error=" + error.getClass().getSimpleName();
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static byte[] readCapped(InputStream input, int cap) throws IOException {
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
                if (output.size() > cap) break;
            }
            return output.toByteArray();
        }
    }

    /** Image family from the payload signature, or null when the bytes are not an image. */
    private static String imageKindOf(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) return "jpeg";
        if (bytes.length >= 4 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P'
                && bytes[2] == 'N' && bytes[3] == 'G') return "png";
        if (bytes.length >= 4 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F'
                && bytes[3] == '8') return "gif";
        if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F'
                && bytes[3] == 'F' && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B'
                && bytes[11] == 'P') return "webp";
        if (bytes.length >= 12 && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y'
                && bytes[7] == 'p') return "iso-bmff";
        if (bytes.length >= 2 && bytes[0] == 'B' && bytes[1] == 'M') return "bmp";
        return null;
    }

    /**
     * Walks the full third-party path for every pinned source and reports, per source, the first
     * stage that failed. This is the census behind "why do most sources fail to load": it separates
     * search, detail, episode extraction, media extraction and route validation, so a source that
     * returns rows but no playable route is not confused with one that never answered.
     */
    @Test public void pinnedSourcesReportWhereTheirMediaRouteFails() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        byte[] feed;
        try (InputStream input = context.getAssets().open("animeko-default-sources/css1.json");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > 4 * 1024 * 1024)
                    throw new IOException("pinned CSS1 asset exceeds expected size");
                output.write(buffer, 0, count);
            }
            feed = output.toByteArray();
        }
        List<AnimekoDefaultMediaSources.SourceConfig> sources =
                AnimekoDefaultMediaSources.parseFeed("css1", feed);
        ArrayList<AnimekoDefaultMediaSources.SourceConfig> runnable = new ArrayList<>();
        for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
            if ("web-selector".equals(source.factoryId) || "json-api".equals(source.factoryId))
                runnable.add(source);
        }
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CompletionService<String> completed = new ExecutorCompletionService<>(workers);
        try {
            for (AnimekoDefaultMediaSources.SourceConfig source : runnable) {
                completed.submit(() -> censusOneSource(context, source));
            }
            int received = 0;
            int playable = 0;
            long deadline = android.os.SystemClock.elapsedRealtime() + 600_000L;
            while (received < runnable.size()) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                Future<String> future = completed.poll(remaining, TimeUnit.MILLISECONDS);
                if (future == null) break;
                received++;
                try {
                    String line = future.get();
                    if (line.contains("outcome=playable")) playable++;
                    Log.i(TAG, line);
                } catch (Exception error) {
                    Log.i(TAG, "sourceCensus status=worker_error error="
                            + error.getClass().getSimpleName());
                }
            }
            Log.i(TAG, "sourceCensusSummary submitted=" + runnable.size()
                    + " completed=" + received + " playable=" + playable
                    + " timedOut=" + (runnable.size() - received));
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * The user-visible question: for a title someone actually searches, does the aggregate search
     * plus the provider's own cross-source fallback end on a playable route? The per-source census
     * says which sources are broken; this says whether a broken source still strands the user.
     *
     * <p>Query strings are never logged, so each title is reported by its index in {@link #TITLES};
     * the mapping lives here in the test source, not in the log.
     */
    private static final String[] TITLES = {
            "海贼王", "火影忍者", "死神", "进击的巨人", "鬼灭之刃",
            "咒术回战", "葬送的芙莉莲", "间谍过家家", "东京喰种", "一拳超人",
    };

    @Test public void popularTitlesReportWhetherAnySourcePlays() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        ExecutorService workers = Executors.newFixedThreadPool(3);
        CompletionService<String> completed = new ExecutorCompletionService<>(workers);
        try {
            for (int index = 0; index < TITLES.length; index++) {
                final int titleIndex = index;
                completed.submit(() -> titleOne(context, titleIndex, TITLES[titleIndex]));
            }
            int received = 0;
            int playable = 0;
            long deadline = android.os.SystemClock.elapsedRealtime() + 900_000L;
            while (received < TITLES.length) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                Future<String> future = completed.poll(remaining, TimeUnit.MILLISECONDS);
                if (future == null) break;
                received++;
                try {
                    String line = future.get();
                    if (line.contains("outcome=playable")) playable++;
                    Log.i(TAG, line);
                } catch (Exception error) {
                    Log.i(TAG, "titleCensus status=worker_error error="
                            + error.getClass().getSimpleName());
                }
            }
            Log.i(TAG, "titleCensusSummary submitted=" + TITLES.length
                    + " completed=" + received + " playable=" + playable
                    + " timedOut=" + (TITLES.length - received));
        } finally {
            workers.shutdownNow();
        }
    }

    private static String titleOne(Context context, int index, String title) {
        String head = "titleCensus index=" + index;
        long startedAt = android.os.SystemClock.uptimeMillis();
        try {
            CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(
                    context, AnimekoMediaSourceCatalog.SEARCH_PROVIDER, title, 0, null);
            if (page.items.isEmpty()) {
                return head + " stage=search outcome=no_rows elapsedMs=" + (android.os.SystemClock.uptimeMillis() - startedAt);
            }
            CatalogModels.Subject row = null;
            for (CatalogModels.Subject item : page.items) {
                if (normalizeTitle(item.title).equals(normalizeTitle(title))) { row = item; break; }
            }
            if (row == null) row = page.items.get(0);
            CatalogModels.Subject detail = CatalogProviderClient.detail(context, row.identity,
                    title, null);
            CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                    context, detail.identity, 0, title, null);
            CatalogModels.Episode first = null;
            for (CatalogModels.Episode episode : episodes.items) {
                if (episode.type == 0 && Math.abs(episode.sort - 1.0) < 0.0001) {
                    first = episode;
                    break;
                }
            }
            if (first == null && !episodes.items.isEmpty()) first = episodes.items.get(0);
            if (first == null) {
                return head + " stage=episodes outcome=empty rows=0 elapsedMs=" + (android.os.SystemClock.uptimeMillis() - startedAt);
            }
            CatalogProviderClient.ResolvedPlayback playback =
                    CatalogProviderClient.resolveAnimekoSourceNativePlayback(
                            context, detail.identity, first.identity, title, null);
            if (playback == null || playback.playbackUrl == null)
                return head + " stage=resolve outcome=null_route elapsedMs=" + (android.os.SystemClock.uptimeMillis() - startedAt);
            return head + " stage=resolve outcome=playable rows=" + page.items.size()
                    + " format=" + playback.format + " elapsedMs=" + (android.os.SystemClock.uptimeMillis() - startedAt);
        } catch (Throwable error) {
            return head + " stage=failed outcome=" + sanitizedFailureType(error)
                    + " elapsedMs=" + (android.os.SystemClock.uptimeMillis() - startedAt);
        }
    }

    private static String normalizeTitle(String value) {
        String normalized = java.text.Normalizer.normalize(value == null ? "" : value,
                java.text.Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (Character.isLetterOrDigit(c)) result.append(c);
        }
        return result.toString();
    }

    private static String censusOneSource(Context context,
                                          AnimekoDefaultMediaSources.SourceConfig source) {
        String head = "sourceCensus source=" + source.id + " name=" + source.name;
        try {
            CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(context,
                    AnimekoMediaSourceCatalog.providerId(source), "海贼王", 0, null);
            if (page.items.isEmpty()) return head + " stage=search outcome=no_rows";
            CatalogModels.Subject row = page.items.get(0);
            CatalogModels.Subject detail = CatalogProviderClient.detail(context, row.identity,
                    "海贼王", null);
            CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                    context, detail.identity, 0, "海贼王", null);
            // Prefer the exact first episode, but fall back to any episode row: this census measures
            // whether a source can produce a playable route, not whether the module's E1 heuristic
            // recognises this particular site's numbering.
            CatalogModels.Episode first = null;
            String picked = "exact_first";
            for (CatalogModels.Episode episode : episodes.items) {
                if (episode.type == 0 && Math.abs(episode.sort - 1.0) < 0.0001) {
                    first = episode;
                    break;
                }
            }
            if (first == null) {
                for (CatalogModels.Episode episode : episodes.items) {
                    if (episode.type == 0) {
                        first = episode;
                        picked = "first_typed";
                        break;
                    }
                }
            }
            if (first == null && !episodes.items.isEmpty()) {
                first = episodes.items.get(0);
                picked = "first_row";
            }
            if (first == null) {
                return head + " stage=episodes outcome=empty rows=0";
            }
            CatalogProviderClient.ResolvedPlayback playback =
                    CatalogProviderClient.resolveAnimekoSourceNativePlayback(
                            context, detail.identity, first.identity, "海贼王", null);
            if (playback == null || playback.playbackUrl == null)
                return head + " stage=resolve outcome=null_route picked=" + picked;
            return head + " stage=resolve outcome=playable picked=" + picked
                    + " rows=" + episodes.items.size() + " format=" + playback.format;
        } catch (Throwable error) {
            return head + " stage=" + censusStageOf(error) + " outcome="
                    + sanitizedFailureType(error);
        }
    }

    /** Which part of the path the provider reported failing, from its own message. */
    private static String censusStageOf(Throwable error) {
        String message = error.getMessage() == null ? "" : error.getMessage();
        if (message.contains("no fallback source served it")) return "resolve_no_source";
        if (message.contains("first segment is not media")) return "resolve_bad_segment";
        if (message.contains("playlist unavailable")) return "resolve_no_playlist";
        if (message.contains("encrypted")) return "resolve_encrypted";
        if (message.contains("byte ranges")) return "resolve_no_ranges";
        if (message.contains("no playable streams")) return "resolve_no_streams";
        if (message.contains("no authorized Animeko web-selector stream selected"))
            return "resolve_no_selector_stream";
        if (message.contains("no range-capable authorized Animeko media stream selected"))
            return "resolve_no_range_stream";
        if (message.contains("playback adapter unavailable")) return "resolve_no_adapter";
        if (message.contains("playback identity mismatch")) return "resolve_identity";
        if (message.contains("bundled JSON API source unavailable")) return "resolve_json_api";
        if (message.contains("media proxy authorization or format rejected")) return "resolve_proxy";
        if (message.contains("catalog episode mapping not found")) return "resolve_no_mapping";
        if (message.contains("subject title missing")) return "resolve_no_title";
        if (message.contains("no authorized")) return "resolve_no_authorized";
        return "unknown";
    }

    private static String sanitizedFailureType(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof AnimekoWebSelectorAdapter.SourceHttpException)
                return "http_" + ((AnimekoWebSelectorAdapter.SourceHttpException) current)
                        .statusCode;
            if (current instanceof AnimekoJsonApiAdapter.SourceHttpException)
                return "http_" + ((AnimekoJsonApiAdapter.SourceHttpException) current)
                        .statusCode;
            if (current.getCause() == current) break;
        }
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root.getClass().getSimpleName();
    }

    private static String safeSourcePlaybackFailure(Throwable error) {
        String[] approvedReasons = {"no_exact_media_match", "episode_mapping_not_found",
                "no_playable_streams", "no_range_capable_stream", "subject_title_missing",
                "subject_identity_mismatch", "batch_cancelled"};
        for (Throwable current = error; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null) {
                for (String reason : approvedReasons)
                    if (message.endsWith("(" + reason + ")")) return reason;
            }
            if (current.getCause() == current) break;
        }
        return sanitizedFailureType(error);
    }
}
