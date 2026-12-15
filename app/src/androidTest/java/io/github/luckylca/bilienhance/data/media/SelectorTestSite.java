package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import org.json.JSONObject;
import org.junit.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public final class SelectorTestSite implements AutoCloseable {
        public volatile boolean blockPlayer;
        public volatile boolean nativeRange;
        public volatile boolean hls;
        public volatile int hlsSegmentStatus = 200;
        public final CountDownLatch playerRequested = new CountDownLatch(1);
        public final CountDownLatch releasePlayer = new CountDownLatch(1);
        final ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        public final AtomicInteger searches = new AtomicInteger(), details = new AtomicInteger();
        public final AtomicInteger players = new AtomicInteger(), media = new AtomicInteger();
        public final AtomicInteger manifests = new AtomicInteger();
        public volatile int episodes = 1;
        public volatile int channelCopies = 1;
        public int searchInterval;
        public String userAgent = "";
        public String videoUserAgent = "";
        public String sourceId = "haixing-dongman";
        public String sourceGroup = "css1";
        public String subjectTitle = "Fixture";
        public boolean exactSearch;

        public SelectorTestSite() throws IOException {
            worker.execute(() -> {
                while (!server.isClosed()) try (Socket socket = server.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    String request = in.readLine();
                    String range = "";
                    for (String line; (line = in.readLine()) != null && !line.isEmpty();) {
                        if (line.toLowerCase(Locale.ROOT).startsWith("range:")) range = line.substring(6).trim();
                    }
                    if (nativeRange && request.contains(" /media.mp4 ")) {
                        media.incrementAndGet();
                        int total = 200_000, start = 0, end = total - 1;
                        if (range.startsWith("bytes=")) {
                            String[] limits = range.substring(6).split("-", -1);
                            start = Integer.parseInt(limits[0]);
                            if (!limits[1].isEmpty()) end = Math.min(end, Integer.parseInt(limits[1]));
                        }
                        byte[] payload = new byte[end - start + 1];
                        byte[] magic = {0,0,0,24,'f','t','y','p','i','s','o','m'};
                        for (int i = 0; i < magic.length; i++) if (i >= start && i <= end) payload[i-start] = magic[i];
                        socket.getOutputStream().write(("HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\nContent-Range: bytes "
                                + start + "-" + end + "/" + total + "\r\nContent-Length: " + payload.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        socket.getOutputStream().write(payload);
                        continue;
                    }
                    String body;
                    if (request.contains(" /search?")) {
                        searches.incrementAndGet();
                        String query = URLDecoder.decode(request.split(" ")[1].split("q=", 2)[1], "UTF-8");
                        body = exactSearch && !subjectTitle.equals(query) ? "<html></html>"
                                : "<a class='entry' href='/subject/one'>" + subjectTitle + "</a>";
                    } else if (request.contains(" /subject/one ")) {
                        details.incrementAndGet(); StringBuilder rows = new StringBuilder();
                        for (int channel = 1; channel <= channelCopies; channel++) {
                            rows.append("<span class='channel'>Line").append(channel).append("</span><div class='episodes'>");
                            for (int index = 1; index <= episodes; index++)
                                rows.append("<a href='/play/").append(index).append("'>第").append(index).append("集</a>");
                            rows.append("</div>");
                        }
                        body = rows.toString();
                    } else if (request.contains(" /play/")) {
                        players.incrementAndGet();
                        playerRequested.countDown();
                        if (blockPlayer) releasePlayer.await(10, TimeUnit.SECONDS);
                        body = "<video src='" + base() + (hls ? "/index.m3u8" : "/media.mp4") + "'></video>";
                    } else if (hls && request.contains(" /index.m3u8 ")) {
                        manifests.incrementAndGet();
                        body = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\n"
                                + base() + "/segment.ts\n#EXT-X-ENDLIST\n";
                    } else if (hls && request.contains(" /segment.ts ")) {
                        media.incrementAndGet();
                        byte[] payload = new byte[188 * 20];
                        for (int i = 0; i < payload.length; i += 188) payload[i] = 0x47;
                        socket.getOutputStream().write(("HTTP/1.1 " + hlsSegmentStatus + " Test\r\nContent-Length: "
                                + payload.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        socket.getOutputStream().write(payload);
                        continue;
                    } else { media.incrementAndGet(); body = "unexpected media preflight"; }
                    byte[] data = body.getBytes(StandardCharsets.UTF_8);
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                            + data.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().write(data);
                } catch (Exception ignored) { }
            });
        }

        public String base() { return "http://127.0.0.1:" + server.getLocalPort(); }

        public AnimekoDefaultMediaSources.SourceConfig config() throws Exception {
            JSONObject search = new JSONObject().put("searchUrl", base() + "/search?q={keyword}")
                    .put("requestInterval", searchInterval)
                    .put("autoMatch", new JSONObject().put("searchUseOnlyFirstWord", !exactSearch))
                    .put("userAgent", userAgent)
                    .put("subjectFormatId", "a").put("channelFormatId", channelCopies > 1 ? "index-grouped" : "no-channel")
                    .put("selectorChannelFormatFlattened", new JSONObject().put("selectChannelNames", ".channel")
                            .put("selectEpisodeLists", ".episodes").put("selectEpisodesFromList", "a")
                            .put("matchEpisodeSortFromName", "第\\s*(?<ep>\\d+)"))
                    .put("selectorSubjectFormatA", new JSONObject().put("selectLists", "a.entry"))
                    .put("selectorChannelFormatNoChannel", new JSONObject().put("selectEpisodes", ".episodes a")
                            .put("matchEpisodeSortFromName", "第\\s*(?<ep>\\d+)"))
                    .put("matchVideo", new JSONObject().put("matchVideoUrl", hls ? "\\.m3u8(?:\\?.*)?$" : "\\.mp4(?:\\?.*)?$")
                            .put("addHeadersToVideo", new JSONObject().put("userAgent", videoUserAgent)));
            JSONObject source = new JSONObject().put("id", sourceId).put("factoryId", "web-selector")
                    .put("version", 2).put("arguments", new JSONObject().put("name", "Fixture").put("searchConfig", search));
            String feed = new JSONObject().put("mediaSources", new org.json.JSONArray().put(source)).toString();
            return AnimekoDefaultMediaSources.parseFeed(sourceGroup, feed.getBytes(StandardCharsets.UTF_8)).get(0);
        }

    public static SourceEpisodeRequest request(int lastEpisode) {
        CatalogIdentity subject = CatalogIdentity.fromSource("animeko", "subject", "900000001");
        CatalogModels.Subject info = new CatalogModels.Subject(subject, "Fixture", "", "", "", "", "", 2, 2, 0);
        List<CatalogModels.Episode> rows = new ArrayList<>();
        Map<String, Integer> numbers = new HashMap<>();
        for (int index = 1; index <= lastEpisode; index++) {
            CatalogModels.Episode row = new CatalogModels.Episode(
                    CatalogIdentity.fromSource("animeko", "episode", "90000000" + index),
                    subject, 0, index, "", "", "", "2025-01-01", "", 0);
            rows.add(row);
            numbers.put(row.identity.remoteKey, index);
        }
        return new SourceEpisodeRequest(info, rows.get(rows.size() - 1), lastEpisode, rows,
                numbers, new LinkedHashSet<>(), false);
    }

        @Override public void close() throws IOException { releasePlayer.countDown(); server.close(); worker.shutdownNow(); }
    }
