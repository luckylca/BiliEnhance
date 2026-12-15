package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.os.CancellationSignal;
import org.junit.Test;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Local HTTP requests exercise the same JSON adapter used by the catalog process. */
public final class JsonApiMetadataCacheDeviceTest {
    @Test public void repeatsUseMetadataCacheButChangedRulesAndCancellationDoNot() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket()) {
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            worker.submit(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5000);
                        BufferedReader in = new BufferedReader(new InputStreamReader(
                                socket.getInputStream(), StandardCharsets.US_ASCII));
                        for (String line; (line = in.readLine()) != null && !line.isEmpty();) { }
                        requests.incrementAndGet();
                        byte[] body = "{\"items\":[{\"id\":\"a\",\"name\":\"Fixture\"}]}"
                                .getBytes(StandardCharsets.UTF_8);
                        OutputStream out = socket.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                    } catch (Exception ignored) { }
                }
            });
            AnimekoJsonApiAdapter first = new AnimekoJsonApiAdapter(source(server.getLocalPort(), 60000));
            assertEquals("Fixture", first.searchSubjects("first", null).get(0).name);
            assertEquals("Fixture", first.searchSubjects("first", null).get(0).name);
            assertEquals(1, requests.get());
            first.searchSubjects("second", null);
            assertEquals(2, requests.get());
            CancellationSignal cancelled = new CancellationSignal();
            cancelled.cancel();
            try {
                first.searchSubjects("first", cancelled);
                fail("cancelled request served from cache");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("cancel"));
            }
            AnimekoJsonApiAdapter changed = new AnimekoJsonApiAdapter(source(server.getLocalPort(), 0));
            changed.searchSubjects("first", null);
            changed.searchSubjects("first", null);
            assertEquals(4, requests.get());
        } finally {
            worker.shutdownNow();
        }
    }

    private static AnimekoDefaultMediaSources.SourceConfig source(int port, int ttl) throws Exception {
        String json = "{\"mediaSources\":[{\"id\":\"xifan-dongman-next\",\"factoryId\":\"json-api\","
                + "\"version\":1,\"arguments\":{\"name\":\"fixture\",\"searchConfig\":{"
                + "\"baseUrl\":\"http://127.0.0.1:" + port + "\",\"searchCacheTtl\":" + ttl + ","
                + "\"search\":{\"request\":{\"url\":\"/search?q={keyword}\"},"
                + "\"selectItems\":\"$.items[*]\",\"selectName\":\"$.name\",\"selectId\":\"$.id\","
                + "\"subjectUrlTemplate\":\"/subject/{id}\"}}}}]}";
        return AnimekoDefaultMediaSources.parseFeed("css1", json.getBytes(StandardCharsets.UTF_8)).get(0);
    }
}
