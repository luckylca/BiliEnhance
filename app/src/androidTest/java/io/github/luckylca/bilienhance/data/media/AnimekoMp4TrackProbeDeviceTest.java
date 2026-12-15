package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaDataSource;
import android.media.MediaFormat;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Read-only codec/container probe for the exact authorized Animeko episode route.
 * This inspects Android's extractor metadata; it does not claim that Bilibili's IJK plays it.
 */
public final class AnimekoMp4TrackProbeDeviceTest {
    private static final String TAG = "BiliCacheFix/AnimekoMp4Probe";
    private static final CatalogIdentity SUBJECT =
            CatalogIdentity.fromSource("animeko", "subject", "400602");

    @Test public void exactAnimekoMp4TrackMetadataIsRecorded() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                context, SUBJECT, 0, null);
        CatalogModels.Episode episode = null;
        for (CatalogModels.Episode candidate : page.items) {
            if (candidate.type == 0 && Math.abs(candidate.sort - 1.0) < 0.0001) {
                episode = candidate;
                break;
            }
        }
        assertNotNull("Authorized Animeko main episode 1 was not found", episode);

        CatalogProviderClient.ResolvedPlayback playback =
                CatalogProviderClient.resolveAnimekoNativePlayback(context, SUBJECT,
                        episode.identity, -1, null);
        CatalogProviderClient.PlaybackVariant mp4 = null;
        for (CatalogProviderClient.PlaybackVariant variant : playback.variants) {
            if ("mp4".equals(variant.format)) {
                mp4 = variant;
                break;
            }
        }
        assertNotNull("Pinned Animeko source did not return its MP4 alternative", mp4);

        MediaExtractor extractor = new MediaExtractor();
        String probeStatus = "track_metadata_unavailable";
        String errorType = "none";
        String videoMime = "none";
        int videoTracks = 0;
        int audioTracks = 0;
        int width = -1;
        int height = -1;
        int profile = -1;
        int level = -1;
        long durationUs = -1L;
        boolean decoderFound = false;
        boolean formatSupported = false;
        RangeMediaDataSource rangedSource = new RangeMediaDataSource(mp4.playbackUrl);
        String probeStage = "set_data_source";
        try {
            extractor.setDataSource(rangedSource);
            probeStage = "get_track_count";
            int trackCount = extractor.getTrackCount();
            probeStage = "read_track_metadata";
            for (int index = 0; index < trackCount; index++) {
                MediaFormat track = extractor.getTrackFormat(index);
                String mime = track.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/")) {
                    videoTracks++;
                    if ("none".equals(videoMime)) videoMime = mime;
                    if (track.containsKey(MediaFormat.KEY_WIDTH))
                        width = track.getInteger(MediaFormat.KEY_WIDTH);
                    if (track.containsKey(MediaFormat.KEY_HEIGHT))
                        height = track.getInteger(MediaFormat.KEY_HEIGHT);
                    if (track.containsKey(MediaFormat.KEY_PROFILE))
                        profile = track.getInteger(MediaFormat.KEY_PROFILE);
                    if (track.containsKey(MediaFormat.KEY_LEVEL))
                        level = track.getInteger(MediaFormat.KEY_LEVEL);
                    if (track.containsKey(MediaFormat.KEY_DURATION))
                        durationUs = track.getLong(MediaFormat.KEY_DURATION);
                    MediaCodecList codecList = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
                    String decoderName = codecList.findDecoderForFormat(track);
                    decoderFound = decoderName != null;
                    if (decoderFound) {
                        for (MediaCodecInfo codec : codecList.getCodecInfos()) {
                            if (!decoderName.equals(codec.getName()) || codec.isEncoder()) continue;
                            try {
                                formatSupported = codec.getCapabilitiesForType(mime)
                                        .isFormatSupported(track);
                            } catch (RuntimeException ignored) {
                                formatSupported = false;
                            }
                            break;
                        }
                    }
                } else if (mime.startsWith("audio/")) {
                    audioTracks++;
                }
            }
            probeStatus = videoTracks > 0 ? "tracks_extracted" : "no_video_track";
        } catch (IOException | RuntimeException failure) {
            errorType = failure.getClass().getSimpleName();
            probeStatus = "extractor_failed_at_" + probeStage;
        } finally {
            try { extractor.release(); } catch (RuntimeException ignored) { }
            rangedSource.close();
        }

        Log.i(TAG, "exactEpisodeMp4Probe transport=range_backed status=" + probeStatus
                + " error=" + errorType + " rangeRequests=" + rangedSource.requestCount
                + " rangeBytes=" + rangedSource.bytesRead
                + " videoTracks=" + videoTracks + " audioTracks=" + audioTracks
                + " mime=" + videoMime + " width=" + width + " height=" + height
                + " profile=" + profile + " level=" + level + " durationBucket="
                + durationBucket(durationUs) + " decoderFound=" + decoderFound
                + " formatSupported=" + formatSupported);
        assertTrue("Android MediaExtractor found no video track in the exact Animeko MP4",
                videoTracks > 0);
        assertTrue("Android did not find a decoder for the extracted video format",
                decoderFound);
        assertTrue("Android decoder rejected the extracted video format", formatSupported);
    }

    private static String durationBucket(long durationUs) {
        if (durationUs <= 0L) return "unknown";
        long durationMs = durationUs / 1000L;
        if (durationMs < 60_000L) return "under_1m";
        if (durationMs < 600_000L) return "1m_10m";
        if (durationMs < 1_800_000L) return "10m_30m";
        return "30m_plus";
    }

    /** A small, random-access reader over the isolated provider's loopback MP4 route. */
    private static final class RangeMediaDataSource extends MediaDataSource {
        private static final Pattern CONTENT_RANGE = Pattern.compile(
                "(?i)^bytes ([0-9]+)-([0-9]+)/([0-9]+)$");
        private static final int CACHE_BLOCK_BYTES = 256 * 1024;
        private static final int MAX_RANGE_REQUESTS = 64;
        private static final long MAX_TOTAL_RANGE_BYTES = 16L * 1024L * 1024L;
        private final URL routeUrl;
        private final byte[] cache = new byte[CACHE_BLOCK_BYTES];
        private long contentLength = -1L;
        private long cacheStart = -1L;
        private int cacheLength;
        private int requestCount;
        private long bytesRead;
        private boolean closed;

        RangeMediaDataSource(String route) throws IOException {
            this.routeUrl = new URL(route);
            if (!"http".equalsIgnoreCase(routeUrl.getProtocol())
                    || !"127.0.0.1".equals(routeUrl.getHost())
                    || routeUrl.getPath() == null
                    || !routeUrl.getPath().matches("/[0-9a-f]{32}/media\\.mp4"))
                throw new IOException("invalid local MP4 route");
        }

        @Override public synchronized long getSize() throws IOException {
            ensureOpen();
            if (contentLength >= 0L) return contentLength;
            RangeResponse response = openRange(0L, 0L);
            try (InputStream input = response.input) {
                int firstByte = input.read();
                if (firstByte < 0) throw new IOException("empty MP4 range");
                bytesRead++;
                contentLength = response.total;
                return contentLength;
            } finally {
                response.close();
            }
        }

        @Override public synchronized int readAt(long offset, byte[] buffer,
                                                  int bufferOffset, int size)
                throws IOException {
            ensureOpen();
            if (offset < 0L || size < 0 || buffer == null || bufferOffset < 0
                    || bufferOffset > buffer.length || size > buffer.length - bufferOffset)
                throw new IOException("invalid extractor range");
            if (size == 0) return 0;
            long total = getSize();
            if (offset >= total) return -1;
            int copied = 0;
            while (copied < size && offset + copied < total) {
                long position = offset + copied;
                if (cacheStart < 0L || position < cacheStart
                        || position >= cacheStart + cacheLength) {
                    fetchCacheBlock(position, total);
                }
                int inCache = (int) (position - cacheStart);
                int available = cacheLength - inCache;
                if (available <= 0) break;
                int count = Math.min(size - copied, available);
                System.arraycopy(cache, inCache, buffer, bufferOffset + copied, count);
                copied += count;
            }
            if (copied == 0 && offset < total) throw new IOException("empty media range");
            return copied;
        }

        private void fetchCacheBlock(long position, long total) throws IOException {
            cacheStart = (position / CACHE_BLOCK_BYTES) * CACHE_BLOCK_BYTES;
            long end = Math.min(total - 1L, cacheStart + CACHE_BLOCK_BYTES - 1L);
            int expected = (int) (end - cacheStart + 1L);
            if (bytesRead + expected > MAX_TOTAL_RANGE_BYTES)
                throw new IOException("MP4 metadata probe byte budget exceeded");
            RangeResponse response = openRange(cacheStart, end);
            int copied = 0;
            try (InputStream input = response.input) {
                while (copied < expected) {
                    int read = input.read(cache, copied, expected - copied);
                    if (read < 0) break;
                    copied += read;
                }
            } finally {
                response.close();
            }
            if (copied <= 0) throw new IOException("empty MP4 cache block");
            cacheLength = copied;
            bytesRead += copied;
        }

        private RangeResponse openRange(long start, long end) throws IOException {
            Socket socket = null;
            try {
                if (requestCount >= MAX_RANGE_REQUESTS)
                    throw new IOException("MP4 metadata probe request budget exceeded");
                requestCount++;
                socket = new Socket();
                socket.connect(new InetSocketAddress(routeUrl.getHost(), routeUrl.getPort()),
                        5_000);
                socket.setSoTimeout(15_000);
                BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream());
                BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
                String request = "GET " + routeUrl.getFile() + " HTTP/1.1\r\nHost: 127.0.0.1:"
                        + routeUrl.getPort() + "\r\nRange: bytes=" + start + "-" + end
                        + "\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n";
                output.write(request.getBytes(StandardCharsets.US_ASCII));
                output.flush();
                String statusLine = readAsciiLine(input);
                if (statusLine == null) throw new IOException("empty media proxy response");
                String[] statusFields = statusLine.split(" ", 3);
                int status = statusFields.length >= 2
                        ? Integer.parseInt(statusFields[1]) : -1;
                String contentRange = null;
                String line;
                while ((line = readAsciiLine(input)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0 && "content-range".equalsIgnoreCase(
                            line.substring(0, colon).trim()))
                        contentRange = line.substring(colon + 1).trim();
                }
                if (status != 206)
                    throw new IOException("media range status rejected");
                Matcher matcher = CONTENT_RANGE.matcher(
                        contentRange == null ? "" : contentRange);
                if (!matcher.matches() || Long.parseLong(matcher.group(1)) != start)
                    throw new IOException("media range response mismatched");
                long responseEnd = Long.parseLong(matcher.group(2));
                long responseTotal = Long.parseLong(matcher.group(3));
                if (responseEnd < start || responseTotal <= responseEnd
                        || (contentLength >= 0L && responseTotal != contentLength))
                    throw new IOException("media range length invalid");
                return new RangeResponse(socket, input, responseTotal);
            } catch (IOException | RuntimeException error) {
                if (socket != null) try { socket.close(); } catch (IOException ignored) { }
                if (error instanceof IOException) throw (IOException) error;
                throw new IOException("media range request failed", error);
            }
        }

        private void ensureOpen() throws IOException {
            if (closed) throw new IOException("media source closed");
        }

        @Override public synchronized void close() { closed = true; }

        private static String readAsciiLine(InputStream input) throws IOException {
            StringBuilder line = new StringBuilder();
            int value;
            while ((value = input.read()) != -1) {
                if (value == '\n') break;
                if (value != '\r') {
                    if (line.length() >= 8192) throw new IOException("proxy header too long");
                    line.append((char) value);
                }
            }
            return value == -1 && line.length() == 0 ? null : line.toString();
        }
    }

    private static final class RangeResponse {
        final Socket socket;
        final InputStream input;
        final long total;
        RangeResponse(Socket socket, InputStream input, long total) {
            this.socket = socket;
            this.input = input;
            this.total = total;
        }
        void close() {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }
}
