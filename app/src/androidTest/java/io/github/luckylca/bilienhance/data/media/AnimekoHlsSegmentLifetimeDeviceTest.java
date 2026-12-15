package io.github.luckylca.bilienhance.data.media;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;

import androidx.test.platform.app.InstrumentationRegistry;

import io.github.luckylca.bilienhance.CatalogProxyLeaseService;
import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;

import org.junit.Test;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/** Opt-in check for expiring upstream URLs; never opens or controls the Bilibili UI. */
public final class AnimekoHlsSegmentLifetimeDeviceTest {
    private static final int MAX_PLAYLIST_BYTES = 1024 * 1024;
    private static final int MAX_SEGMENT_PREFIX_BYTES = 128 * 1024;
    private static final int MAX_OPEN_RANGE_BYTES = 32 * 1024 * 1024;
    private static final long MAX_LOCAL_REQUEST_DURATION_MS = 90_000L;
    private static final long TARGET_TIMELINE_SECONDS = 160L;
    private static final long ROUTE_AGE_MS = 185_000L;
    private static final long MAX_REQUESTED_ROUTE_AGE_MS = 600_000L;
    private static final int DEFAULT_CONTIGUOUS_SEGMENT_COUNT = 8;
    private static final int MAX_CONTIGUOUS_SEGMENT_COUNT = 32;

    @Test public void exactEpisodeSegmentAtPlaybackTimeRemainsReachableAfterDelay()
            throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        assumeTrue("Pass -e enableHlsLifetimeProbe true to run the 3-minute network probe",
                "true".equalsIgnoreCase(args.getString("enableHlsLifetimeProbe", "false")));
        long requestedDelayMs = requestedDelayMs(args);

        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                context, subject, 0, null);
        CatalogModels.Episode episode = null;
        for (CatalogModels.Episode candidate : page.items) {
            if (candidate.type == 0 && Math.abs(candidate.sort - 1.0) < 0.0001) {
                episode = candidate;
                break;
            }
        }
        assertNotNull("Exact Animeko main episode was not available", episode);

        CatalogProviderClient.ResolvedPlayback playback =
                CatalogProviderClient.resolveAnimekoNativePlayback(context, subject,
                        episode.identity, -1, null);
        long routeCreatedAt = SystemClock.elapsedRealtime();
        CatalogProviderClient.PlaybackVariant hls = null;
        for (CatalogProviderClient.PlaybackVariant variant : playback.variants)
            if ("m3u8".equals(variant.format)) hls = variant;
        assertNotNull("Authorized Animeko HLS variant was not available", hls);

        URL playlistUrl = new URL(hls.playbackUrl);
        ProxyResponse playlistResponse = requestLocal(playlistUrl, null, MAX_PLAYLIST_BYTES);
        assertEquals("Loopback route did not produce a playlist", 200,
                playlistResponse.status);
        assertTrue("HLS playlist signature is missing",
                playlistResponse.body.length >= 7
                        && new String(playlistResponse.body, 0, 7,
                        StandardCharsets.US_ASCII).equals("#EXTM3U"));
        PlaylistSegment targetSegment = segmentAtOffset(playlistUrl,
                new String(playlistResponse.body, StandardCharsets.UTF_8),
                TARGET_TIMELINE_SECONDS);
        assertTrue("Target HLS segment duration was invalid", targetSegment.durationMs > 0L);

        Context appContext = context.getApplicationContext();
        CountDownLatch serviceConnected = new CountDownLatch(1);
        ServiceConnection lease = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                serviceConnected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        Intent leaseIntent = new Intent(appContext, CatalogProxyLeaseService.class);
        boolean bound = appContext.bindService(leaseIntent, lease,
                Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
        assertTrue("Could not keep the isolated proxy process bound", bound);
        try {
            assertTrue("Proxy process did not bind in time",
                    serviceConnected.await(10, TimeUnit.SECONDS));
            SystemClock.sleep(requestedDelayMs);

            ProxyResponse prefix = requestLocal(targetSegment.url, "bytes=0-65535",
                    MAX_SEGMENT_PREFIX_BYTES);
            assertEquals("Authorized HLS segment prefix was unavailable after the delay",
                    206, prefix.status);
            assertEquals("Authorized HLS segment prefix had an unexpected size",
                    65_536, prefix.body.length);

            long openRangeStartedAt = SystemClock.elapsedRealtime();
            ProxyResponse fullSegment = requestLocal(targetSegment.url, "bytes=0-",
                    MAX_OPEN_RANGE_BYTES);
            long openRangeElapsedMs = SystemClock.elapsedRealtime() - openRangeStartedAt;
            long totalBytes = contentRangeTotal(fullSegment.contentRange);
            long observedRouteAgeMs = SystemClock.elapsedRealtime() - routeCreatedAt;
            long segmentPayloadKbps = totalBytes > 0L
                    ? (totalBytes * 8L) / targetSegment.durationMs : 0L;
            long observedTransferKbps = fullSegment.body.length > 0
                    ? (fullSegment.body.length * 8L) / Math.max(1L, openRangeElapsedMs) : 0L;
            long realtimeRatioPermille = targetSegment.durationMs > 0L
                    ? (openRangeElapsedMs * 1000L) / targetSegment.durationMs : 0L;
            boolean completeOpenRange = fullSegment.status == 206 && totalBytes > 0L
                    && fullSegment.body.length == totalBytes;
            android.util.Log.i("BiliCacheFix/HlsLifetimeProbe",
                    "segmentProbe timelineOffsetSeconds=" + TARGET_TIMELINE_SECONDS
                            + " assetIndex=" + targetSegment.index
                            + " segmentDurationMs=" + targetSegment.durationMs
                            + " segmentCount=" + countMediaSegments(
                            new String(playlistResponse.body, StandardCharsets.UTF_8))
                            + " routeAgeMs=" + observedRouteAgeMs
                            + " prefixStatus=" + prefix.status
                            + " prefixBytes=" + prefix.body.length
                            + " openRangeStatus=" + fullSegment.status
                            + " openRangeBytes=" + fullSegment.body.length
                            + " openRangeElapsedMs=" + openRangeElapsedMs
                            + " segmentPayloadKbps=" + segmentPayloadKbps
                            + " observedTransferKbps=" + observedTransferKbps
                            + " realtimeRatioPermille=" + realtimeRatioPermille
                            + " openRangeReadTimedOut=" + fullSegment.readTimedOut
                            + " openRangeComplete=" + completeOpenRange);
            assertTrue("Authorized HLS open range was unavailable or incomplete after the delay",
                    completeOpenRange);
        } finally {
            appContext.unbindService(lease);
        }
    }

    @Test public void exactEpisodeConsecutiveHlsSegmentsAreCompleteAndTimed()
            throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        assumeTrue("Pass -e enableHlsSequentialProbe true to run the network probe",
                "true".equalsIgnoreCase(args.getString("enableHlsSequentialProbe", "false")));
        int requestedSegmentCount = requestedSegmentCount(args);
        boolean playbackPaced = "true".equalsIgnoreCase(
                args.getString("probePlaybackPaced", "false"));

        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "400602");
        CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                context, subject, 0, null);
        CatalogModels.Episode episode = null;
        for (CatalogModels.Episode candidate : page.items) {
            if (candidate.type == 0 && Math.abs(candidate.sort - 1.0) < 0.0001) {
                episode = candidate;
                break;
            }
        }
        assertNotNull("Exact Animeko main episode was not available", episode);
        boolean webSelectorOnly = "web-selector".equalsIgnoreCase(
                args.getString("probeSourceKind", ""));
        CatalogProviderClient.ResolvedPlayback playback =
                CatalogProviderClient.resolveAnimekoNativePlayback(context, subject,
                        episode.identity, webSelectorOnly
                                ? CatalogProviderClient.MEDIA_INDEX_FIRST_WEB_SELECTOR : -1,
                        null);
        CatalogProviderClient.PlaybackVariant selectedVariant = null;
        for (CatalogProviderClient.PlaybackVariant variant : playback.variants)
            if (variant.sourceIndex == playback.sourceIndex) selectedVariant = variant;
        assertNotNull("Selected source metadata was missing", selectedVariant);
        String sourceKind = selectedVariant.sourceKind;
        android.util.Log.i("BiliCacheFix/HlsSequentialProbe",
                "selectedVariant sourceKind=" + sourceKind
                        + " sourceIndex=" + playback.sourceIndex
                        + " sourceCount=" + playback.sourceCount
                        + " jsonApiCount=" + playback.jsonApiStreamCount
                        + " webSelectorCount=" + playback.webSelectorStreamCount
                        + " format=" + playback.format);
        if (webSelectorOnly) {
            assumeTrue("No exact authorized web-selector variant was available in this pass",
                    "web-selector".equals(sourceKind));
            assumeTrue("The selected web-selector variant was not HLS",
                    "m3u8".equals(playback.format));
        }
        CatalogProviderClient.PlaybackVariant hls = null;
        for (CatalogProviderClient.PlaybackVariant variant : playback.variants)
            if (variant.sourceIndex == playback.sourceIndex
                    && "m3u8".equals(variant.format)) hls = variant;
        assertNotNull("Authorized Animeko HLS variant was not available", hls);

        URL playlistUrl = new URL(hls.playbackUrl);
        ProxyResponse playlistResponse = requestLocal(playlistUrl, null, MAX_PLAYLIST_BYTES);
        assertEquals("Loopback route did not produce a playlist", 200,
                playlistResponse.status);
        List<PlaylistSegment> segments = firstSegments(playlistUrl,
                new String(playlistResponse.body, StandardCharsets.UTF_8),
                requestedSegmentCount);
        assertEquals("Expected a contiguous set of HLS media segments",
                requestedSegmentCount, segments.size());

        Context appContext = context.getApplicationContext();
        CountDownLatch serviceConnected = new CountDownLatch(1);
        ServiceConnection lease = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                serviceConnected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        Intent leaseIntent = new Intent(appContext, CatalogProxyLeaseService.class);
        boolean bound = appContext.bindService(leaseIntent, lease,
                Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
        assertTrue("Could not keep the isolated proxy process bound", bound);
        try {
            assertTrue("Proxy process did not bind in time",
                    serviceConnected.await(10, TimeUnit.SECONDS));
            long totalPlaybackDurationMs = 0L;
            long totalTransferDurationMs = 0L;
            long totalActiveTransferDurationMs = 0L;
            long totalBytes = 0L;
            long playbackPacedWaitMs = 0L;
            int completeSegments = 0;
            long probeStartedAt = SystemClock.elapsedRealtime();
            long probeStartedUptime = SystemClock.uptimeMillis();
            for (int segmentOffset = 0; segmentOffset < segments.size(); segmentOffset++) {
                PlaylistSegment segment = segments.get(segmentOffset);
                long requestStartedAt = SystemClock.elapsedRealtime();
                long scheduledRequestOffsetMs = totalPlaybackDurationMs;
                long scheduleLatenessMs = Math.max(0L,
                        requestStartedAt - probeStartedAt - scheduledRequestOffsetMs);
                long requestStartedUptime = SystemClock.uptimeMillis();
                ProxyResponse response = requestLocal(segment.url, "bytes=0-",
                        MAX_OPEN_RANGE_BYTES);
                long transferMs = Math.max(1L,
                        SystemClock.elapsedRealtime() - requestStartedAt);
                long activeTransferMs = Math.max(1L,
                        SystemClock.uptimeMillis() - requestStartedUptime);
                long expectedBytes = contentRangeTotal(response.contentRange);
                boolean complete = response.status == 206 && expectedBytes > 0L
                        && response.body.length == expectedBytes;
                if (complete) completeSegments++;
                totalBytes += response.body.length;
                totalPlaybackDurationMs += segment.durationMs;
                totalTransferDurationMs += transferMs;
                totalActiveTransferDurationMs += activeTransferMs;
                long transferKbps = (response.body.length * 8L) / transferMs;
                long realtimeRatioPermille = segment.durationMs > 0L
                        ? (transferMs * 1000L) / segment.durationMs : 0L;
                android.util.Log.i("BiliCacheFix/HlsSequentialProbe",
                        "segmentRead assetIndex=" + segment.index
                                + " durationMs=" + segment.durationMs
                                + " status=" + response.status
                                + " bytes=" + response.body.length
                                + " transferMs=" + transferMs
                                + " scheduledOffsetMs=" + scheduledRequestOffsetMs
                                + " scheduleLatenessMs=" + scheduleLatenessMs
                                + " activeTransferMs=" + activeTransferMs
                                + " transferKbps=" + transferKbps
                                + " realtimeRatioPermille=" + realtimeRatioPermille
                                + " complete=" + complete
                                + " readTimedOut=" + response.readTimedOut);
                assertTrue("Consecutive authorized HLS segment was incomplete at index "
                        + segment.index, complete);
                if (playbackPaced && segmentOffset + 1 < segments.size()) {
                    long nextScheduledOffsetMs = totalPlaybackDurationMs;
                    long remainingUntilNextRequestMs = Math.max(0L,
                            probeStartedAt + nextScheduledOffsetMs
                                    - SystemClock.elapsedRealtime());
                    if (remainingUntilNextRequestMs > 0L) {
                        SystemClock.sleep(remainingUntilNextRequestMs);
                        playbackPacedWaitMs += remainingUntilNextRequestMs;
                    }
                }
            }
            long wallTimeMs = Math.max(1L, SystemClock.elapsedRealtime() - probeStartedAt);
            long activeWallTimeMs = Math.max(1L,
                    SystemClock.uptimeMillis() - probeStartedUptime);
            long aggregateRatioPermille = totalPlaybackDurationMs > 0L
                    ? totalTransferDurationMs * 1000L / totalPlaybackDurationMs : 0L;
            long aggregateActiveRatioPermille = totalPlaybackDurationMs > 0L
                    ? totalActiveTransferDurationMs * 1000L / totalPlaybackDurationMs : 0L;
            long aggregateKbps = (totalBytes * 8L) / Math.max(1L, totalTransferDurationMs);
                    android.util.Log.i("BiliCacheFix/HlsSequentialProbe",
                    "sequenceComplete segments=" + completeSegments
                            + " playbackPaced=" + playbackPaced
                            + " playbackPacedWaitMs=" + playbackPacedWaitMs
                            + " playbackDurationMs=" + totalPlaybackDurationMs
                            + " transferDurationMs=" + totalTransferDurationMs
                            + " activeTransferDurationMs=" + totalActiveTransferDurationMs
                            + " wallTimeMs=" + wallTimeMs
                            + " activeWallTimeMs=" + activeWallTimeMs
                            + " totalBytes=" + totalBytes
                            + " aggregateKbps=" + aggregateKbps
                            + " aggregateRealtimeRatioPermille=" + aggregateRatioPermille
                            + " aggregateActiveRealtimeRatioPermille="
                            + aggregateActiveRatioPermille);
            assertEquals("Not all sequential HLS segments completed",
                    requestedSegmentCount, completeSegments);
        } finally {
            appContext.unbindService(lease);
        }
    }

    private static long requestedDelayMs(Bundle args) {
        String configured = args.getString("probeDelayMs");
        long delay = ROUTE_AGE_MS;
        if (configured != null) {
            try { delay = Long.parseLong(configured); }
            catch (NumberFormatException error) {
                throw new IllegalArgumentException("probeDelayMs must be an integer", error);
            }
        }
        if (delay < 0L || delay > MAX_REQUESTED_ROUTE_AGE_MS)
            throw new IllegalArgumentException("probeDelayMs exceeds the test bound");
        return delay;
    }

    private static int requestedSegmentCount(Bundle args) {
        String configured = args.getString("probeSegmentCount");
        int count = DEFAULT_CONTIGUOUS_SEGMENT_COUNT;
        if (configured != null) {
            try { count = Integer.parseInt(configured); }
            catch (NumberFormatException error) {
                throw new IllegalArgumentException("probeSegmentCount must be an integer", error);
            }
        }
        if (count < DEFAULT_CONTIGUOUS_SEGMENT_COUNT
                || count > MAX_CONTIGUOUS_SEGMENT_COUNT)
            throw new IllegalArgumentException("probeSegmentCount exceeds the test bound");
        return count;
    }

    private static PlaylistSegment segmentAtOffset(URL playlistUrl, String playlist,
                                                    long targetSeconds)
            throws IOException {
        double elapsedSeconds = 0d;
        double nextDurationSeconds = 0d;
        int segmentIndex = 0;
        for (String raw : playlist.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXTINF:")) {
                int comma = line.indexOf(',');
                String value = line.substring("#EXTINF:".length(),
                        comma < 0 ? line.length() : comma);
                try { nextDurationSeconds = Double.parseDouble(value); }
                catch (NumberFormatException error) {
                    throw new IOException("invalid HLS segment duration", error);
                }
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                if (elapsedSeconds >= targetSeconds)
                    return new PlaylistSegment(new URL(playlistUrl, line), segmentIndex,
                            Math.round(nextDurationSeconds * 1000d));
                elapsedSeconds += nextDurationSeconds;
                nextDurationSeconds = 0d;
                segmentIndex++;
            }
        }
        throw new IOException("HLS playlist has no segment at requested playback offset");
    }

    private static List<PlaylistSegment> firstSegments(URL playlistUrl, String playlist,
                                                        int maximum) throws IOException {
        java.util.ArrayList<PlaylistSegment> result = new java.util.ArrayList<>();
        double nextDurationSeconds = 0d;
        int segmentIndex = 0;
        for (String raw : playlist.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXTINF:")) {
                int comma = line.indexOf(',');
                String value = line.substring("#EXTINF:".length(),
                        comma < 0 ? line.length() : comma);
                try { nextDurationSeconds = Double.parseDouble(value); }
                catch (NumberFormatException error) {
                    throw new IOException("invalid HLS segment duration", error);
                }
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                result.add(new PlaylistSegment(new URL(playlistUrl, line), segmentIndex,
                        Math.round(nextDurationSeconds * 1000d)));
                nextDurationSeconds = 0d;
                if (++segmentIndex >= maximum) break;
            }
        }
        return result;
    }

    private static int countMediaSegments(String playlist) {
        int count = 0;
        for (String raw : playlist.split("\\r?\\n")) {
            String line = raw.trim();
            if (!line.isEmpty() && !line.startsWith("#")) count++;
        }
        return count;
    }

    private static long contentRangeTotal(String contentRange) {
        if (contentRange == null
                || !contentRange.matches("(?i)bytes 0-[0-9]+/[0-9]+")) return -1L;
        try {
            return Long.parseLong(contentRange.substring(contentRange.lastIndexOf('/') + 1));
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static ProxyResponse requestLocal(URL url, String range, int maxBodyBytes)
            throws IOException {
        long deadlineMs = SystemClock.elapsedRealtime() + MAX_LOCAL_REQUEST_DURATION_MS;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(url.getHost(), url.getPort()), 5000);
            BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
            StringBuilder request = new StringBuilder("GET ").append(url.getFile())
                    .append(" HTTP/1.1\r\nHost: 127.0.0.1:").append(url.getPort())
                    .append("\r\nAccept-Encoding: identity\r\n");
            if (range != null) request.append("Range: ").append(range).append("\r\n");
            request.append("Connection: close\r\n\r\n");
            output.write(request.toString().getBytes(StandardCharsets.US_ASCII));
            output.flush();

            String statusLine = readLine(input, socket, deadlineMs);
            if (statusLine == null) throw new IOException("missing local proxy status");
            String[] statusFields = statusLine.split(" ", 3);
            if (statusFields.length < 2) throw new IOException("invalid local proxy status");
            int status = Integer.parseInt(statusFields[1]);
            int contentLength = -1;
            String contentRange = null;
            while (true) {
                String line = readLine(input, socket, deadlineMs);
                if (line == null || line.isEmpty()) break;
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim();
                    String value = line.substring(colon + 1).trim();
                    if ("content-length".equalsIgnoreCase(name)) {
                        try { contentLength = Integer.parseInt(value); }
                        catch (NumberFormatException ignored) { contentLength = -1; }
                    } else if ("content-range".equalsIgnoreCase(name)) {
                        contentRange = value;
                    }
                }
            }
            if (contentLength > maxBodyBytes)
                throw new IOException("local proxy response exceeded probe bound");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            boolean readTimedOut = false;
            while ((contentLength < 0 || body.size() < contentLength)
                    && body.size() < maxBodyBytes) {
                int remaining = maxBodyBytes - body.size();
                int read;
                try {
                    setReadTimeoutUntil(socket, deadlineMs);
                    read = input.read(buffer, 0, Math.min(buffer.length, remaining));
                } catch (SocketTimeoutException timeout) {
                    readTimedOut = true;
                    break;
                }
                if (read < 0) break;
                body.write(buffer, 0, read);
            }
            return new ProxyResponse(status, body.toByteArray(), contentRange, readTimedOut);
        }
    }

    private static String readLine(BufferedInputStream input, Socket socket, long deadlineMs)
            throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int previous = -1;
        while (line.size() < 16 * 1024) {
            setReadTimeoutUntil(socket, deadlineMs);
            int current = input.read();
            if (current < 0) return line.size() == 0 ? null
                    : line.toString(StandardCharsets.US_ASCII.name());
            if (previous == '\r' && current == '\n') {
                byte[] bytes = line.toByteArray();
                int size = bytes.length > 0 && bytes[bytes.length - 1] == '\r'
                        ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, size, StandardCharsets.US_ASCII);
            }
            line.write(current);
            previous = current;
        }
        throw new IOException("local proxy header line exceeded probe bound");
    }

    private static void setReadTimeoutUntil(Socket socket, long deadlineMs) throws IOException {
        long remainingMs = deadlineMs - SystemClock.elapsedRealtime();
        if (remainingMs <= 0L) throw new SocketTimeoutException("local request deadline exceeded");
        socket.setSoTimeout((int) Math.min(30_000L, remainingMs));
    }

    private static final class ProxyResponse {
        final int status;
        final byte[] body;
        final String contentRange;
        final boolean readTimedOut;

        ProxyResponse(int status, byte[] body, String contentRange, boolean readTimedOut) {
            this.status = status;
            this.body = body;
            this.contentRange = contentRange;
            this.readTimedOut = readTimedOut;
        }
    }

    private static final class PlaylistSegment {
        final URL url;
        final int index;
        final long durationMs;

        PlaylistSegment(URL url, int index, long durationMs) {
            this.url = url;
            this.index = index;
            this.durationMs = durationMs;
        }
    }
}
