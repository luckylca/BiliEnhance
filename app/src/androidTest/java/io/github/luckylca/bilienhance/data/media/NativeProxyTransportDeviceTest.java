package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

/** Production loopback proxy against a deterministic origin, without public network or Bili hooks. */
public final class NativeProxyTransportDeviceTest {
    private static final String SOURCE = "animeko-source:css1:2k-dongman";

    @Test public void aTransientHlsHeaderDisconnectDoesNotEndThePlayersSegment() throws Exception {
        try (Origin origin = new Origin()) {
            origin.hlsHeaderDisconnects.set(2);
            String route = AuthorizedMediaProxy.createHlsRoute(SOURCE, "fixture", "header-retry",
                    origin.url("index.m3u8"), "", "", "");
            try {
                String segment = mediaUrls(read(route, null))[0];
                assertArrayEquals(origin.segment, read(segment, "bytes=0-"));
                assertTrue("The origin dropped complete HTTP attempts, not a body mid-read",
                        origin.hlsHeaderAttempts.get() >= 3);
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    @Test public void hlsHeaderRetriesStopAtTheBudgetForAnUnreachableSegment() throws Exception {
        try (Origin origin = new Origin()) {
            origin.hlsHeaderDisconnects.set(100);
            String route = AuthorizedMediaProxy.createHlsRoute(SOURCE, "fixture", "header-budget",
                    origin.url("index.m3u8"), "", "", "");
            try {
                String segment = mediaUrls(read(route, null))[0];
                try { read(segment, "bytes=0-"); fail("An unreachable segment unexpectedly succeeded"); }
                catch (IOException expected) { }
                assertEquals("Three logical attempts are the stop-loss", 3, origin.hlsHeaderAttempts.get());
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    @Test public void encryptedOpeningProbeDoesNotWaitForTheWholeSegment() throws Exception {
        try (Origin origin = new Origin()) {
            origin.encryptedOpening = true; origin.ignoreRangeAndBlockTail = true;
            String route = AuthorizedMediaProxy.createHlsRoute(SOURCE, "fixture", "encrypted-probe",
                    origin.url("index.m3u8"), "", "", "");
            ExecutorService reader = Executors.newSingleThreadExecutor();
            try {
                Future<String> container = reader.submit(() -> AuthorizedMediaProxy.probeHlsOpeningSample(route));
                assertTrue(origin.tailWaiting.await(3, TimeUnit.SECONDS));
                assertEquals("mpegts", container.get(1500, TimeUnit.MILLISECONDS));
            } finally { origin.releaseOld.countDown(); reader.shutdownNow(); AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    /** Shared socket fixture for catalog-session ownership regressions. */
    public static void assertCurrentClientSurvivesDiscoveryClose(java.util.function.Consumer<String> closeDiscovery)
            throws Exception {
        try (Origin origin = new Origin()) {
            origin.blockMp4Tail = true;
            String route = AuthorizedMediaProxy.createMp4Route(SOURCE, "fixture", "refresh",
                    origin.url("media.mp4"), "", "", "");
            ExecutorService reader = Executors.newSingleThreadExecutor();
            CountDownLatch prefix = new CountDownLatch(1);
            try {
                Future<byte[]> body = reader.submit(() -> {
                    HttpURLConnection c = connect(route, "bytes=100000-");
                    try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                        byte[] buf = new byte[4096]; int n;
                        while ((n = in.read(buf)) >= 0) {
                            out.write(buf, 0, n); if (out.size() >= 32768) prefix.countDown();
                        }
                        return out.toByteArray();
                    } finally { c.disconnect(); }
                });
                assertTrue(prefix.await(3, TimeUnit.SECONDS));
                closeDiscovery.accept(route);
                origin.releaseOld.countDown();
                assertArrayEquals(Arrays.copyOfRange(origin.mp4, 100_000, origin.mp4.length),
                        body.get(3, TimeUnit.SECONDS));
            } finally { origin.releaseOld.countDown(); reader.shutdownNow(); AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    @Test public void seekDiscardsTheOldPrefetchQueueAndPlaylistDoesNotFetchEpisodeStart() throws Exception {
        try (Origin origin = new Origin()) {
            origin.blockOldSegments = true;
            String route = AuthorizedMediaProxy.createHlsRoute(SOURCE, "fixture", "seek",
                    origin.url("index.m3u8"), "", "", "");
            try {
                String[] assets = mediaUrls(read(route, null));
                assertTrue("Playlist requests must not download the start before a resume seek",
                        origin.segmentRequests.isEmpty());
                assertArrayEquals(origin.segment, read(assets[0], "bytes=0-"));
                assertTrue(origin.oldStarted.await(3, TimeUnit.SECONDS));
                assertArrayEquals(origin.segment, read(assets[19], "bytes=0-"));
                origin.releaseOld.countDown();
                assertTrue("New-position lookahead should run after the two obsolete workers finish",
                        origin.newStarted.await(4, TimeUnit.SECONDS));
                for (int id = 4; id <= 9; id++) assertFalse("Obsolete queued segment " + id,
                        origin.segmentRequests.contains(id));
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    @Test public void ignoredZeroOpenRangeStreamsBeforeTheWholeSegmentArrives() throws Exception {
        try (Origin origin = new Origin()) {
            origin.ignoreRangeAndBlockTail = true;
            String route = AuthorizedMediaProxy.createHlsRoute(SOURCE, "fixture", "stream",
                    origin.url("index.m3u8"), "", "", "");
            try {
                String segment = mediaUrls(read(route, null))[0];
                ExecutorService reader = Executors.newSingleThreadExecutor();
                Future<Integer> first = reader.submit(() -> {
                    HttpURLConnection connection = connect(segment, "bytes=0-");
                    try (InputStream input = connection.getInputStream()) { return input.read(); }
                    finally { connection.disconnect(); }
                });
                try {
                    assertTrue(origin.tailWaiting.await(3, TimeUnit.SECONDS));
                    assertEquals("The proxy must hand out the available prefix before origin EOF",
                            0x47, first.get(1500, TimeUnit.MILLISECONDS).intValue());
                } finally { origin.releaseOld.countDown(); reader.shutdownNow(); }
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    @Test public void mp4KeepsOneContinuousOriginRangeAndPreservesEveryByte() throws Exception {
        try (Origin origin = new Origin()) {
            String route = AuthorizedMediaProxy.createMp4Route(SOURCE, "fixture", "mp4",
                    origin.url("media.mp4"), "", "", "");
            try {
                assertEquals(origin.mp4.length, AuthorizedMediaProxy.probeMp4OpeningRange(route));
                origin.ranges.clear();
                assertArrayEquals(origin.mp4, read(route, "bytes=0-"));
                assertEquals("A continuous read must not reconnect for every 4 MiB", 1, origin.ranges.size());
                assertTrue(origin.ranges.get(0).endsWith("-"));
                origin.ranges.clear();
                assertArrayEquals(Arrays.copyOfRange(origin.mp4, 100_000, origin.mp4.length),
                        read(route, "bytes=100000-"));
                assertEquals(Collections.singletonList("bytes=100000-"), origin.ranges);
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    @Test public void mp4ResumesAnActuallyInterruptedOriginWithoutDuplicatingBytes() throws Exception {
        try (Origin origin = new Origin()) {
            String route = AuthorizedMediaProxy.createMp4Route(SOURCE, "fixture", "resume",
                    origin.url("media.mp4"), "", "", "");
            try {
                origin.truncateOnce.set(true);
                assertArrayEquals(Arrays.copyOfRange(origin.mp4, 100_000, origin.mp4.length),
                        read(route, "bytes=100000-"));
                assertEquals(2, origin.ranges.size());
                assertEquals("bytes=132768-", origin.ranges.get(1));
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    @Test public void retiringPlaybackClosesItsClientButKeepsItsRouteReusable() throws Exception {
        try (Origin origin = new Origin()) {
            origin.blockMp4Tail = true;
            String route = AuthorizedMediaProxy.createMp4Route(SOURCE, "fixture", "retire",
                    origin.url("media.mp4"), "", "", "");
            ExecutorService reader = Executors.newSingleThreadExecutor();
            CountDownLatch prefixRead = new CountDownLatch(1);
            try {
                Future<Long> bytes = reader.submit(() -> {
                    HttpURLConnection c = connect(route, "bytes=100000-");
                    long count = 0;
                    try (InputStream input = c.getInputStream()) {
                        byte[] buffer = new byte[4096]; int n;
                        while ((n = input.read(buffer)) >= 0) {
                            count += n;
                            if (count >= 32768) prefixRead.countDown();
                        }
                    } catch (IOException closed) {
                        if (count < 32768) throw closed;
                    } finally { c.disconnect(); }
                    return count;
                });
                assertTrue(prefixRead.await(3, TimeUnit.SECONDS));
                AuthorizedMediaProxy.suspendPlayback(route);
                assertEquals("Retired client must stop while the origin is still blocked", 32768L,
                        bytes.get(1500, TimeUnit.MILLISECONDS).longValue());
                origin.blockMp4Tail = false; origin.releaseOld.countDown();
                assertArrayEquals(Arrays.copyOfRange(origin.mp4, 100_000, origin.mp4.length),
                        read(route, "bytes=100000-"));
            } finally { origin.releaseOld.countDown(); reader.shutdownNow(); AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    private static HttpURLConnection connect(String url, String range) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3_000); c.setReadTimeout(8_000);
        if (range != null) c.setRequestProperty("Range", range);
        return c;
    }
    private static byte[] read(String url, String range) throws Exception {
        HttpURLConnection c = connect(url, range);
        try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[32 * 1024]; int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally { c.disconnect(); }
    }
    private static String[] mediaUrls(byte[] playlist) {
        return Arrays.stream(new String(playlist, StandardCharsets.UTF_8).split("\\r?\\n"))
                .filter(s -> !s.isEmpty() && !s.startsWith("#")).toArray(String[]::new);
    }

    private static final class Origin implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        final ExecutorService workers = Executors.newCachedThreadPool();
        final byte[] segment = new byte[188 * 400];
        final byte[] mp4 = new byte[5 * 1024 * 1024 + 123];
        final Set<Integer> segmentRequests = ConcurrentHashMap.newKeySet();
        final List<String> ranges = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch oldStarted = new CountDownLatch(2), newStarted = new CountDownLatch(1);
        final CountDownLatch tailWaiting = new CountDownLatch(1), releaseOld = new CountDownLatch(1);
        final AtomicBoolean truncateOnce = new AtomicBoolean();
        final AtomicInteger hlsHeaderDisconnects = new AtomicInteger(), hlsHeaderAttempts = new AtomicInteger();
        volatile boolean blockOldSegments, ignoreRangeAndBlockTail, blockMp4Tail, encryptedOpening;
        Origin() throws Exception {
            new Random(7).nextBytes(mp4);
            System.arraycopy("ftyp".getBytes(StandardCharsets.US_ASCII), 0, mp4, 4, 4);
            for (int i = 0; i < segment.length; i += 188) segment[i] = 0x47;
            workers.execute(() -> {
                while (!server.isClosed()) try {
                    Socket socket = server.accept(); workers.execute(() -> serve(socket));
                } catch (IOException closed) { return; }
            });
        }
        String url(String path) { return "http://127.0.0.1:" + server.getLocalPort() + "/" + path; }
        void serve(Socket socket) {
            try (Socket s = socket) {
                s.setSoTimeout(5000);
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                String path = in.readLine().split(" ")[1], range = null, line;
                while ((line = in.readLine()) != null && !line.isEmpty())
                    if (line.toLowerCase(Locale.ROOT).startsWith("range:")) range = line.substring(6).trim();
                OutputStream out = s.getOutputStream();
                if (path.equals("/index.m3u8")) {
                    StringBuilder list = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n");
                    if (encryptedOpening) list.append("#EXT-X-KEY:METHOD=AES-128,URI=\"").append(url("aes.key")).append("\"\n");
                    for (int i = 1; i <= 30; i++) list.append("#EXTINF:10,\n")
                            .append(url(i + (ignoreRangeAndBlockTail ? ".bin" : ".ts"))).append('\n');
                    byte[] body = list.append("#EXT-X-ENDLIST\n").toString().getBytes(StandardCharsets.UTF_8);
                    head(out, 200, body.length, ""); out.write(body);
                } else if (path.equals("/aes.key")) {
                    head(out, 200, 16, ""); out.write(new byte[16]);
                } else if (path.endsWith(".ts") || path.endsWith(".bin")) {
                    int id = Integer.parseInt(path.substring(1, path.lastIndexOf('.'))); segmentRequests.add(id);
                    if (id == 1) {
                        hlsHeaderAttempts.incrementAndGet();
                        if (hlsHeaderDisconnects.getAndUpdate(value -> Math.max(0, value - 1)) > 0) return;
                    }
                    if (blockOldSegments && (id == 2 || id == 3)) {
                        oldStarted.countDown(); releaseOld.await(10, TimeUnit.SECONDS);
                    }
                    if (id >= 21) newStarted.countDown();
                    byte[] body = segment;
                    if (encryptedOpening) {
                        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
                        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(new byte[16], "AES"),
                                new javax.crypto.spec.IvParameterSpec(new byte[16]));
                        body = cipher.doFinal(segment);
                    }
                    head(out, 200, body.length, "");
                    if (ignoreRangeAndBlockTail) {
                        out.write(body, 0, 4096); out.flush(); tailWaiting.countDown();
                        releaseOld.await(10, TimeUnit.SECONDS); out.write(body, 4096, body.length - 4096);
                    } else out.write(body);
                } else {
                    ranges.add(range == null ? "none" : range);
                    int start = range == null ? 0 : Integer.parseInt(range.substring(6).split("-", -1)[0]);
                    String tail = range == null ? "" : range.substring(range.indexOf('-') + 1);
                    int end = tail.isEmpty() ? mp4.length - 1 : Math.min(mp4.length - 1, Integer.parseInt(tail));
                    head(out, range == null ? 200 : 206, end - start + 1,
                            "Content-Range: bytes " + start + "-" + end + "/" + mp4.length + "\r\n");
                    int count = end - start + 1;
                    if (truncateOnce.compareAndSet(true, false)) count = Math.min(count, 32768);
                    if (blockMp4Tail) {
                        out.write(mp4, start, 32768); out.flush();
                        releaseOld.await(10, TimeUnit.SECONDS);
                        out.write(mp4, start + 32768, count - 32768);
                    } else out.write(mp4, start, count);
                }
                out.flush();
            } catch (Exception ignored) { }
        }
        void head(OutputStream out, int status, int length, String extra) throws Exception {
            out.write(("HTTP/1.1 " + status + " OK\r\nContent-Length: " + length + "\r\n" + extra
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII)); out.flush();
        }
        @Override public void close() throws Exception { releaseOld.countDown(); server.close(); workers.shutdownNow(); }
    }
}
