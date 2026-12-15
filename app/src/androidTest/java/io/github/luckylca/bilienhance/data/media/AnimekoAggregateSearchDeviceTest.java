package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;

import androidx.test.platform.app.InstrumentationRegistry;

import io.github.luckylca.bilienhance.data.catalog.AnimekoMediaSourceCatalog;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Local server verifies real aggregate behavior without external source availability. */
public final class AnimekoAggregateSearchDeviceTest {
    @Test public void incompleteEmptyResultsAreErrorsButPartialRowsSurvive() throws Exception {
        ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket()) {
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            serverExecutor.submit(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5000);
                        BufferedReader input = new BufferedReader(new InputStreamReader(
                                socket.getInputStream(), StandardCharsets.US_ASCII));
                        String first = input.readLine();
                        for (String line; (line = input.readLine()) != null && !line.isEmpty();) { }
                        boolean failed = first != null && first.contains("/fail");
                        boolean found = first != null && first.contains("/found");
                        byte[] body = (found ? "<a class='entry' href='/show'>Available</a>"
                                : "<html></html>").getBytes(StandardCharsets.UTF_8);
                        OutputStream out = socket.getOutputStream();
                        out.write(("HTTP/1.1 " + (failed ? "503 Unavailable" : "200 OK")
                                + "\r\nContent-Length: " + body.length
                                + "\r\nConnection: close\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                    } catch (Exception ignored) { }
                }
            });
            Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
            int port = server.getLocalPort();
            try {
                AnimekoMediaSourceCatalog.searchAll(context, sources(port, "fail", "empty"),
                        "fixture-failure", 0, null);
                fail("partial failure was reported as no results");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("incomplete"));
            }
            try {
                AnimekoMediaSourceCatalog.searchAll(context, sources(port, "fail", "fail"),
                        "fixture-all-fail", 0, null);
                fail("all-source failure was reported as no results");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("incomplete"));
            }
            CatalogModels.Page<CatalogModels.Subject> empty = AnimekoMediaSourceCatalog.searchAll(
                    context, sources(port, "empty", "empty"), "fixture-empty", 0, null);
            assertTrue(empty.items.isEmpty());
            assertTrue(empty.totalKnown);
            CatalogModels.Page<CatalogModels.Subject> partial = AnimekoMediaSourceCatalog.searchAll(
                    context, sources(port, "fail", "found"), "fixture-found", 0, null);
            assertEquals(1, partial.items.size());
            assertEquals("Available", partial.items.get(0).title);
            assertFalse(partial.totalKnown);
        } finally {
            serverExecutor.shutdownNow();
        }
    }

    private static List<AnimekoDefaultMediaSources.SourceConfig> sources(int port, String first,
            String second) throws Exception {
        String json = "{\"mediaSources\":[" + entry("senzhiwu-dongman", port, first) + ","
                + entry("jibi-dongman", port, second) + "]}";
        return AnimekoDefaultMediaSources.parseFeed("css1", json.getBytes(StandardCharsets.UTF_8));
    }

    private static String entry(String id, int port, String path) {
        return "{\"id\":\"" + id + "\",\"factoryId\":\"web-selector\",\"version\":2,"
                + "\"arguments\":{\"name\":\"" + id + "\",\"searchConfig\":{"
                + "\"searchUrl\":\"http://127.0.0.1:" + port + "/" + path + "?q={keyword}\","
                + "\"subjectFormatId\":\"a\",\"selectorSubjectFormatA\":{"
                + "\"selectLists\":\"a.entry\"}}}}";
    }
}
