package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

public final class AnimekoWebSelectorAdapterTest {
    @Test public void configuredVideoMatcherRejectsNonmatchingMediaExtensions() {
        java.util.regex.Pattern matcher = java.util.regex.Pattern.compile("\\.m3u8(?:\\?.*)?$");
        assertEquals("https://cdn.example/video.m3u8?token=1",
                AnimekoWebSelectorAdapter.matchingMediaUrl(
                        "https://cdn.example/video.m3u8?token=1", matcher));
        assertEquals("", AnimekoWebSelectorAdapter.matchingMediaUrl(
                "https://cdn.example/video.mp4", matcher));
    }

    @Test
    public void readsExplicitYearLinkFromHaixingDetail() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig source = sourceConfig();
        AnimekoWebSelectorAdapter.SourceSubject subject = AnimekoWebSelectorAdapter.parseSearchSubjects(
                source, "https://source.example/search", "<div class='results'><div class='card'>"
                        + "<a class='entry' href='/detail'>Anime</a></div></div>").get(0);
        String detail = "<div class='area'><div class='fire l'><div class='rate r'><div class='sinfo'>"
                + "<span><label>上映:</label><a href='/list/?year=2019'>2019</a>-01-12</span>"
                + "</div></div></div></div>";
        assertEquals("2019", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, subject.url, detail).releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, subject.url,
                detail.replace("上映", "更新")).releaseYear);
    }

    @Test
    public void bundledCss1WebSelectorDefinitionsAreRunnableMetadataAndAuthorizedByIdentity()
            throws Exception {
        byte[] feed = Files.readAllBytes(Paths.get(
                "src/main/assets/animeko-default-sources/css1.json"));
        List<AnimekoDefaultMediaSources.SourceConfig> sources =
                AnimekoDefaultMediaSources.parseFeed("css1", feed);
        int webSelectors = 0;
        for (AnimekoDefaultMediaSources.SourceConfig source : sources) {
            if (!"web-selector".equals(source.factoryId)) continue;
            webSelectors++;
            assertTrue(source.id, MediaPlaybackAuthorization.isAuthorized(
                    source.stableKey(), "subject-key", "episode-key"));
            assertTrue(source.id, new AnimekoWebSelectorAdapter(source) != null);
        }
        assertEquals(23, webSelectors);
    }

    @Test
    public void htmlSearchAndEpisodeSelectorsPreserveSourceAndEpisodeIdentity() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig source = sourceConfig();
        List<AnimekoWebSelectorAdapter.SourceSubject> subjects =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://source.example/search?q=Example", "<div class=\"results\">"
                                + "<div class=\"card\"><a class=\"entry\" href=\"/show/abc\" "
                                + "title=\"Example Anime\"><img src=\"/images/abc.jpg\">"
                                + "ignored</a></div></div>");

        assertEquals(1, subjects.size());
        AnimekoWebSelectorAdapter.SourceSubject subject = subjects.get(0);
        assertEquals("Example Anime", subject.name);
        assertEquals("https://source.example/show/abc", subject.url);
        assertEquals("https://source.example/images/abc.jpg", subject.coverUrl);
        assertTrue(subject.remoteId.startsWith("urlsha256:"));

        List<AnimekoWebSelectorAdapter.SourceEpisode> episodes =
                AnimekoWebSelectorAdapter.parseEpisodes(source, subject.url,
                        "<div class=\"episodes\"><a href=\"/play/1\">第1话 冒险开始</a>"
                                + "<a href=\"/play/2\">第2话 启程</a></div>",
                        new JSONObject(source.argumentsJson).getJSONObject("searchConfig"),
                        subject);
        assertEquals(2, episodes.size());
        assertEquals(1.0, episodes.get(0).sort, 0.0001);
        assertEquals("https://source.example/play/1", episodes.get(0).url);
        assertEquals(subject.remoteId, episodes.get(0).subjectRemoteId);
        assertEquals(source.stableKey(), episodes.get(0).sourceKey);
    }

    @Test
    public void groupedEpisodeBudgetKeepsHaixingPreferredChannel() throws Exception {
        byte[] feed = Files.readAllBytes(Paths.get("src/main/assets/animeko-default-sources/css1.json"));
        AnimekoDefaultMediaSources.SourceConfig source =
                AnimekoDefaultMediaSources.parseFeed("css1", feed).stream()
                        .filter(item -> "haixing-dongman".equals(item.id)).findFirst().get();
        String base = "https://www.haixingdmx.com/view/example.html";
        AnimekoWebSelectorAdapter.SourceSubject subject =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source, base,
                        "<div><ul><li><h2><a href='/view/example.html'>凡人</a></h2></li></ul></div>")
                        .get(0);
        StringBuilder html = new StringBuilder("<div class='tabs'><ul class='menu0'>");
        String[] channels = {"播放Ⅰ", "播放Ⅱ", "播放Ⅲ", "播放Ⅳ", "播放Ⅴ", "播放Ⅵ"};
        int[] episodeCounts = {197, 178, 196, 203, 203, 203};
        for (String channel : channels) html.append("<li>").append(channel).append("</li>");
        html.append("</ul><div class='main0'>");
        for (int channel = 0; channel < channels.length; channel++) {
            html.append("<div><ul>");
            for (int episode = 1; episode <= episodeCounts[channel]; episode++) {
                html.append("<li><a href='/play/").append(channel).append('-').append(episode)
                        .append("'>第").append(episode).append("集</a></li>");
            }
            html.append("</ul></div>");
        }
        html.append("</div></div>");

        List<AnimekoWebSelectorAdapter.SourceEpisode> episodes = AnimekoWebSelectorAdapter.parseEpisodes(
                source, base, html.toString(),
                new JSONObject(source.argumentsJson).getJSONObject("searchConfig"), subject);
        assertEquals(1180, episodes.size());
        assertEquals(6L, episodes.stream().filter(episode -> episode.sort == 1).count());
        assertTrue(episodes.stream().anyMatch(episode ->
                "播放Ⅳ".equals(episode.channelName) && episode.sort == 1
                        && episode.url.endsWith("/play/3-1")));
    }

    @Test
    public void wedmGroupedEpisodesAgreeWithUpstreamOfflineFixture() throws Exception {
        byte[] feed = Files.readAllBytes(Paths.get("src/test/resources/animeko-wedm-legacy.json"));
        AnimekoDefaultMediaSources.SourceConfig source = null;
        for (AnimekoDefaultMediaSources.SourceConfig item :
                AnimekoDefaultMediaSources.parseFeed("css1", feed)) {
            if ("wedm".equals(item.id)) source = item;
        }
        assertTrue(source != null);
        String base = "https://www.vdm5.com/detail/example.html";
        AnimekoWebSelectorAdapter.SourceSubject subject =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source, base,
                        "<div class='detail'><h3><a href='/detail/example.html'>Example</a>"
                                + "</h3></div>").get(0);
        StringBuilder html = new StringBuilder();
        for (String channel : new String[]{"最新可用线路", "非凡资源M3U", "第一线路"}) {
            html.append("<div class='stui-pannel-box playlist'><div class='stui-pannel_hd'>")
                    .append("<div><h3 class='title'>").append(channel)
                    .append("</h3></div></div></div>");
        }
        for (int channel = 1; channel <= 3; channel++) {
            html.append("<div class='stui-content__playlist'>");
            for (int episode = 1; episode <= 2; episode++) {
                html.append("<a href='/play/").append(channel).append('-').append(episode)
                        .append("'>第0").append(episode).append("集</a>");
            }
            html.append("</div>");
        }
        List<AnimekoWebSelectorAdapter.SourceEpisode> episodes =
                AnimekoWebSelectorAdapter.parseEpisodes(source, base, html.toString(),
                        new JSONObject(source.argumentsJson).getJSONObject("searchConfig"), subject);
        // The upstream selector_run_step returns the same six rows and three channel names
        // for this fixture; media playback is deliberately outside this parser test.
        assertEquals(6, episodes.size());
        assertEquals("最新可用线路", episodes.get(0).channelName);
        assertEquals("非凡资源M3U", episodes.get(2).channelName);
        assertEquals("第一线路", episodes.get(4).channelName);
        assertEquals(2.0, episodes.get(5).sort, 0.0001);
        assertEquals("https://www.vdm5.com/play/3-2", episodes.get(5).url);
    }

    @Test
    public void jsonSearchTemplateUsesConfiguredBaseInsteadOfSearchApiOrigin() throws Exception {
        // Shape of the current girigiri subscription; all names and IDs below are fixtures.
        String feed = "{\"mediaSources\":[{\"id\":\"test-selector\","
                + "\"factoryId\":\"web-selector\",\"version\":2,\"arguments\":{"
                + "\"name\":\"Example\",\"searchConfig\":{"
                + "\"searchUrl\":\"https://api.example/search?q={keyword}\","
                + "\"rawBaseUrl\":\"https://site.example\","
                + "\"subjectFormatId\":\"json-path-indexed\","
                + "\"selectorSubjectFormatJsonPathIndexed\":{"
                + "\"selectNames\":\"$.info.rows[*].vod_name\","
                + "\"selectLinks\":\"$.info.rows[*].vod_id\","
                + "\"linkTemplate\":\"/GV{value}/\"}}}}]}";
        AnimekoDefaultMediaSources.SourceConfig source = AnimekoDefaultMediaSources.parseFeed(
                "css1", feed.getBytes(StandardCharsets.UTF_8)).get(0);
        JSONObject response = new JSONObject("{\"info\":{\"rows\":["
                + "{\"vod_id\":\"123\",\"vod_name\":\"Example\"}]}}");
        List<AnimekoWebSelectorAdapter.SourceSubject> result =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://api.example/search?q=Example", response);
        assertEquals(1, result.size());
        assertEquals("https://site.example/GV123/", result.get(0).url);
    }

    @Test
    public void jsonSearchDoesNotPairNamesAndLinksFromDifferentRows() throws Exception {
        String feed = "{\"mediaSources\":[{\"id\":\"test-selector\","
                + "\"factoryId\":\"web-selector\",\"version\":2,\"arguments\":{"
                + "\"name\":\"Example\",\"searchConfig\":{"
                + "\"searchUrl\":\"https://site.example/search?q={keyword}\","
                + "\"subjectFormatId\":\"json-path-indexed\","
                + "\"selectorSubjectFormatJsonPathIndexed\":{"
                + "\"selectNames\":\"$.rows[*].name\","
                + "\"selectLinks\":\"$.rows[*].id\","
                + "\"linkTemplate\":\"/show/{value}\"}}}}]}";
        AnimekoDefaultMediaSources.SourceConfig source = AnimekoDefaultMediaSources.parseFeed(
                "css1", feed.getBytes(StandardCharsets.UTF_8)).get(0);
        JSONObject response = new JSONObject("{\"rows\":[{\"id\":\"1\"},"
                + "{\"name\":\"Second\",\"id\":\"2\"},"
                + "{\"name\":\"Missing link\"},{\"name\":\"Fourth\",\"id\":\"4\"}]}");
        List<AnimekoWebSelectorAdapter.SourceSubject> result =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://site.example/search", response);
        assertEquals(2, result.size());
        assertEquals("Second", result.get(0).name);
        assertEquals("https://site.example/show/2", result.get(0).url);
        assertEquals("Fourth", result.get(1).name);
        assertEquals("https://site.example/show/4", result.get(1).url);
    }

    @Test
    public void lazyLoadedCardCoverOnNonImageCarrierIsExtracted() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig source = sourceConfig();
        // Shape of the live MACCMS/Stui search page: the poster is a lazyload anchor whose
        // data-original is promoted to a background-image by page script; there is no <img>.
        String html = "<ul class=\"stui-vodlist__media\"><li class=\"active clearfix\">"
                + "<div class=\"thumb\"><a class=\"v-thumb stui-vodlist__thumb lazyload\" "
                + "href=\"/vodetail_abc.html\" title=\"Example Anime\" "
                + "data-original=\"/upload/vod/2026/cover.jpg\"><span class=\"play\"></span></a>"
                + "</div><div class=\"detail\"><h3 class=\"title\">"
                + "<a class=\"entry\" href=\"/vodetail_abc.html\">Example Anime</a></h3>"
                + "<p>director</p></div></li></ul>";
        List<AnimekoWebSelectorAdapter.SourceSubject> subjects =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://source.example/index.php/vod/search.html", html);

        assertEquals(1, subjects.size());
        assertEquals("https://source.example/upload/vod/2026/cover.jpg",
                subjects.get(0).coverUrl);
    }

    @Test
    public void placeholderCardCoverIsRejectedInsteadOfRendered() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig source = sourceConfig();
        String html = "<div class=\"card\"><a class=\"entry\" href=\"/show/abc\">"
                + "Example Anime</a><img src=\"/statics/icon/icon_27.png\">"
                + "<div class=\"thumb\" style=\"background-image:url('/img/real.jpg')\"></div>"
                + "</div>";
        List<AnimekoWebSelectorAdapter.SourceSubject> subjects =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://source.example/search", html);

        assertEquals(1, subjects.size());
        assertEquals("https://source.example/img/real.jpg", subjects.get(0).coverUrl);
    }

    @Test
    public void jsonUnicodeEscapedStreamPathIsDecodedBeforeExtraction() throws Exception {
        // Verbatim shape of the live MACCMS player blob: escaped slashes plus backslash-uXXXX
        // escapes for a non-ASCII path segment. Leaving the escape literal produced a 404 on the
        // upstream manifest and a terminal IJK open error.
        String page = "<script>var player_aaaa={\"flag\":\"play\",\"encrypt\":0,"
                + "\"url\":\"https:\\/\\/c1.example.com\\/video\\/show\\/"
                + "\\u7b2c001\\u96c6\\/index.m3u8\",\"from\":\"mp4\"}</script>";
        List<String> candidates = AnimekoWebSelectorAdapter.extractUrlCandidates(
                page, "https://source.example/play/1-1.html");

        String decoded = AnimekoWebSelectorAdapter.decodeUnicodeEscapes(
                "https:\\/\\/c1.example.com\\/video\\/show\\/"
                        + "\\u7b2c001\\u96c6\\/index.m3u8").replace("\\/", "/");
        assertEquals("https://c1.example.com/video/show/\u7b2c001\u96c6/index.m3u8", decoded);
        assertTrue(candidates.toString(), candidates.stream().anyMatch(value ->
                value.startsWith("https://c1.example.com/video/show/")
                        && value.endsWith("/index.m3u8") && !value.contains("\\u")));
    }

    @Test
    public void detailMetadataExtractsOpenGraphCoverAndSynopsis() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig source = sourceConfig();
        AnimekoWebSelectorAdapter.SourceSubject subject =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://source.example/search", "<a class=\"entry\" "
                                + "href=\"/show/abc\">Example Anime</a>").get(0);

        AnimekoWebSelectorAdapter.SourceSubject enriched =
                AnimekoWebSelectorAdapter.parseSubjectMetadata(subject,
                        "https://source.example/show/abc", "<html><head>"
                                + "<meta property=\"og:image\" content=\"/poster.jpg\">"
                                + "<meta property=\"og:description\" content=\"An example synopsis.\">"
                                + "</head><body></body></html>");

        assertEquals("https://source.example/poster.jpg", enriched.coverUrl);
        assertEquals("An example synopsis.", enriched.summary);
        assertEquals(subject.remoteId, enriched.remoteId);
    }

    @Test
    public void detailReleaseYearRequiresConsistentExplicitVideoMetadata() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig source = sourceConfig();
        AnimekoWebSelectorAdapter.SourceSubject subject = AnimekoWebSelectorAdapter
                .parseSearchSubjects(source, "https://source.example/search",
                        "<a class='entry' href='/show/abc'>Example Anime</a>").get(0);
        String page = "https://source.example/show/abc";
        assertEquals("2023", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                "<head><meta property='video:release_date' content='2023-10-06'></head>"
                        + "<body><p>续集 2024 年上映</p></body>").releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                "<head><meta property='video:release_date' content='2023-10-06'>"
                        + "<meta name='release_date' content='2024'></head>").releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                "<body>2023 年放送</body>").releaseYear);
        assertEquals("2023", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                "<div class='stui-content__detail'><p class='data'><span>年份：</span>"
                        + "<a href='/search'>2023</a></p></div>"
                        + "<footer>2026</footer>").releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                "<head><meta name='release_date' content='2024'></head>"
                        + "<div class='stui-content__detail'><p class='data'>"
                        + "<span>年份：</span><a>2023</a></p></div>").releaseYear);
        String detail = "<div class='vod-detail'><div class='box-width'><div class='detail-info'>"
                + "<a class='deployment'><span>2023-09-29(日本)上映</span></a>"
                + "</div></div></div>";
        assertEquals("2023", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                detail + "<div class='recommendations'><span>2024-01-01上映</span></div>").releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                "<head><meta name='release_date' content='2024'></head>" + detail).releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                detail + detail).releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                "<div class='recommendations'><span>2023-09-29上映</span></div>").releaseYear);
        String module = "<div class='module module-info'><div class='module-main'>"
                + "<div class='module-info-main'><div class='module-info-content'>"
                + "<div class='module-info-items'><div class='module-info-item'>"
                + "<span class='module-info-item-title'>上映：</span>"
                + "<div class='module-info-item-content'>2023-09-29(日本)</div>"
                + "</div></div></div></div></div></div>";
        assertEquals("2023", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                module + "<aside><div class='module-info-item'>上映：2024</div></aside>").releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                module.replace("2023-09-29", "2023-02-29")).releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                module.replace("上映：", "更新：")).releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                module + module).releaseYear);
        assertEquals("", AnimekoWebSelectorAdapter.parseSubjectMetadata(subject, page,
                "<head><meta name='release_date' content='2024'></head>" + module).releaseYear);
    }

    @Test
    public void doctypeHtmlIsNotTruncatedAsAnUnquotedJsonLiteral() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig source = sourceConfig();
        String html = "<!doctype html><html><head><title>Example Search</title></head>"
                + "<body><div class=\"results\"><a class=\"entry\" href=\"/show/abc\" "
                + "title=\"Example Anime\">Example Anime</a></div></body></html>";

        Object payload = AnimekoWebSelectorAdapter.parsePayload(
                html.getBytes(StandardCharsets.UTF_8));

        assertTrue(payload instanceof String);
        assertEquals(html, payload);
        List<AnimekoWebSelectorAdapter.SourceSubject> subjects =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://source.example/search", payload);
        assertEquals(1, subjects.size());
        assertEquals("Example Anime", subjects.get(0).name);
    }

    @Test
    public void nestedVideoDiscoveryHonorsExplicitDisableAndDefault() throws Exception {
        JSONObject config = new JSONObject("{\"enableNestedUrl\":false,"
                + "\"matchNestedUrl\":\"nested\\\\.example\"}");
        assertNull(AnimekoWebSelectorAdapter.nestedVideoPattern(config));
        config.remove("enableNestedUrl");
        assertTrue(AnimekoWebSelectorAdapter.nestedVideoPattern(config)
                .matcher("https://nested.example/player").find());
        assertNull(AnimekoWebSelectorAdapter.nestedVideoPattern(null));
    }

    @Test
    public void staticResolverDoesNotRequestNestedPageWhenDisabled() throws Exception {
        java.net.ServerSocket server = new java.net.ServerSocket(0, 8,
                java.net.InetAddress.getByName("127.0.0.1"));
        java.util.concurrent.atomic.AtomicInteger nestedRequests =
                new java.util.concurrent.atomic.AtomicInteger();
        Thread worker = new Thread(() -> {
            while (!server.isClosed()) {
                try (java.net.Socket socket = server.accept()) {
                    java.io.BufferedReader reader = new java.io.BufferedReader(
                            new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    String request = reader.readLine();
                    while (!reader.readLine().isEmpty()) { }
                    boolean nested = request.contains("/nested");
                    if (nested) nestedRequests.incrementAndGet();
                    byte[] body = (nested ? "<video src='/movie.mp4'></video>"
                            : "<iframe src='/nested'></iframe>").getBytes(StandardCharsets.UTF_8);
                    java.io.OutputStream out = socket.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length
                            + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                } catch (IOException ignored) { break; }
            }
        });
        worker.setDaemon(true);
        worker.start();
        try {
            String base = "http://127.0.0.1:" + server.getLocalPort();
            for (boolean enabled : new boolean[]{false, true}) {
                String feed = "{\"mediaSources\":[{\"id\":\"senzhiwu-dongman\","
                        + "\"factoryId\":\"web-selector\",\"version\":2,\"arguments\":{"
                        + "\"name\":\"Fixture\",\"searchConfig\":{\"searchUrl\":\"" + base + "/search\","
                        + "\"subjectFormatId\":\"a\",\"channelFormatId\":\"no-channel\","
                        + "\"selectorSubjectFormatA\":{\"selectLists\":\"a.entry\"},"
                        + "\"selectorChannelFormatNoChannel\":{\"selectEpisodes\":\"a.episode\"},"
                        + "\"matchVideo\":{\"enableNestedUrl\":" + enabled
                        + ",\"matchNestedUrl\":\"/nested\"}}}}]}";
                AnimekoDefaultMediaSources.SourceConfig source = AnimekoDefaultMediaSources
                        .parseFeed("css1", feed.getBytes(StandardCharsets.UTF_8)).get(0);
                AnimekoWebSelectorAdapter.SourceSubject subject = AnimekoWebSelectorAdapter
                        .parseSearchSubjects(source, base, "<a class='entry' href='/detail'>Show</a>").get(0);
                AnimekoWebSelectorAdapter.SourceEpisode episode = AnimekoWebSelectorAdapter
                        .parseEpisodes(source, base + "/detail", "<a class='episode' href='/play'>1</a>",
                                new JSONObject(source.argumentsJson).getJSONObject("searchConfig"), subject).get(0);
                List<AnimekoWebSelectorAdapter.ResolvedStream> streams =
                        new AnimekoWebSelectorAdapter(source).resolveEpisode(subject, episode, null);
                assertEquals(enabled ? 1 : 0, streams.size());
                assertEquals(enabled ? 1 : 0, nestedRequests.get());
            }
        } finally { server.close(); worker.join(1000); }
    }

    @Test
    public void jsonPathIndexedSourceUsesConfiguredLinkTemplate() throws Exception {
        String feed = "{\"mediaSources\":[{\"id\":\"test-json\","
                + "\"factoryId\":\"web-selector\",\"version\":2,"
                + "\"arguments\":{\"name\":\"JSON selector\",\"searchConfig\":{"
                + "\"searchUrl\":\"https://source.example/search?q={keyword}\","
                + "\"subjectFormatId\":\"json-path-indexed\","
                + "\"selectorSubjectFormatJsonPathIndexed\":{"
                + "\"selectNames\":\"$.list[*]['name']\","
                + "\"selectLinks\":\"$.list[*]['id']\","
                + "\"linkTemplate\":\"/detail/{value}\"}}}}]}";
        AnimekoDefaultMediaSources.SourceConfig source =
                AnimekoDefaultMediaSources.parseFeed("css1",
                        feed.getBytes(StandardCharsets.UTF_8)).get(0);
        JSONObject payload = new JSONObject("{\"list\":["
                + "{\"id\":\"one\",\"name\":\"Example Anime\"}]}" );

        List<AnimekoWebSelectorAdapter.SourceSubject> subjects =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://source.example/search?q=Example", payload);

        assertEquals(1, subjects.size());
        assertEquals("Example Anime", subjects.get(0).name);
        assertEquals("https://source.example/detail/one", subjects.get(0).url);
    }

    @Test
    public void httpAndPrivateAddressSourceUrlsAreAccepted() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig source = sourceConfig();
        List<AnimekoWebSelectorAdapter.SourceSubject> subjects =
                AnimekoWebSelectorAdapter.parseSearchSubjects(source,
                        "https://source.example/search", "<a class=\"entry\" "
                                + "href=\"http://127.0.0.1/private\">Example Anime</a>");
        assertEquals(1, subjects.size());
        assertEquals("http://127.0.0.1/private", subjects.get(0).url);
        assertEquals("http://localhost/search",
                AnimekoWebSelectorAdapter.sourceUrl("http://localhost/search").toString());
        assertFalse(MediaPlaybackAuthorization.isAuthorized(
                "animeko-source:css1:unbundled", "subject", "episode"));
    }

    @Test
    public void httpAndHttpsRedirectTargetsAreAcceptedWithoutDnsPolicy() throws Exception {
        assertEquals("https://192.168.1.2/redirected",
                AnimekoWebSelectorAdapter.sourceUrl("https://192.168.1.2/redirected")
                        .toString());
        assertEquals("http://source.example/redirected",
                AnimekoWebSelectorAdapter.sourceUrl("http://source.example/redirected")
                        .toString());
    }

    private static AnimekoDefaultMediaSources.SourceConfig sourceConfig() throws Exception {
        String feed = "{\"mediaSources\":[{\"id\":\"test-selector\","
                + "\"factoryId\":\"web-selector\",\"version\":2,"
                + "\"arguments\":{\"name\":\"Test Selector\",\"searchConfig\":{"
                + "\"searchUrl\":\"https://source.example/search?q={keyword}\","
                + "\"subjectFormatId\":\"a\",\"channelFormatId\":\"no-channel\","
                + "\"selectorSubjectFormatA\":{\"selectLists\":\"a.entry\","
                + "\"linkTemplate\":\"\"},\"selectorChannelFormatNoChannel\":{"
                + "\"selectEpisodes\":\".episodes a\","
                + "\"matchEpisodeSortFromName\":\"第\\\\s*(?<ep>\\\\d+)\"}}}}]}";
        return AnimekoDefaultMediaSources.parseFeed("css1",
                feed.getBytes(StandardCharsets.UTF_8)).get(0);
    }
}
