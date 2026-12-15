package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.os.CancellationSignal;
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

public final class WebSelectorMetadataCacheDeviceTest {
    @Test public void cachedMetadataRemainsRevisionScopedAndCancellationAware() throws Exception {
        AtomicInteger searches = new AtomicInteger(), episodes = new AtomicInteger();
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
                        byte[] body = (search ? "<a class='entry' href='/subject/one'>Fixture</a>"
                                : "<div class='episodes'><a href='/play/one'>第1集</a></div>")
                                .getBytes(StandardCharsets.UTF_8);
                        OutputStream out = socket.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.write(body);
                        out.flush();
                    } catch (Exception ignored) { }
                }
            });
            AnimekoWebSelectorAdapter first = new AnimekoWebSelectorAdapter(source(server.getLocalPort(), "one"));
            AnimekoWebSelectorAdapter.SourceSubject subject = first.searchSubjects("fixture", null).get(0);
            assertEquals(1, first.searchSubjects("fixture", null).size());
            assertEquals(1, first.listEpisodes(subject, null).size());
            assertEquals(1, first.listEpisodes(subject, null).size());
            assertEquals(1, searches.get());
            assertEquals(1, episodes.get());
            CancellationSignal cancelled = new CancellationSignal();
            cancelled.cancel();
            try { first.searchSubjects("fixture", cancelled); fail("cancelled search reused cache"); }
            catch (java.io.IOException expected) { assertTrue(expected.getMessage().contains("cancel")); }
            try { first.listEpisodes(subject, cancelled); fail("cancelled episode request reused cache"); }
            catch (java.io.IOException expected) { assertTrue(expected.getMessage().contains("cancel")); }
            AnimekoWebSelectorAdapter changed = new AnimekoWebSelectorAdapter(source(server.getLocalPort(), "two"));
            AnimekoWebSelectorAdapter.SourceSubject changedSubject = changed.searchSubjects("fixture", null).get(0);
            assertEquals(1, changed.listEpisodes(changedSubject, null).size());
            assertEquals(2, searches.get());
            assertEquals(2, episodes.get());
        } finally { worker.shutdownNow(); }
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
