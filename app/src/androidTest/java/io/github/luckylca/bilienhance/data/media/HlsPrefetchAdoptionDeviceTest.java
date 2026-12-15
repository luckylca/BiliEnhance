package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.*;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A controlled local transport test; the payload is synthetic and is not video playback. */
public final class HlsPrefetchAdoptionDeviceTest {
    @Test public void foregroundAdoptsAlreadyDownloadingSegment() throws Exception {
        byte[] payload = new byte[4096];
        Arrays.fill(payload, (byte) 71);
        CountDownLatch downloading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch firstPlayerBytes = new CountDownLatch(1);
        AtomicInteger segmentRequests = new AtomicInteger();
        ExecutorService executor = Executors.newCachedThreadPool();
        try (ServerSocket origin = new ServerSocket()) {
            origin.setReuseAddress(true);
            origin.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 18765));
            Future<?> server = executor.submit(() -> {
                while (!origin.isClosed()) {
                    try {
                        Socket client = origin.accept();
                        executor.submit(() -> {
                            try (Socket socket = client) {
                                socket.setSoTimeout(10000);
                                BufferedReader reader = new BufferedReader(new InputStreamReader(
                                        socket.getInputStream(), StandardCharsets.US_ASCII));
                                String first = reader.readLine();
                                for (String line; (line = reader.readLine()) != null && !line.isEmpty();) { }
                                OutputStream out = socket.getOutputStream();
                                if (first != null && first.contains("bbb30.m3u8")) {
                                    byte[] playlist = ("#EXTM3U\n#EXT-X-TARGETDURATION:4\n"
                                            + "#EXTINF:4,\nfirst.ts\n#EXTINF:4,\nsegment.ts\n#EXT-X-ENDLIST\n")
                                            .getBytes(StandardCharsets.UTF_8);
                                    respond(out, playlist);
                                } else if (first != null && first.contains("first.ts")) {
                                    respond(out, payload);
                                } else {
                                    segmentRequests.incrementAndGet();
                                    writeHeader(out, payload.length);
                                    out.write(payload, 0, 1024);
                                    out.flush();
                                    downloading.countDown();
                                    if (release.await(8, TimeUnit.SECONDS)) {
                                        out.write(payload, 1024, payload.length - 1024);
                                        out.flush();
                                    }
                                }
                            } catch (Exception ignored) { }
                        });
                    } catch (Exception closed) { break; }
                }
            });
            String route = AuthorizedMediaProxy.createLicensedTestHlsRoute(
                    CatalogIdentity.fromSource("testmedia", "subject", "big-buck-bunny-cc-by"),
                    CatalogIdentity.fromSource("testmedia", "episode", "big-buck-bunny-30s-hls"));
            String playlist = new String(fetch(route), StandardCharsets.UTF_8);
            java.util.List<String> segments = new java.util.ArrayList<>();
            for (String line : playlist.split("\\n")) if (line.startsWith("http://")) segments.add(line.trim());
            assertEquals(2, segments.size());
            // Lookahead now starts on media demand, so a resume/seek playlist cannot fetch episode start.
            assertArrayEquals(payload, fetch(segments.get(0)));
            String segment = segments.get(1);
            assertNotNull(segment);
            assertTrue("prefetch did not open origin connection", downloading.await(5, TimeUnit.SECONDS));
            final String target = segment;
            Future<byte[]> foreground = executor.submit(() -> fetch(target, firstPlayerBytes));
            String[] parts = new URL(target).getPath().split("/");
            String key = parts[1] + "/" + Integer.parseInt(parts[3].replaceAll("[^0-9].*", ""));
            Field field = AuthorizedMediaProxy.class.getDeclaredField("SEGMENT_PLAYBACK_IN_FLIGHT");
            field.setAccessible(true);
            @SuppressWarnings("unchecked") Set<String> inFlight = (Set<String>) field.get(null);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!inFlight.contains(key) && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue("foreground did not claim the in-flight segment", inFlight.contains(key));
            assertTrue("player must get bytes while the origin is still sending",
                    firstPlayerBytes.await(3, TimeUnit.SECONDS));
            assertFalse("foreground finished before origin released the segment", foreground.isDone());
            release.countDown();
            assertArrayEquals(payload, foreground.get(8, TimeUnit.SECONDS));
            assertEquals("foreground must reuse the already open fetch", 1, segmentRequests.get());
            assertTrue("owned route should be released", AuthorizedMediaProxy.releaseRoute(route));
            try {
                fetch(route);
                fail("released route must not remain playable");
            } catch (java.io.IOException expected) { }
            origin.close();
            server.get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private static void respond(OutputStream output, byte[] body) throws Exception {
        writeHeader(output, body.length);
        output.write(body);
        output.flush();
    }

    private static void writeHeader(OutputStream output, int length) throws Exception {
        output.write(("HTTP/1.1 200 OK\r\nContent-Length: " + length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] fetch(String address) throws Exception {
        return fetch(address, null);
    }

    private static byte[] fetch(String address, CountDownLatch firstBytes) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream result = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                result.write(buffer, 0, count);
                if (firstBytes != null) firstBytes.countDown();
            }
            return result.toByteArray();
        } finally { connection.disconnect(); }
    }
}
