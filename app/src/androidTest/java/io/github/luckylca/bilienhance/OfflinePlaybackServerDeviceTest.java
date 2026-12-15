package io.github.luckylca.bilienhance;

import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public final class OfflinePlaybackServerDeviceTest {
    @Test public void playerCanReadAndSeekLocalBytesWithoutAnOrigin() throws Exception {
        File root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "offline-http").toFile();
        File media = new File(root, "original/0.blv"); assertTrue(media.getParentFile().mkdirs());
        byte[] expected = new byte[65537]; new Random(718).nextBytes(expected); Files.write(media.toPath(), expected);
        String url = OfflinePlaybackServer.open(root, "mp4");
        try {
            HttpURLConnection all = (HttpURLConnection) new URL(url).openConnection();
            assertEquals(200, all.getResponseCode()); assertArrayEquals(expected, read(all));
            HttpURLConnection range = (HttpURLConnection) new URL(url).openConnection(); range.setRequestProperty("Range", "bytes=317-1023");
            assertEquals(206, range.getResponseCode()); assertEquals("bytes 317-1023/65537", range.getHeaderField("Content-Range"));
            assertArrayEquals(Arrays.copyOfRange(expected, 317, 1024), read(range));
            HttpURLConnection invalid = (HttpURLConnection) new URL(url).openConnection(); invalid.setRequestProperty("Range", "bytes=65537-");
            assertEquals(416, invalid.getResponseCode()); invalid.disconnect();
            HttpURLConnection head = (HttpURLConnection) new URL(url).openConnection(); head.setRequestMethod("HEAD");
            assertEquals(65537, head.getContentLengthLong()); assertEquals(-1, head.getInputStream().read()); head.disconnect();
        } finally { media.delete(); media.getParentFile().delete(); root.delete(); }
    }
    @Test public void hlsManifestAndOnlyItsIndexedFilesAreExposed() throws Exception {
        File root = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir().toPath(), "offline-hls").toFile();
        File manifest = new File(root, "index.m3u8");
        byte[] content = "#EXTM3U\n#EXTINF:1,\noriginal/0.blv\n#EXT-X-ENDLIST\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(manifest.toPath(), content);
        String url = OfflinePlaybackServer.open(root, "m3u8");
        try {
            assertArrayEquals(content, read((HttpURLConnection) new URL(url).openConnection()));
            for (String suffix : new String[]{"bcf-plan.json", "../index.m3u8", "original/0.blv.complete"}) {
                HttpURLConnection denied = (HttpURLConnection) new URL(url.substring(0, url.lastIndexOf('/') + 1) + suffix).openConnection();
                denied.setReadTimeout(2000);
                try { assertEquals(-1, denied.getResponseCode()); } catch (IOException expected) { }
                finally { denied.disconnect(); }
            }
        } finally { manifest.delete(); root.delete(); }
    }
    private static byte[] read(HttpURLConnection c) throws Exception {
        try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] b = new byte[8192]; int n; while ((n = in.read(b)) >= 0) out.write(b, 0, n); return out.toByteArray();
        } finally { c.disconnect(); }
    }
}
