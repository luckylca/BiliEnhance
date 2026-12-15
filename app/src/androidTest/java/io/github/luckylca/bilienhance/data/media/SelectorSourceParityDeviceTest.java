package io.github.luckylca.bilienhance.data.media;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;
import org.json.JSONObject;
import org.junit.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;

/** Behavioral fixtures for source discovery; HTTP input and actual selected episode are checked. */
public final class SelectorSourceParityDeviceTest {
    @Test public void rememberedMatchingKeywordStopsBeforeAnUnrememberedPrimaryAsUpstream() throws Exception {
        android.content.Context context = androidx.test.platform.app.InstrumentationRegistry
                .getInstrumentation().getTargetContext();
        try (Site site = new Site()) {
            site.primaryCount = 2;
            site.add("first", "星海航行", 200, 1, "");
            site.add("second", "银河远行", 200, 1, "");
            site.searches.put("星海航行", List.of("first"));
            site.searches.put("银河远行", List.of("second"));
            assertEquals(1, site.adapter(context).discoverEpisode(request("星海航行", 1), "", null,
                    ignored -> { }).size());
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.adapter(context).discoverEpisode(
                    request("星海航行", 1, Set.of("银河远行")), "", null, ignored -> { });
            assertEquals(1, rows.size());
            assertEquals("星海航行", rows.get(0).subject.name);
            assertNull(site.hits.get("/second"));
        }
    }
    @Test public void equallyNumberedVariantsOnTheSameChannelBothSurvive() throws Exception {
        try (Site site = new Site()) {
            site.add("one", "星海航行", 200, 1, "");
            site.bodies.put("/one", site.bodies.get("/one").replace("</div>",
                    "<a href='/alternate/1'>第1集 原声版</a></div>"));
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(request("星海航行", 1), "2025");
            assertEquals(2, rows.size());
            assertNotEquals(rows.get(0).episode.remoteId, rows.get(1).episode.remoteId);
        }
    }

    @Test public void wholeMovieLabelsAreVariantsOfOneNotTheirListPositions() throws Exception {
        try (Site site = new Site()) {
            site.add("movie", "星海航行", 200, 0, "");
            site.bodies.put("/movie", "<div class='episodes'><a href='/dub'>HD高清国语版</a>"
                    + "<a href='/original'>HD高清原声版</a><a href='/unknown'>开始我们的冒险</a></div>");
            assertEquals(2, site.discover(request("星海航行", 1), "2025").size());
            assertTrue(site.discover(request("星海航行", 2), "2025").isEmpty());
        }
    }

    @Test public void rememberedFallbackIsTriedFirstWhenTheCachedPageNeedsANewEpisode() throws Exception {
        android.content.Context context = androidx.test.platform.app.InstrumentationRegistry
                .getInstrumentation().getTargetContext();
        try (Site site = new Site()) {
            site.add("one", "星海航行 第二季", 200, 1, "");
            site.searches.put("星海航行", List.of());
            site.searches.put("星海航行 第二季", List.of("one"));
            SourceEpisodeRequest first = request("星海航行", 1, Set.of("星海航行 第二季"));
            assertEquals(1, site.adapter(context).discoverEpisode(first, "2025", null, ignored -> { }).size());
            site.add("one", "星海航行 第二季", 200, 2, "");
            AnimekoWebSelectorAdapter reopened = site.adapter(context);
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = reopened.discoverEpisode(
                    request("星海航行", 2, Set.of("星海航行 第二季")), "2025", null, ignored -> { });
            assertEquals(1, rows.size());
            assertEquals(2, rows.get(0).episode.sort, 0);
            assertEquals(1, reopened.sourceDiagnostics().searchCalls);
        }
    }

    @Test public void namedPrologueAndRegularEpisodeOneDoNotEraseTheSource() throws Exception {
        try(Site site=new Site()) {
            site.add("arc","凡人修仙传：星海飞驰篇",200,52,"2023");
            site.bodies.put("/arc",site.bodies.get("/arc").replace("<div class='episodes'>",
                    "<div class='episodes'><a href='/prologue/1'>第01集序章</a><a href='/prologue/2'>第02集序章</a><a href='/prologue/3'>第03集序章</a><a href='/prologue/4'>第04集序章</a>"));
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows=site.discover(prologueRequest(1),"2023");
            assertEquals(1,rows.size());assertTrue(rows.get(0).episode.url.endsWith("/prologue/1"));
        }
    }
    @Test public void unnamedYearArcUsesConsistentEpisodeLabelsAsEvidence() throws Exception {
        try(Site site=new Site()) {
            site.add("arc","凡人修仙传：星海飞驰篇",200,52,"");
            site.bodies.put("/arc",site.bodies.get("/arc").replace("<div class='episodes'>",
                    "<div class='episodes'><a href='/prologue/1'>第01集序章</a><a href='/prologue/2'>第02集序章</a><a href='/prologue/3'>第03集序章</a><a href='/prologue/4'>第04集序章</a>"));
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows=site.discover(prologueRequest(4),"2023");
            assertEquals(1,rows.size());assertTrue(rows.get(0).episode.url.endsWith("/prologue/4"));
        }
    }
    @Test public void namedArcCanUseVerifiedWholeSeriesButCannotBorrowOldSeasonOne() throws Exception {
        try(Site site=new Site()) {
            site.add("old","凡人修仙传",200,72,"2020");
            site.add("full","凡人修仙传",200,124,"2020");
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows=site.discover(prologueRequest(1),"2023");
            assertEquals(1,rows.size());assertTrue(rows.get(0).episode.url.endsWith("/full/73"));
        }
    }
    @Test public void oneStrongEpisodeLabelSurvivesWithoutAnInventedSecondLabelRequirement() throws Exception {
        try(Site site=new Site()) {
            site.add("arc","凡人修仙传：星海飞驰篇",200,52,"");
            site.bodies.put("/arc",site.bodies.get("/arc").replace("<div class='episodes'>",
                    "<div class='episodes'><a href='/prologue/1'>第01集序章</a>"));
            assertEquals(1,site.discover(prologueRequest(1),"2023").size());
        }
    }
    @Test public void siteYearCannotVetoMatchingEpisodeLabels() throws Exception {
        try(Site site=new Site()) {
            site.add("arc","凡人修仙传：星海飞驰篇",200,4,"2001");
            site.bodies.put("/arc",site.bodies.get("/arc").replace("第1集","第1集序章").replace("第2集","第2集序章"));
            assertEquals(1,site.discover(prologueRequest(1),"2023").size());
        }
    }
    @Test public void matchingYearDoesNotTurnOrdinaryOneIntoPrologueOne() throws Exception {
        try(Site site=new Site()) {
            site.add("arc","凡人修仙传：星海飞驰篇",200,52,"2023");
            assertTrue(site.discover(prologueRequest(1),"2023").isEmpty());
        }
    }
    static SourceEpisodeRequest prologueRequest(int selected) {
        CatalogIdentity id=CatalogIdentity.fromSource("animeko","subject","445681");
        CatalogModels.Subject subject=new CatalogModels.Subject(id,"凡人修仙传 星海飞驰篇 序章","","","","2023-07-30","WEB",2,4,-1);
        List<CatalogModels.Episode> episodes=new ArrayList<>();Map<String,Integer> local=new HashMap<>();
        for(int i=1;i<=4;i++){
            CatalogModels.Episode e=new CatalogModels.Episode(CatalogIdentity.fromSource("animeko","episode",""+(1233185+i)),id,0,72+i,"星海飞驰序章"+i,"","","","",0);
            episodes.add(e);local.put(e.identity.remoteKey,i);
        }
        return new SourceEpisodeRequest(subject,episodes.get(selected-1),selected,episodes,local,Set.of(),false);
    }
    @Test public void decoratedSourceTitleSurvivesCandidateDiscovery() throws Exception {
        try (Site site = new Site()) {
            site.add("one", "星海航行 国语版", 200, 1, "2025");
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(request("星海航行", 1), "2025");
            assertEquals(1, rows.size());
            assertEquals("星海航行 国语版", rows.get(0).subject.name);
            assertEquals(1, rows.get(0).episode.sort, 0);
        }
    }

    @Test public void fifthSameNamedPageCanProvideTheEpisode() throws Exception {
        try (Site site = new Site()) {
            for (int index = 0; index < 5; index++) site.add("p" + index, "星海航行", 200, index == 4 ? 2 : 1, "");
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(request("星海航行", 2), "2025");
            assertEquals(1, rows.size());
            assertTrue(rows.get(0).subject.url.endsWith("/p4"));
            assertEquals(2, rows.get(0).episode.sort, 0);
        }
    }

    @Test public void failedDetailDoesNotHideLaterSameNamedPage() throws Exception {
        try (Site site = new Site()) {
            site.add("bad", "星海航行", 500, 1, "");
            site.add("good", "星海航行", 200, 1, "");
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(request("星海航行", 1), "2025");
            assertEquals(1, rows.size());
            assertTrue(rows.get(0).subject.url.endsWith("/good"));
        }
    }

    @Test public void sameNamedUnknownYearPageDoesNotDiscardKnownYearPage() throws Exception {
        try (Site site = new Site()) {
            site.add("unknown", "星海航行", 200, 1, "");
            site.add("known", "星海航行", 200, 1, "2025");
            assertEquals(2, site.discover(request("星海航行", 1), "2025").size());
        }
    }

    @Test public void fallbackStopsOnMatchingSubjectResourcesBeforeEpisodeFilteringAsUpstream() throws Exception {
        try (Site site = new Site()) {
            site.add("short", "星海航行 第二季", 200, 1, "2025");
            site.add("full", "银河远行 第二季", 200, 2, "2025");
            site.searches.put("星海航行", Collections.emptyList());
            site.searches.put("星海航行 第二季", List.of("short"));
            site.searches.put("银河远行 第二季", List.of("full"));
            SourceEpisodeRequest request = request("星海航行", 2,
                    new LinkedHashSet<>(List.of("星海航行 第二季", "银河远行 第二季")));
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(request, "2025");
            assertTrue(rows.isEmpty());
            assertNull(site.hits.get("/full"));
        }
    }

    @Test public void knownOtherSeriesEntriesAreExcludedDespiteTitleContainment() throws Exception {
        try (Site site = new Site()) {
            site.add("sequel", "星海航行 第二季", 200, 1, "2025");
            site.add("movie", "星海航行 剧场版", 200, 1, "2025");
            assertTrue(site.discover(withKnownSeries(request("星海航行", 1), Set.of("星海航行 第二季", "星海航行 剧场版")), "2025").isEmpty());
        }
    }

    @Test public void siteYearMetadataDoesNotDeleteOtherwiseMatchingResources() throws Exception {
        try (Site site = new Site()) {
            site.add("old", "星海航行", 200, 1, "2001");
            site.add("new", "星海航行", 200, 1, "2025");
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(request("星海航行", 1), "2025");
            assertEquals(2, rows.size());
            assertTrue(rows.stream().anyMatch(row -> row.subject.url.endsWith("/new")));
        }
    }

    @Test public void allPrimaryQueriesContributeAndRepeatedResourcesAreDeduplicated() throws Exception {
        try (Site site = new Site()) {
            site.primaryCount = 2;
            site.add("one", "星海航行", 200, 1, "2025");
            site.add("two", "银河远行", 200, 1, "2025");
            site.searches.put("星海航行", List.of("one"));
            site.searches.put("银河远行", List.of("one", "two"));
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(
                    request("星海航行", 1, Set.of("银河远行")), "2025");
            assertEquals(2, rows.size());
            assertEquals(2, (int) site.hits.get("/one"));
            assertEquals(1, (int) site.hits.get("/two"));
        }
    }

    @Test public void shorterNamePreferenceIsStableAndCanBeDisabled() throws Exception {
        for (boolean prefer : new boolean[]{true, false}) try (Site site = new Site()) {
            site.preferShorter = prefer;
            site.add("long", "星海航行 国语版", 200, 1, "2025");
            site.add("short", "星海航行", 200, 1, "2025");
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(request("星海航行", 1), "2025");
            assertEquals(2, rows.size());
            assertTrue(rows.get(0).subject.url.endsWith(prefer ? "/short" : "/long"));
        }
    }

    @Test public void similarLongTitleCanStillFindItsEpisode() throws Exception {
        try (Site site = new Site()) {
            site.add("one", "银河探索者之旅程", 200, 1, "2025");
            assertEquals(1, site.discover(request("银河探索者的旅程", 1), "2025").size());
        }
    }

    @Test public void ownSeasonChoosesLocal1WhileCombinedExtentChoosesSeries12() throws Exception {
        for (int sourceCount : new int[]{13, 24}) try (Site site = new Site()) {
            site.add("one", "星海航行 第二季", 200, sourceCount, "2025");
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(continuingRequest(), "2025");
            assertEquals(1, rows.size());
            assertEquals(sourceCount == 13 ? 1 : 12, rows.get(0).episode.sort, 0);
        }
    }

    @Test public void oldSiteYearDoesNotHideAStandaloneSeason() throws Exception {
        try (Site site = new Site()) {
            site.add("one", "星海航行 第二季", 200, 13, "2020");
            assertEquals(1,site.discover(continuingRequest(), "2025").size());
        }
    }

    @Test public void combinedPageMayKeepTheOriginalYearOnlyWithSeriesExtentEvidence() throws Exception {
        try (Site site = new Site()) {
            site.add("one", "星海航行 第二季", 200, 24, "2020");
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(continuingRequest(), "2025");
            assertEquals(1, rows.size());
            assertEquals(12, rows.get(0).episode.sort, 0);
        }
    }

    @Test public void similarPartUsesItsChannelNumberingWithoutAnExtraYearVeto() throws Exception {
        for (int count : new int[]{13, 24}) try (Site site = new Site()) {
            site.add("one", "星海航行 第2集", 200, count, "");
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.discover(continuingRequest(), "2025");
            if (count == 13) { assertEquals(1,rows.size());assertEquals(1,rows.get(0).episode.sort,0); }
            else { assertEquals(1, rows.size()); assertEquals(12, rows.get(0).episode.sort, 0); }
        }
    }

    @Test public void verifiedCandidateIsPublishedBeforeLaterDetailIsRequested() throws Exception {
        try (Site site = new Site()) {
            site.add("good", "星海航行", 200, 1, "2025");
            site.add("bad", "星海航行", 500, 1, "2025");
            java.util.concurrent.atomic.AtomicInteger published = new java.util.concurrent.atomic.AtomicInteger();
            List<AnimekoWebSelectorAdapter.MatchedEpisode> rows = site.adapter(null).discoverEpisode(
                    request("星海航行", 1), "2025", null, ignored -> { }, candidate -> {
                        assertNull("The first usable result must not wait for the later page", site.hits.get("/bad"));
                        published.incrementAndGet();
                    });
            assertEquals(1, rows.size());
            assertEquals(1, published.get());
            assertEquals(1, (int) site.hits.get("/bad"));
        }
    }

    @Test public void cancellationAfterPublicationDoesNotRequestTheNextPage() throws Exception {
        try (Site site = new Site()) {
            site.add("first", "星海航行", 200, 1, "2025");
            site.add("next", "星海航行", 200, 1, "2025");
            android.os.CancellationSignal signal = new android.os.CancellationSignal();
            try {
                site.adapter(null).discoverEpisode(request("星海航行", 1), "2025", signal,
                        ignored -> { }, candidate -> signal.cancel());
                fail("Cancelled discovery must stop");
            } catch (IOException expected) { assertTrue(signal.isCanceled()); }
            assertNull(site.hits.get("/next"));
        }
    }

    @Test public void persistedCandidatesKeepMoreThanFourPagesAndUseTheSameMatchingPolicy() throws Exception {
        android.content.Context context = androidx.test.platform.app.InstrumentationRegistry
                .getInstrumentation().getTargetContext();
        try (Site site = new Site()) {
            for (int index = 0; index < 6; index++) site.add("p" + index, "星海航行 国语版", 200, 1, "2025");
            assertEquals(6, site.adapter(context).discoverEpisode(request("星海航行", 1), "2025", null, ignored -> { }).size());
            AnimekoWebSelectorAdapter reopened = site.adapter(context);
            assertEquals(6, reopened.discoverEpisode(request("星海航行", 1), "2025", null, ignored -> { }).size());
            assertEquals(0, reopened.sourceDiagnostics().searchCalls);
        }
    }

    @Test public void laterPrimaryQueryFailureDoesNotDiscardEarlierCandidates() throws Exception {
        try (Site site = new Site()) {
            site.primaryCount = 2;
            site.add("one", "星海航行", 200, 1, "2025");
            site.statuses.put("/search?q=" + URLEncoder.encode("银河远行", "UTF-8"), 500);
            assertEquals(1, site.discover(request("星海航行", 1, Set.of("银河远行")), "2025").size());
        }
    }

    static SourceEpisodeRequest continuingRequest() {
        CatalogIdentity id = CatalogIdentity.fromSource("animeko", "subject", "900002222");
        CatalogModels.Subject subject = new CatalogModels.Subject(id, "星海航行 第二季", "", "", "", "", "2025-01-01", 2, 13, 0);
        List<CatalogModels.Episode> episodes = new ArrayList<>(); Map<String, Integer> local = new HashMap<>();
        for (int index = 1; index <= 13; index++) {
            CatalogModels.Episode row = new CatalogModels.Episode(CatalogIdentity.fromSource("animeko", "episode",
                    "90000222" + index), id, 0, index + 11, "", "", "", "", "", 0);
            episodes.add(row); local.put(row.identity.remoteKey, index);
        }
        return new SourceEpisodeRequest(subject, episodes.get(0), 1, episodes, local, Set.of(), false);
    }

    static SourceEpisodeRequest request(String title, int selected) { return request(title, selected, Set.of()); }
    static SourceEpisodeRequest request(String title, int selected, Set<String> aliases) {
        CatalogIdentity id = CatalogIdentity.fromSource("animeko", "subject", "900001111");
        CatalogModels.Subject subject = new CatalogModels.Subject(id, title, "", "", "", "", "2025-01-01", 2, 2, 0);
        List<CatalogModels.Episode> episodes = new ArrayList<>(); Map<String, Integer> local = new HashMap<>();
        for (int index = 1; index <= 2; index++) {
            CatalogModels.Episode row = new CatalogModels.Episode(CatalogIdentity.fromSource("animeko", "episode",
                    "90000111" + index), id, 0, index, "", "", "", "", "", 0);
            episodes.add(row); local.put(row.identity.remoteKey, index);
        }
        return new SourceEpisodeRequest(subject, episodes.get(selected - 1), selected, episodes, local, aliases, false);
    }

    static SourceEpisodeRequest withKnownSeries(SourceEpisodeRequest request, Set<String> series) {
        Map<String,Integer> numbers=new HashMap<>();
        for(CatalogModels.Episode episode:request.episodes) numbers.put(episode.identity.remoteKey,request.localNumberOf(episode));
        return new SourceEpisodeRequest(request.subject,request.episode,request.localNumber,request.episodes,
                numbers,new LinkedHashSet<>(request.aliases),false,series,null,Set.of());
    }

    static final class Site implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final Map<String, String> titles = new LinkedHashMap<>(), bodies = new LinkedHashMap<>();
        final Map<String, Integer> statuses = new HashMap<>(), hits = new ConcurrentHashMap<>();
        final Map<String, List<String>> searches = new HashMap<>();
        int primaryCount = 1; boolean preferShorter = true, jsonSearch;
        Site() throws IOException {
            worker.execute(() -> { while (!server.isClosed()) try (Socket socket = server.accept()) {
                BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String path = input.readLine().split(" ")[1];
                for (String line; (line = input.readLine()) != null && !line.isEmpty();) { }
                hits.merge(path, 1, Integer::sum);
                int status = statuses.getOrDefault(path, 200); String body;
                if (path.startsWith("/search?q=")) {
                    String query = URLDecoder.decode(path.substring(10), "UTF-8");
                    StringBuilder html = new StringBuilder();
                    org.json.JSONArray json = new org.json.JSONArray();
                    for (String id : searches.getOrDefault(query, new ArrayList<>(titles.keySet()))) {
                        html.append("<a class='entry' href='/").append(id).append("'>").append(titles.get(id)).append("</a>");
                        json.put(new JSONObject().put("id", id).put("name", titles.get(id)));
                    }
                    body = jsonSearch ? new JSONObject().put("items", json).toString() : html.toString();
                } else body = bodies.getOrDefault(path, "");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                socket.getOutputStream().write(("HTTP/1.1 " + status + " Test\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                        + bytes.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(bytes);
            } catch (Exception ignored) { } });
        }
        void add(String id, String title, int status, int count, String year) {
            titles.put(id, title); statuses.put("/" + id, status);
            StringBuilder body = new StringBuilder("<html><head>");
            if (!year.isEmpty()) body.append("<meta name='release_date' content='").append(year).append("-01-01'>");
            body.append("</head><body><div class='episodes'>");
            for (int number = 1; number <= count; number++) body.append("<a href='/play/").append(id).append('/').append(number)
                    .append("'>第").append(number).append("集</a>");
            bodies.put("/" + id, body.append("</div></body></html>").toString());
        }
        List<AnimekoWebSelectorAdapter.MatchedEpisode> discover(SourceEpisodeRequest request, String year) throws Exception {
            return adapter(null).discoverEpisode(request, year, null, ignored -> { });
        }
        AnimekoWebSelectorAdapter adapter(android.content.Context context) throws Exception {
            JSONObject search = new JSONObject().put("searchUrl", "http://127.0.0.1:" + server.getLocalPort() + "/search?q={keyword}")
                    .put("requestInterval", 0).put("subjectFormatId", "a").put("channelFormatId", "no-channel")
                    .put("autoMatch", new JSONObject().put("searchUseOnlyFirstWord", false).put("searchUseSubjectNamesCount", primaryCount)
                            .put("preferShorterName", preferShorter))
                    .put("selectorSubjectFormatA", new JSONObject().put("selectLists", "a.entry"))
                    .put("selectorChannelFormatNoChannel", new JSONObject().put("selectEpisodes", ".episodes a")
                            .put("matchEpisodeSortFromName", "第\\s*(?<ep>\\d+)"));
            JSONObject source = new JSONObject().put("id", "haixing-dongman").put("factoryId", "web-selector").put("version", 2)
                    .put("arguments", new JSONObject().put("name", "Fixture").put("searchConfig", search));
            String feed = new JSONObject().put("mediaSources", new org.json.JSONArray().put(source)).toString();
            return new AnimekoWebSelectorAdapter(AnimekoDefaultMediaSources.parseFeed("css1", feed.getBytes(StandardCharsets.UTF_8)).get(0), context);
        }
        @Override public void close() throws IOException { server.close(); worker.shutdownNow(); }
    }
}
