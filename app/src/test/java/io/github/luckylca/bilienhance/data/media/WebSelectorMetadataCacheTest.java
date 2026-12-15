package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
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
import org.junit.Test;

/** Real local HTTP responses, using the same web-selector parser as the catalog process. */
public final class WebSelectorMetadataCacheTest {
    @Test public void reusesOnlySuccessfulMetadataFromTheSameSourceRevision() throws Exception {
        AtomicInteger searches = new AtomicInteger();
        AtomicInteger episodes = new AtomicInteger();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket()) {
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            worker.submit(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5000);
                        BufferedReader in = new BufferedReader(new InputStreamReader(
                                socket.getInputStream(), StandardCharsets.US_ASCII));
                        String request = in.readLine();
                        for (String line; (line = in.readLine()) != null && !line.isEmpty();) { }
                        boolean search = request != null && request.startsWith("GET /search?");
                        if (search) searches.incrementAndGet(); else episodes.incrementAndGet();
                        String html = search ? "<a class='entry' href='/subject/one'>Fixture</a>"
                                : "<div class='episodes'><a href='/play/one'>第1集</a></div>";
                        byte[] body = html.getBytes(StandardCharsets.UTF_8);
                        OutputStream out = socket.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                    } catch (Exception ignored) { }
                }
            });
            AnimekoWebSelectorAdapter first = new AnimekoWebSelectorAdapter(source(server.getLocalPort(), "one"));
            AnimekoWebSelectorAdapter second = new AnimekoWebSelectorAdapter(source(server.getLocalPort(), "one"));
            AnimekoWebSelectorAdapter.SourceSubject subject = first.searchSubjects("fixture", null).get(0);
            assertEquals("Fixture", second.searchSubjects("fixture", null).get(0).name);
            assertEquals(1, searches.get());
            assertEquals(1, first.listEpisodes(subject, null).size());
            assertEquals(1, second.listEpisodes(subject, null).size());
            assertEquals(1, episodes.get());
            AnimekoWebSelectorAdapter changed = new AnimekoWebSelectorAdapter(source(server.getLocalPort(), "two"));
            AnimekoWebSelectorAdapter.SourceSubject changedSubject = changed.searchSubjects("fixture", null).get(0);
            assertEquals(1, changed.listEpisodes(changedSubject, null).size());
            assertEquals(2, searches.get());
            assertEquals(2, episodes.get());
        } finally {
            worker.shutdownNow();
        }
    }

    @Test public void failedSearchIsRetriedInsteadOfCachedAsEmpty() throws Exception {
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
                        boolean failed = requests.incrementAndGet() == 1;
                        byte[] body = (failed ? "" : "<a class='entry' href='/subject/one'>Fixture</a>")
                                .getBytes(StandardCharsets.UTF_8);
                        OutputStream out = socket.getOutputStream();
                        out.write(("HTTP/1.1 " + (failed ? "503 Service Unavailable" : "200 OK")
                                + "\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                    } catch (Exception ignored) { }
                }
            });
            AnimekoWebSelectorAdapter adapter = new AnimekoWebSelectorAdapter(source(server.getLocalPort(), "retry"));
            try {
                adapter.searchSubjects("fixture", null);
                fail("HTTP failure must be reported");
            } catch (AnimekoWebSelectorAdapter.SourceHttpException expected) {
                assertEquals(503, expected.statusCode);
            }
            assertEquals(1, adapter.searchSubjects("fixture", null).size());
            assertEquals(1, adapter.searchSubjects("fixture", null).size());
            assertEquals(2, requests.get());
        } finally {
            worker.shutdownNow();
        }
    }

    private static AnimekoDefaultMediaSources.SourceConfig source(int port, String name) throws Exception {
        String feed = "{\"mediaSources\":[{\"id\":\"test-selector-cache\","
                + "\"factoryId\":\"web-selector\",\"version\":2,\"arguments\":{\"name\":\""
                + name + "\",\"searchConfig\":{\"searchUrl\":\"http://127.0.0.1:"
                + port + "/search?q={keyword}\",\"subjectFormatId\":\"a\","
                + "\"channelFormatId\":\"no-channel\",\"selectorSubjectFormatA\":{"
                + "\"selectLists\":\"a.entry\"},\"selectorChannelFormatNoChannel\":{"
                + "\"selectEpisodes\":\".episodes a\","
                + "\"matchEpisodeSortFromName\":\"第\\\\s*(?<ep>\\\\d+)\"}}}}]}";
        return AnimekoDefaultMediaSources.parseFeed("css1", feed.getBytes(StandardCharsets.UTF_8)).get(0);
    }
}
