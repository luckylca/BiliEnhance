package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import org.junit.Test;
import static org.junit.Assert.*;

public final class OfflineDownloadStoreDeviceTest {
    private static final String SOURCE = "animeko-source:css1:2k-dongman";
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    @Test public void encryptedResumeUsesThePinnedKeyWithoutReturningItToBili() throws Exception {
        try (Origin origin = new Origin()) {
            origin.encrypted = true;
            CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "offline-" + UUID.randomUUID());
            CatalogIdentity episode = CatalogIdentity.fromSource("animeko", "episode", "1");
            String key = OfflineCacheIdentity.key(subject, episode);
            String route = AuthorizedMediaProxy.createHlsRoute(SOURCE, "fixture", "key", origin.url("index.m3u8"), "", "", "");
            try {
                OfflineDownloadStore store = new OfflineDownloadStore(context);
                String plan = store.create(subject, episode, route, "m3u8", 1000, 0).getString("offline_plan");
                assertFalse(plan.contains("keyBytes")); assertFalse(plan.contains("/secret-key"));
                AuthorizedMediaProxy.releaseRoute(route); origin.failKey = true;
                JSONObject restored = new JSONObject(store.existing(key).getString("offline_plan"));
                HttpURLConnection media = (HttpURLConnection) new URL(restored.getJSONArray("assets").getJSONObject(0).getString("url")).openConnection();
                assertArrayEquals(origin.segment, read(media));
            } finally {
                AuthorizedMediaProxy.releaseRoute(route);
                Files.deleteIfExists(new File(context.getFilesDir(), "offline-source-plans/" + key + ".json").toPath());
            }
        }
    }
    @Test public void pinnedHlsSurvivesRouteReleaseWithoutLeakingSourceHeaders() throws Exception {
        try (Origin origin = new Origin()) {
            CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "offline-" + UUID.randomUUID());
            CatalogIdentity episode = CatalogIdentity.fromSource("animeko", "episode", "1");
            String route = AuthorizedMediaProxy.createHlsRoute(SOURCE, "fixture", "offline", origin.url("index.m3u8"),
                    "offline-test", "https://source.example/", "source-only-marker=1");
            String key = OfflineCacheIdentity.key(subject, episode);
            try {
                OfflineDownloadStore store = new OfflineDownloadStore(context);
                String plan = store.create(subject, episode, route, "m3u8", 2000, 0).getString("offline_plan");
                assertFalse(plan.contains("source-only-marker")); assertFalse(plan.contains("source.example"));
                JSONObject data = new JSONObject(plan);
                assertEquals(1, data.getJSONArray("assets").length());
                assertEquals(2, data.getString("manifest").split("original/0.blv", -1).length - 1);
                assertFalse(data.getString("manifest").contains("http"));
                AuthorizedMediaProxy.releaseRoute(route);
                JSONObject restored = new JSONObject(new OfflineDownloadStore(context).existing(key).getString("offline_plan"));
                String media = restored.getJSONArray("assets").getJSONObject(0).getString("url");
                HttpURLConnection connection = (HttpURLConnection) new URL(media).openConnection(); connection.setRequestProperty("Range", "bytes=0-");
                assertArrayEquals(origin.segment, read(connection));
                assertTrue(origin.sourceCookieSeen);
                assertEquals(data.getString("manifest"), restored.getString("manifest"));
            } finally {
                AuthorizedMediaProxy.releaseRoute(route);
                Files.deleteIfExists(new File(context.getFilesDir(), "offline-source-plans/" + key + ".json").toPath());
            }
        }
    }
    @Test public void livePlaylistsFailBeforeCreatingAnOfflineRecord() throws Exception {
        try (Origin origin = new Origin()) {
            origin.live = true;
            String route = AuthorizedMediaProxy.createHlsRoute(SOURCE, "fixture", "live", origin.url("index.m3u8"), "", "", "");
            CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "offline-" + UUID.randomUUID());
            CatalogIdentity episode = CatalogIdentity.fromSource("animeko", "episode", "1");
            OfflineDownloadStore store = new OfflineDownloadStore(context);
            try {
                try { store.create(subject, episode, route, "m3u8", 2000, 0); fail("live playlist cached"); }
                catch (IOException expected) { }
                assertNull(store.existing(OfflineCacheIdentity.key(subject, episode)));
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }
    private static byte[] read(HttpURLConnection c) throws Exception {
        c.setReadTimeout(5000);
        try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] b = new byte[8192]; int n; while ((n = in.read(b)) >= 0) out.write(b, 0, n); return out.toByteArray();
        } finally { c.disconnect(); }
    }
    private static final class Origin implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        final ExecutorService work = Executors.newCachedThreadPool();
        final byte[] segment = new byte[188 * 20]; volatile boolean live, sourceCookieSeen, encrypted, failKey;
        Origin() throws Exception {
            new Random(17).nextBytes(segment); for (int i = 0; i < segment.length; i += 188) segment[i] = 0x47;
            work.execute(() -> { while (!server.isClosed()) try { Socket s = server.accept(); work.execute(() -> serve(s)); } catch (IOException ignored) { } });
        }
        String url(String path) { return "http://127.0.0.1:" + server.getLocalPort() + "/" + path; }
        void serve(Socket socket) {
            try (Socket s = socket) {
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                String first = in.readLine(), line; String range = null;
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    if (line.startsWith("Cookie:") && line.contains("source-only-marker")) sourceCookieSeen = true;
                    if (line.startsWith("Range:")) range = line.substring(6).trim();
                }
                boolean playlist = first.contains("index.m3u8"), key = first.contains("secret-key");
                if (key && failKey) { s.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII)); return; }
                byte[] body = playlist ? ("#EXTM3U\n#EXT-X-TARGETDURATION:1\n"
                        + (encrypted ? "#EXT-X-KEY:METHOD=AES-128,URI=\"secret-key\",IV=0x00000000000000000000000000000000\n" : "")
                        + "#EXTINF:1,\nsegment.ts\n" + (encrypted ? "" : "#EXTINF:1,\nsegment.ts\n")
                        + (live ? "" : "#EXT-X-ENDLIST\n")).getBytes(StandardCharsets.UTF_8) : segment;
                if (key) body = new byte[16];
                else if (!playlist && encrypted) {
                    javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
                    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(new byte[16], "AES"), new javax.crypto.spec.IvParameterSpec(new byte[16]));
                    body = cipher.doFinal(segment);
                }
                int start = 0, end = body.length - 1;
                if (range != null) { String[] values = range.substring(6).split("-", -1); start = Integer.parseInt(values[0]); if (!values[1].isEmpty()) end = Math.min(end, Integer.parseInt(values[1])); }
                String headers = "HTTP/1.1 " + (range == null ? "200 OK" : "206 Partial Content") + "\r\nContent-Length: " + (end - start + 1)
                        + "\r\nContent-Type: " + (playlist ? "application/vnd.apple.mpegurl" : "video/mp2t") + "\r\nConnection: close\r\n"
                        + (range == null ? "" : "Content-Range: bytes " + start + "-" + end + "/" + body.length + "\r\n") + "\r\n";
                s.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII)); s.getOutputStream().write(body, start, end - start + 1);
            } catch (Exception ignored) { }
        }
        @Override public void close() throws Exception { server.close(); work.shutdownNow(); }
    }
}
