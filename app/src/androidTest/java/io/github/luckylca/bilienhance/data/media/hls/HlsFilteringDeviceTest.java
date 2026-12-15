package io.github.luckylca.bilienhance.data.media.hls;

import android.net.Uri;
import android.os.SystemClock;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist;
import org.junit.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

@OptIn(markerClass = UnstableApi.class)
public final class HlsFilteringDeviceTest {
    private static String playlist() {
        return "#EXTM3U\n#EXT-X-TARGETDURATION:20\n#EXTINF:10,\na.ts\n"
                + "#EXT-X-DISCONTINUITY\n#EXTINF:2,\nb.ts\n"
                + "#EXT-X-DISCONTINUITY\n#EXTINF:20,\nc.ts\n#EXT-X-ENDLIST\n";
    }

    @Test public void nativeParserGetsFilteredTimelineAndSourceHeadersOnBoundedRanges() throws Exception {
        try (Site site = new Site(); HlsFilteringSession session = site.session()) {
            HlsMediaPlaylist parsed = parse(session, site, playlist());
            assertEquals(30_000_000, parsed.durationUs);
            assertEquals(2, parsed.segments.size());
            assertEquals("c.ts", parsed.segments.get(1).url);
            assertEquals(3, site.requests.get());
            for (Map<String, String> request : site.headers) {
                assertEquals("bytes=0-2047", request.get("range"));
                assertEquals("FixturePlayerAgent", request.get("user-agent"));
                assertEquals(site.base() + "/play", request.get("referer"));
                assertEquals("quality=1080", request.get("cookie"));
            }
        }
    }

    @Test public void unavailableGroupIsKeptAndReloadDoesNotRepeatProbes() throws Exception {
        try (Site site = new Site(); HlsFilteringSession session = site.session()) {
            site.failAd = true;
            assertEquals(32_000_000, parse(session, site, playlist()).durationUs);
            assertEquals(32_000_000, parse(session, site, playlist()).durationUs);
            assertEquals(3, site.requests.get());
        }
    }

    @Test public void encryptedManifestIsGivenToMedia3WithoutProbingCiphertext() throws Exception {
        try (Site site = new Site(); HlsFilteringSession session = site.session()) {
            String encrypted = playlist().replace("#EXTINF:10,", "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:10,");
            HlsMediaPlaylist parsed = parse(session, site, encrypted);
            assertEquals(32_000_000, parsed.durationUs);
            assertNotNull(parsed.segments.get(0).fullSegmentEncryptionKeyUri);
            assertEquals(0, site.requests.get());
        }
    }

    @Test public void masterPlaylistRemainsUnderTheOfficialVariantSelector() throws Exception {
        try (Site site = new Site(); HlsFilteringSession session = site.session()) {
            String master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=500000\nlow.m3u8\n";
            Object parsed = session.createPlaylistParser().parse(Uri.parse(site.base() + "/master.m3u8"),
                    new ByteArrayInputStream(master.getBytes(StandardCharsets.UTF_8)));
            assertTrue(parsed instanceof HlsMultivariantPlaylist);
            assertEquals(0, site.requests.get());
        }
    }

    @Test public void separateAudioRenditionsNeverGetAnUncoordinatedVideoTimeCut() throws Exception {
        try (Site site = new Site(); HlsFilteringSession session = site.session()) {
            String master = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"a\",DEFAULT=YES,URI=\"audio.m3u8\"\n"
                    + "#EXT-X-STREAM-INF:BANDWIDTH=500000,AUDIO=\"a\"\nvideo.m3u8\n";
            HlsMultivariantPlaylist parsed = (HlsMultivariantPlaylist) session.createPlaylistParser().parse(
                    Uri.parse(site.base() + "/master.m3u8"), new ByteArrayInputStream(master.getBytes(StandardCharsets.UTF_8)));
            HlsMediaPlaylist child = (HlsMediaPlaylist) session.createPlaylistParser(parsed, null).parse(
                    Uri.parse(site.base() + "/video.m3u8"), new ByteArrayInputStream(playlist().getBytes(StandardCharsets.UTF_8)));
            assertEquals(32_000_000, child.durationUs);
            assertEquals(0, site.requests.get());
        }
    }

    @Test public void manifestBeyondFilterBudgetStillReachesTheOfficialParserUnmodified() throws Exception {
        try (Site site = new Site(); HlsFilteringSession session = site.session()) {
            StringBuilder content = new StringBuilder("#EXTM3U\n");
            while (content.length() < 1024 * 1024 + 4096) content.append("# fixture padding without segment data\n");
            content.append(playlist().substring("#EXTM3U\n".length()));
            assertEquals(32_000_000, parse(session, site, content.toString()).durationUs);
            assertEquals(0, site.requests.get());
        }
    }

    @Test public void releasingPlayerSessionStopsWaitingForUnresponsiveProbes() throws Exception {
        ExecutorService parser = Executors.newSingleThreadExecutor();
        try (Site site = new Site(); HlsFilteringSession session = site.session()) {
            site.block = true;
            Future<?> pending = parser.submit(() -> {
                try { parse(session, site, playlist()); }
                catch (IOException error) { throw new CompletionException(error); }
            });
            assertTrue(site.requested.await(3, TimeUnit.SECONDS));
            long started = SystemClock.elapsedRealtime();
            session.close();
            assertThrows(ExecutionException.class, () -> pending.get(1, TimeUnit.SECONDS));
            assertTrue(SystemClock.elapsedRealtime() - started < 1_000);
        } finally { parser.shutdownNow(); }
    }

    private static HlsMediaPlaylist parse(HlsFilteringSession session, Site site, String content) throws IOException {
        return (HlsMediaPlaylist) session.createPlaylistParser().parse(Uri.parse(site.base() + "/folder/index.m3u8"),
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static final class Site implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        final ExecutorService sockets = Executors.newCachedThreadPool();
        final AtomicInteger requests = new AtomicInteger();
        final List<Map<String, String>> headers = new CopyOnWriteArrayList<>();
        final CountDownLatch requested = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile boolean failAd, block;

        Site() throws IOException {
            sockets.execute(() -> {
                while (!server.isClosed()) try {
                    Socket socket = server.accept();
                    sockets.execute(() -> serve(socket));
                } catch (IOException stopped) { break; }
            });
        }
        String base() { return "http://127.0.0.1:" + server.getLocalPort(); }
        HlsFilteringSession session() {
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", "FixturePlayerAgent"); headers.put("Referer", base() + "/play");
            headers.put("Cookie", "quality=1080");
            return new HlsFilteringSession(new DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers), "fixture");
        }
        void serve(Socket socket) {
            try (Socket owned = socket) {
                BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String target = input.readLine();
                Map<String, String> row = new HashMap<>();
                for (String line; (line = input.readLine()) != null && !line.isEmpty();) {
                    int colon = line.indexOf(':');
                    if (colon > 0) row.put(line.substring(0, colon).toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
                }
                headers.add(row); requests.incrementAndGet(); requested.countDown();
                if (block) release.await(10, TimeUnit.SECONDS);
                boolean ad = target.contains("/b.ts ");
                byte[] body = ts(ad ? 1500 : target.contains("/c.ts ") ? 11400 : 1400);
                String status = failAd && ad ? "404 Not Found" : "206 Partial Content";
                String response = "HTTP/1.1 " + status + "\r\nContent-Length: " + body.length
                        + "\r\nContent-Type: video/mp2t\r\nContent-Range: bytes 0-2047/4096\r\nConnection: close\r\n\r\n";
                socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(body);
            } catch (Exception stopped) { }
        }
        @Override public void close() throws IOException { release.countDown(); server.close(); sockets.shutdownNow(); }
    }

    private static byte[] ts(long millis) {
        long ticks = millis * 90;
        byte[] bytes = new byte[2048];
        for (int i = 0; i + 4 < bytes.length; i += 188) { bytes[i] = 0x47; bytes[i + 3] = 0x10; }
        bytes[1] = 0x40; bytes[6] = 1; bytes[7] = (byte) 0xe0;
        bytes[10] = (byte) 0x80; bytes[11] = (byte) 0x80; bytes[12] = 5;
        bytes[13] = (byte) (0x21 | ((ticks >>> 29) & 14)); bytes[14] = (byte) (ticks >>> 22);
        bytes[15] = (byte) (((ticks >>> 14) & 254) | 1); bytes[16] = (byte) (ticks >>> 7);
        bytes[17] = (byte) (((ticks << 1) & 254) | 1);
        return bytes;
    }
}
