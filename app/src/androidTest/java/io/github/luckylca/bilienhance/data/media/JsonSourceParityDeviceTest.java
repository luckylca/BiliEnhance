package io.github.luckylca.bilienhance.data.media;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;
import org.junit.Test;
import static org.junit.Assert.*;
import static io.github.luckylca.bilienhance.data.media.SelectorSourceParityDeviceTest.request;

/** JSON and HTML must share candidate/episode semantics, rather than diverging again. */
public final class JsonSourceParityDeviceTest {
    @Test public void repeatedJsonPagesCannotInsertNullResourcesAcrossPrimaryKeywords() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.delayedPlay = true;
            fixture.site.primaryCount = 2;
            fixture.add("first", "星海航行", 200, 1);
            fixture.add("second", "银河远行", 200, 1);
            fixture.site.searches.put("星海航行", List.of("first"));
            fixture.site.searches.put("银河远行", List.of("first", "second"));
            List<AnimekoJsonApiAdapter.MatchedEpisode> resources = fixture.adapter().discoverEpisode(
                    request("星海航行", 1, Set.of("银河远行")), null, ignored -> { }, ignored -> { });
            assertEquals(2, resources.size());
            assertTrue(resources.stream().noneMatch(Objects::isNull));
        }
    }
    @Test public void discoveryRetainsMoreThanFiveHundredResourcesWithoutOpeningPlayApi() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.delayedPlay = true;
            fixture.add("one", "星海航行", 200, 1);
            JSONObject body = new JSONObject(fixture.site.bodies.get("/one"));
            JSONArray rows = body.getJSONArray("episodes");
            for (int i = 1; i <= 600; i++) rows.put(new JSONObject().put("id", "version-" + i)
                    .put("name", "第1集 version" + i).put("number", 1));
            fixture.site.bodies.put("/one", body.toString());
            AnimekoJsonApiAdapter adapter = fixture.adapter();
            List<AnimekoJsonApiAdapter.MatchedEpisode> resources = adapter.discoverEpisode(
                    request("星海航行", 1), null, ignored -> { }, ignored -> { });
            assertEquals(601, resources.size());
            assertNull(fixture.site.hits.get("/parse"));
            fixture.site.bodies.put("/parse", "{\"url\":\"http://127.0.0.1:" + fixture.site.server.getLocalPort() + "/chosen.mp4\"}");
            assertTrue(adapter.resolveMatchedEpisode(resources.get(0), null).url.endsWith("/chosen.mp4"));
            assertEquals(1, (int) fixture.site.hits.get("/parse"));
        }
    }

    @Test public void anotherEpisodeUsesTheSameCompleteKeywordPageWithoutParsingMedia() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.delayedPlay = true;
            fixture.add("one", "星海航行", 200, 2);
            assertEquals(1, fixture.adapter().discoverEpisode(request("星海航行", 1), null,
                    ignored -> { }, ignored -> { }).size());
            List<AnimekoJsonApiAdapter.MatchedEpisode> second = fixture.adapter().discoverEpisode(
                    request("星海航行", 2), null, ignored -> { }, ignored -> { });
            assertEquals(1, second.size());
            assertEquals(2, second.get(0).episode.sort, 0);
            assertEquals(1, (int) fixture.site.hits.get("/one"));
            assertNull(fixture.site.hits.get("/parse"));
        }
    }
    @Test public void defaultSpecialTypeMappingCannotBecomeOrdinaryEpisodeOne() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行", 200, 1);
            JSONObject body = new JSONObject(fixture.site.bodies.get("/one"));
            body.getJSONArray("episodes").getJSONObject(0).put("kind", "sp");
            fixture.site.bodies.put("/one", body.toString());
            assertTrue(fixture.adapter().resolveEpisode(request("星海航行", 1), null, ignored -> { }).isEmpty());
        }
    }

    @Test public void nameRegexMissDoesNotReadASpecialNumericTailAsAMainEpisode() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行", 200, 1);
            JSONObject body = new JSONObject(fixture.site.bodies.get("/one"));
            body.getJSONArray("episodes").getJSONObject(0).put("number", "").put("name", "SP01");
            fixture.site.bodies.put("/one", body.toString());
            assertTrue(fixture.adapter().resolveEpisode(request("星海航行", 1), null, ignored -> { }).isEmpty());
        }
    }
    @Test public void episodeRegexWinsOverAnUnrelatedLeadingNumber() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行", 200, 1);
            JSONObject body = new JSONObject(fixture.site.bodies.get("/one"));
            body.getJSONArray("episodes").getJSONObject(0).put("number", "").put("name", "1080P 第02集");
            fixture.site.bodies.put("/one", body.toString());
            assertEquals(1, fixture.adapter().resolveEpisode(request("星海航行", 2), null, ignored -> { }).size());
        }
    }

    @Test public void unrelatedTitleDigitsCannotCreateAnEpisode() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行", 200, 1);
            JSONObject body = new JSONObject(fixture.site.bodies.get("/one"));
            body.getJSONArray("episodes").getJSONObject(0).put("number", "").put("name", "2小时的幕后花絮");
            fixture.site.bodies.put("/one", body.toString());
            assertTrue(fixture.adapter().resolveEpisode(request("星海航行", 2), null, ignored -> { }).isEmpty());
        }
    }

    @Test public void unnamedNumberedResourceUsesItsStableIdInsteadOfDisappearing() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行", 200, 1);
            JSONObject body = new JSONObject(fixture.site.bodies.get("/one"));
            body.getJSONArray("episodes").getJSONObject(0).put("name", "");
            fixture.site.bodies.put("/one", body.toString());
            assertEquals(1, fixture.adapter().resolveEpisode(request("星海航行", 1), null, ignored -> { }).size());
        }
    }
    @Test public void fifthAndSixthSuccessfulPagesAreNotSilentlyDiscarded() throws Exception {
        try (Fixture fixture = new Fixture()) {
            for (int index = 0; index < 6; index++) fixture.add("p" + index, "星海航行", 200, 1);
            assertEquals(6, fixture.adapter().resolveEpisode(request("星海航行", 1), null, ignored -> { }).size());
        }
    }

    @Test public void equallyNumberedResourcesOnOneChannelRemainSeparate() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行", 200, 1);
            JSONObject body = new JSONObject(fixture.site.bodies.get("/one"));
            body.getJSONArray("episodes").put(new JSONObject().put("id", "alternate")
                    .put("name", "第1集 原声").put("number", 1)
                    .put("video", "http://127.0.0.1:" + fixture.site.server.getLocalPort() + "/alternate.mp4"));
            fixture.site.bodies.put("/one", body.toString());
            assertEquals(2, fixture.adapter().resolveEpisode(request("星海航行", 1), null, ignored -> { }).size());
        }
    }
    @Test public void mixedPrologueAndRegularNumberingUsesEpisodeLabels() throws Exception {
        try(Fixture fixture=new Fixture()) {
            fixture.add("arc","凡人修仙传：星海飞驰篇",200,52);
            JSONObject body=new JSONObject(fixture.site.bodies.get("/arc"));JSONArray episodes=body.getJSONArray("episodes");
            for(int i=1;i<=4;i++)episodes.put(new JSONObject().put("id","prologue-"+i).put("number",i)
                    .put("name","第0"+i+"集序章").put("video","http://127.0.0.1:"+fixture.site.server.getLocalPort()+"/media/prologue/"+i+".mp4"));
            fixture.site.bodies.put("/arc",body.toString());
            for(int selected:new int[]{1,4}) {
                List<AnimekoJsonApiAdapter.ResolvedStream> rows=fixture.adapter().resolveEpisode(
                        SelectorSourceParityDeviceTest.prologueRequest(selected),null,ignored->{});
                assertEquals(1,rows.size());assertTrue(rows.get(0).url.endsWith("/prologue/"+selected+".mp4"));
            }
        }
    }
    @Test public void namedArcCombinedPageUses73InsteadOfLocalOne() throws Exception {
        try(Fixture fixture=new Fixture()) {
            fixture.add("whole","凡人修仙传",200,124);
            List<AnimekoJsonApiAdapter.ResolvedStream> rows=fixture.adapter().resolveEpisode(
                    SelectorSourceParityDeviceTest.prologueRequest(1),null,ignored->{});
            assertEquals(1,rows.size());assertTrue(rows.get(0).url.endsWith("/whole/73.mp4"));
        }
    }
    @Test public void decoratedNameResolvesWithoutOpeningTheMedia() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行 国语版", 200, 1);
            List<AnimekoJsonApiAdapter.ResolvedStream> rows = fixture.adapter().resolveEpisode(request("星海航行", 1), null, ignored -> { });
            assertEquals(1, rows.size());
            assertTrue(rows.get(0).url.endsWith("/one/1.mp4"));
            assertNull(fixture.site.hits.get("/media/one/1.mp4"));
        }
    }

    @Test public void fifthSameNamedSubjectCanProvideTheSelectedEpisode() throws Exception {
        try (Fixture fixture = new Fixture()) {
            for (int index = 0; index < 5; index++) fixture.add("p" + index, "星海航行", 200, index == 4 ? 2 : 1);
            List<AnimekoJsonApiAdapter.ResolvedStream> rows = fixture.adapter().resolveEpisode(request("星海航行", 2), null, ignored -> { });
            assertEquals(1, rows.size());
            assertTrue(rows.get(0).url.endsWith("/p4/2.mp4"));
        }
    }

    @Test public void oneFailedSubjectDoesNotHideTheNextSubject() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("bad", "星海航行", 500, 1);
            fixture.add("good", "星海航行", 200, 1);
            List<AnimekoJsonApiAdapter.ResolvedStream> rows = fixture.adapter().resolveEpisode(request("星海航行", 1), null, ignored -> { });
            assertEquals(1, rows.size());
            assertTrue(rows.get(0).url.endsWith("/good/1.mp4"));
        }
    }

    @Test public void fallbackStopsOnMatchingSubjectResourcesBeforeEpisodeFilteringAsUpstream() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("short", "星海航行 第二季", 200, 1);
            fixture.add("full", "银河远行 第二季", 200, 2);
            fixture.site.searches.put("星海航行", List.of());
            fixture.site.searches.put("星海航行 第二季", List.of("short"));
            fixture.site.searches.put("银河远行 第二季", List.of("full"));
            List<AnimekoJsonApiAdapter.ResolvedStream> rows = fixture.adapter().resolveEpisode(
                    request("星海航行", 2, new LinkedHashSet<>(List.of("星海航行 第二季", "银河远行 第二季"))), null, ignored -> { });
            assertTrue(rows.isEmpty());
            assertNull(fixture.site.hits.get("/full"));
        }
    }

    @Test public void seasonAndCombinedChannelsUseTheirOwnNumbering() throws Exception {
        for (int count : new int[]{13, 24}) try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行 第二季", 200, count);
            List<AnimekoJsonApiAdapter.ResolvedStream> rows = fixture.adapter().resolveEpisode(
                    SelectorSourceParityDeviceTest.continuingRequest(), null, ignored -> { });
            assertEquals(1, rows.size());
            assertTrue(rows.get(0).url.endsWith(count == 13 ? "/one/1.mp4" : "/one/12.mp4"));
        }
    }

    @Test public void explicitDifferentSeasonStillCannotMatch() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行 第二季", 200, 1);
            assertTrue(fixture.adapter().resolveEpisode(SelectorSourceParityDeviceTest.withKnownSeries(request("星海航行", 1),Set.of("星海航行 第二季")), null, ignored -> { }).isEmpty());
        }
    }

    @Test public void similarPartNameUsesChannelNumbersWithoutAnExtraYearVeto() throws Exception {
        for (int count : new int[]{13, 24}) try (Fixture fixture = new Fixture()) {
            fixture.add("one", "星海航行 第2集", 200, count);
            List<AnimekoJsonApiAdapter.ResolvedStream> rows = fixture.adapter().resolveEpisode(
                    SelectorSourceParityDeviceTest.continuingRequest(), null, ignored -> { });
            if (count == 13) { assertEquals(1,rows.size());assertTrue(rows.get(0).url.endsWith("/one/1.mp4")); }
            else { assertEquals(1, rows.size()); assertTrue(rows.get(0).url.endsWith("/one/12.mp4")); }
        }
    }

    static final class Fixture implements AutoCloseable {
        boolean delayedPlay;
        final SelectorSourceParityDeviceTest.Site site = new SelectorSourceParityDeviceTest.Site();
        Fixture() throws Exception { site.jsonSearch = true; }
        void add(String id, String title, int status, int count) throws Exception {
            site.add(id, title, status, count, "");
            JSONArray episodes = new JSONArray();
            for (int number = 1; number <= count; number++) episodes.put(new JSONObject()
                    .put("id", id + "-" + number).put("name", "第" + number + "集").put("number", number)
                    .put("video", "http://127.0.0.1:" + site.server.getLocalPort() + "/media/" + id + "/" + number + ".mp4"));
            site.bodies.put("/" + id, new JSONObject().put("episodes", episodes).toString());
        }
        AnimekoJsonApiAdapter adapter() throws Exception {
            JSONObject search = new JSONObject().put("baseUrl", "http://127.0.0.1:" + site.server.getLocalPort())
                    .put("requestInterval", 0).put("autoMatch", new JSONObject().put("searchUseOnlyFirstWord", false)
                            .put("searchUseSubjectNamesCount", site.primaryCount))
                    .put("search", new JSONObject().put("request", new JSONObject().put("url", "/search?q={keyword}"))
                            .put("selectItems", "$.items[*]").put("selectName", "$.name").put("selectId", "$.id").put("subjectUrlTemplate", "/{id}"))
                    .put("subject", new JSONObject().put("request", new JSONObject().put("url", "/{id}"))
                            .put("episodes", new JSONObject().put("selectEpisodes", "$.episodes[*]").put("selectId", "$.id")
                                    .put("selectName", "$.name").put("selectSort", "$.number").put("selectVideoUrl", delayedPlay ? "" : "$.video")
                                    .put("episodeUrlTemplate", "/play/{id}")));
            if (delayedPlay) search.put("play", new JSONObject().put("request", new JSONObject().put("url", "/parse"))
                    .put("selectVideoUrl", "$.url"));
            JSONObject source = new JSONObject().put("id", "xifan-dongman-next").put("factoryId", "json-api").put("version", 1)
                    .put("arguments", new JSONObject().put("name", "Fixture").put("searchConfig", search));
            String feed = new JSONObject().put("mediaSources", new JSONArray().put(source)).toString();
            return new AnimekoJsonApiAdapter(AnimekoDefaultMediaSources.parseFeed("css1", feed.getBytes(StandardCharsets.UTF_8)).get(0));
        }
        @Override public void close() throws Exception { site.close(); }
    }
}
