package io.github.luckylca.bilienhance.data.media;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.junit.Test;
import static org.junit.Assert.*;

public final class SourceMediaTransportDeviceTest {
    @Test public void suffixlessSignedProgressiveKeepsItsHeadersAndReadsOnlyThePrefix() throws Exception {
        byte[] body = new byte[2048];
        System.arraycopy("ftyp".getBytes(StandardCharsets.US_ASCII), 0, body, 4, 4);
        try (Site site = new Site(body)) {
            assertEquals("mp4", SourceMediaTransport.detect(site.url(), "FixtureAgent", "",
                    "quality=1080", null));
            Map<String, String> headers = site.headers.get(2, TimeUnit.SECONDS);
            assertEquals("bytes=0-1023", headers.get("range"));
            assertEquals("FixtureAgent", headers.get("user-agent"));
            assertEquals("quality=1080", headers.get("cookie"));
            assertFalse(headers.containsKey("referer"));
        }
    }

    @Test public void suffixlessPlaylistIsNotMisclassifiedAsProgressive() throws Exception {
        try (Site site = new Site("#EXTM3U\n#EXTINF:10,\nsegment.ts\n".getBytes(StandardCharsets.UTF_8))) {
            assertEquals("m3u8", SourceMediaTransport.detect(site.url(), "", "", "", null));
        }
    }

    @Test public void aMatchedUrlServingHtmlCannotBecomeAPlayableTransport() throws Exception {
        try (Site site = new Site("<html>source error</html>".getBytes(StandardCharsets.UTF_8))) {
            try { SourceMediaTransport.detect(site.url(), "", "", "", null); fail("accepted HTML"); }
            catch (IOException expected) { assertTrue(expected.getMessage().contains("not media")); }
        }
    }

    private static final class Site implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final Future<Map<String, String>> headers;
        Site(byte[] body) throws Exception {
            headers = executor.submit(() -> {
                Map<String, String> values = new HashMap<>();
                try (Socket socket = server.accept()) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    reader.readLine();
                    for (String line; (line = reader.readLine()) != null && !line.isEmpty();) {
                        int colon = line.indexOf(':');
                        values.put(line.substring(0, colon).toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
                    }
                    socket.getOutputStream().write(("HTTP/1.1 206 Partial Content\r\nContent-Length: "
                            + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().write(body);
                }
                return values;
            });
        }
        String url() { return "http://127.0.0.1:" + server.getLocalPort() + "/signed-resource?token=fixture"; }
        public void close() throws Exception { server.close(); executor.shutdownNow(); }
    }
}
