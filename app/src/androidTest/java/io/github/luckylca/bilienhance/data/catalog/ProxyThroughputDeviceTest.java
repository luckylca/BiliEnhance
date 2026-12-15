package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;

import org.junit.Test;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;

/**
 * The throughput feed behind the buffering badge and the buffered seekbar.
 *
 * <p>Both display feeds are only useful if the provider can report how fast the proxy is really handing bytes to
 * the player. That number was previously counted only on cache misses, so it read zero exactly when playback was
 * smoothest. This drives the production path: resolve a pinned source episode, read its loopback route the way the
 * player does, then ask the provider for the rate.
 */
public final class ProxyThroughputDeviceTest {

    private static final String TAG = "BiliCacheFixTest";
    private static final String KEYWORD = "葬送的芙莉莲";

    @Test
    public void theProviderReportsTheRateTheProxyActuallyDelivers() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogModels.Page<CatalogModels.Subject> search =
                CatalogProviderClient.search(context, "animeko-sources", KEYWORD, 0, null);
        assertNotNull("source search returned no page", search);

        CatalogProviderClient.ResolvedPlayback resolved = null;
        CatalogModels.Episode chosen = null;
        CatalogModels.Subject chosenSubject = null;
        for (CatalogModels.Subject subject : search.items) {
            if (subject == null || !subject.identity.provider.startsWith("animeko_src_")) continue;
            List<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(context,
                    subject.identity, 0, KEYWORD, null).items;
            if (episodes.isEmpty()) continue;
            try {
                resolved = CatalogProviderClient.resolveAnimekoSourceExactPlayback(context,
                        subject.identity, episodes.get(0).identity, KEYWORD, null);
                chosen = episodes.get(0);
                chosenSubject = subject;
                if (resolved != null && resolved.playbackUrl != null) break;
            } catch (Exception unavailable) {
                Log.i(TAG, "proxyThroughputSourceSkipped provider=" + subject.identity.provider
                        + " type=" + unavailable.getClass().getSimpleName());
            }
        }
        assertNotNull("no pinned source produced a route this run", resolved);
        assertNotNull("route has no playback url", resolved.playbackUrl);

        // The playlist is not media: read the segment URIs it hands out, which is what the player reads and
        // therefore the only traffic the throughput figure is supposed to describe. Each segment is followed by a
        // reading, because the rate is a window over recent delivery, not a lifetime average.
        String manifest = readFully(resolved.playbackUrl, 512 * 1024);
        List<String> segments = mediaUris(manifest, 3);
        assertTrue("the route handed out a playlist with no media URI", !segments.isEmpty());
        String base = resolved.playbackUrl.substring(0, resolved.playbackUrl.lastIndexOf('/') + 1);

        long read = 0L;
        long rate = 0L;
        for (String segment : segments) {
            String segmentUrl = segment.startsWith("http") ? segment : base + segment;
            read += readUpTo(segmentUrl, 40_000L);
            for (int attempt = 0; attempt < 4 && rate <= 0L; attempt++) {
                rate = CatalogProviderClient.mediaProxyBytesPerSecond(context, resolved.playbackUrl);
                if (rate <= 0L) Thread.sleep(120L);
            }
            Log.i(TAG, "proxyThroughputSegment bytesRead=" + read + " bytesPerSecond=" + rate);
            if (rate > 0L) break;
        }
        Log.i(TAG, "proxyThroughputRead bytes=" + read + " provider=" + chosenSubject.identity.provider
                + " episode=" + chosen.identity.remoteKey);
        assertTrue("the route returned no bytes", read > 0);
        Log.i(TAG, "proxyThroughputReported bytesPerSecond=" + rate);
        assertTrue("the provider never reported a rate for a route it just served", rate > 0L);
    }

    @Test
    public void theLabThrottleReallyDelaysAMediaResponse() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.ResolvedPlayback resolved =
                resolveAnySourceRoute(context);
        String manifest = readFully(resolved.playbackUrl, 512 * 1024);
        List<String> segments = mediaUris(manifest, 2);
        assertTrue("the route handed out a playlist with no media URI", !segments.isEmpty());
        String base = resolved.playbackUrl.substring(0, resolved.playbackUrl.lastIndexOf('/') + 1);
        String segmentUrl = segments.get(0).startsWith("http")
                ? segments.get(0) : base + segments.get(0);

        // The first read may be a cold upstream fetch and says nothing about the delay being tested, so a second
        // read provides the baseline: same bytes, same route, cache warm.
        readUpTo(segmentUrl, 40_000L);
        long startedAt = System.currentTimeMillis();
        readUpTo(segmentUrl, 20_000L);
        long baseline = System.currentTimeMillis() - startedAt;

        long throttleMs = 1_200L;
        try {
            assertEquals(throttleMs,
                    io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient
                            .proxyThrottle(context, (int) throttleMs));
            startedAt = System.currentTimeMillis();
            readUpTo(segmentUrl, 30_000L);
            long throttled = System.currentTimeMillis() - startedAt;
            Log.i(TAG, "proxyThrottleEffect baselineMs=" + baseline
                    + " throttledMs=" + throttled);
            assertTrue("the throttle did not delay the response: baseline=" + baseline
                    + " throttled=" + throttled, throttled >= baseline + 900L);
        } finally {
            io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.proxyThrottle(context, 0);
        }
    }

    /**
     * A segment slower than the sampling window used to read as zero for its whole duration, because nothing is
     * recorded until it completes - the exact stall the official badge is explaining. The rate must therefore be
     * readable while the transfer is still in flight.
     */
    @Test
    public void theRateIsReportedWhileATransferIsStillInFlight() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.ResolvedPlayback resolved =
                resolveAnySourceRoute(context);
        String manifest = readFully(resolved.playbackUrl, 512 * 1024);
        List<String> segments = mediaUris(manifest, 3);
        assertTrue("the route handed out a playlist with no media URI", segments.size() > 1);
        String base = resolved.playbackUrl.substring(0, resolved.playbackUrl.lastIndexOf('/') + 1);
        String segmentUrl = segments.get(segments.size() - 1).startsWith("http")
                ? segments.get(segments.size() - 1) : base + segments.get(segments.size() - 1);

        try {
            assertEquals(4_000L, io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient
                    .proxyThrottle(context, 4_000));
            Thread reader = new Thread(() -> {
                try {
                    readUpTo(segmentUrl, 60_000L);
                } catch (Exception ignored) {
                    // A failed read still leaves the in-flight measurement to be asserted below.
                }
            }, "proxy-inflight-reader");
            reader.setDaemon(true);
            reader.start();

            long highest = 0L;
            for (int sample = 0; sample < 60; sample++) {
                Thread.sleep(200L);
                highest = Math.max(highest,
                        CatalogProviderClient.mediaProxyBytesPerSecond(context, resolved.playbackUrl));
            }
            Log.i(TAG, "proxyInflightRate bytesPerSecond=" + highest);
            assertTrue("no rate was reported while a throttled transfer was in flight", highest > 0L);
        } finally {
            io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.proxyThrottle(context, 0);
        }
    }

    private static io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.ResolvedPlayback
            resolveAnySourceRoute(Context context) throws Exception {
        CatalogModels.Page<CatalogModels.Subject> search =
                CatalogProviderClient.search(context, "animeko-sources", KEYWORD, 0, null);
        for (CatalogModels.Subject subject : search.items) {
            if (subject == null || !subject.identity.provider.startsWith("animeko_src_")) continue;
            List<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(context,
                    subject.identity, 0, KEYWORD, null).items;
            if (episodes.isEmpty()) continue;
            try {
                io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.ResolvedPlayback resolved =
                        CatalogProviderClient.resolveAnimekoSourceExactPlayback(context,
                                subject.identity, episodes.get(0).identity, KEYWORD, null);
                if (resolved != null && resolved.playbackUrl != null) return resolved;
            } catch (Exception unavailable) {
                Log.i(TAG, "proxyThrottleSourceSkipped provider=" + subject.identity.provider
                        + " type=" + unavailable.getClass().getSimpleName());
            }
        }
        throw new AssertionError("no pinned source produced a route this run");
    }

    private static long readUpTo(String url, long budgetMs) throws Exception {
        long read = 0L;
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(40_000);
        try (InputStream body = connection.getInputStream()) {
            byte[] buffer = new byte[16 * 1024];
            long deadline = System.currentTimeMillis() + budgetMs;
            while (System.currentTimeMillis() < deadline) {
                int count = body.read(buffer);
                if (count < 0) break;
                read += count;
            }
        } finally {
            connection.disconnect();
        }
        return read;
    }

    private static String readFully(String url, int cap) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(20_000);
        try (InputStream body = connection.getInputStream()) {
            byte[] buffer = new byte[16 * 1024];
            StringBuilder text = new StringBuilder();
            while (text.length() < cap) {
                int count = body.read(buffer);
                if (count < 0) break;
                text.append(new String(buffer, 0, count, "UTF-8"));
            }
            return text.toString();
        } finally {
            connection.disconnect();
        }
    }

    private static List<String> mediaUris(String manifest, int limit) {
        List<String> uris = new java.util.ArrayList<>();
        for (String line : manifest.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            uris.add(trimmed);
            if (uris.size() >= limit) break;
        }
        return uris;
    }
}
