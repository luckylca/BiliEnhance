package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;
import org.json.JSONObject;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class SourceEpisodeMatchTest {
    @Test public void resourceFilteringKeepsNumberedVersionsWhenADescriptiveVersionAlsoMatches() {
        SourceEpisodeMatch<String> match = new SourceEpisodeMatch<>(1, 1, "开端", 0);
        match.consider("same", "plain", 1, "01", "plain");
        match.consider("same", "named", 1, "开端", "named");
        assertEquals(List.of("plain", "named"), new ArrayList<>(match.allMatchingResources().values()));
    }
    @Test public void prologueSuffixDisambiguatesRepeatedSeasonNumbers() {
        SourceEpisodeMatch<String> match=new SourceEpisodeMatch<>(73,1,"星海飞驰序章1",0);
        match.consider("same","ordinary",1,"第01集","ordinary");
        match.consider("same","prologue",1,"第01集序章","prologue");
        assertEquals(Map.of("same","prologue"),match.uniqueChannels());
    }
    @Test public void episodeLabelCannotOverrideADifferentNumber() {
        SourceEpisodeMatch<String> match=new SourceEpisodeMatch<>(73,1,"星海飞驰序章1",0);
        assertFalse(match.consider("same","wrong",2,"第02集序章","wrong"));
        assertTrue(match.uniqueChannels().isEmpty());
    }
    @Test public void twoDistinctProloguesWithTheSameNumberStillRemainAmbiguous() {
        SourceEpisodeMatch<String> match=new SourceEpisodeMatch<>(73,1,"星海飞驰序章1",0);
        match.consider("same","first",1,"第01集序章","first");
        match.consider("same","other",1,"序章第01集","other");
        assertTrue(match.hasAmbiguity());assertTrue(match.uniqueChannels().isEmpty());
    }
    @Test public void annualCombinedPageSelects77InsteadOfLocal1AndRejectsIncompleteChannels() {
        CatalogIdentity identity = CatalogIdentity.fromSource("animeko", "subject", "406306");
        CatalogModels.Subject subject = new CatalogModels.Subject(identity, "凡人修仙传 新年番", "",
                "", "", "", "", 2, 48, -1);
        CatalogModels.Episode first = new CatalogModels.Episode(
                CatalogIdentity.fromSource("animeko", "episode", "1202370"), identity,
                0, 77, "星海飞驰1", "", "", "", "", 0);
        CatalogModels.Episode next = new CatalogModels.Episode(
                CatalogIdentity.fromSource("animeko", "episode", "1202371"), identity,
                0, 78, "星海飞驰2", "", "", "", "", 0);
        SourceEpisodeRequest request = new SourceEpisodeRequest(subject, first, 1, List.of(first, next),
                Map.of("1202370", 1, "1202371", 2), Set.of(), false);
        List<String> rows = List.of("combined:1", "combined:76", "combined:77", "combined:124",
                "local:1", "local:48", "old:1", "old:76", "sparse:1", "sparse:77");
        assertEquals(Map.of("combined", "combined:77"), SourceEpisodeMatch.combinedSeriesMatches(
                rows, request, row -> row.split(":")[0], row -> row,
                row -> Integer.parseInt(row.split(":")[1])));
    }

    @Test public void relatedCombinedPageNeedsSeriesNumberAndPartBoundaryOnTheSameChannel() {
        CatalogIdentity subjectId = CatalogIdentity.fromSource("animeko", "subject", "518425");
        CatalogIdentity episodeId = CatalogIdentity.fromSource("animeko", "episode", "1442042");
        CatalogModels.Subject subject = new CatalogModels.Subject(subjectId, "凡人修仙传 第四季",
                "", "", "", "", "", 2, 52, -1);
        CatalogModels.Episode episode = new CatalogModels.Episode(episodeId, subjectId,
                0, 125, "外海风云1", "", "", "", "", 0);
        String combinedTitle = "凡人修仙传之凡人风起天南";
        SourceEpisodeRequest request = new SourceEpisodeRequest(subject, episode, 1, List.of(episode),
                Map.of("1442042", 1), Set.of(), false, Set.of(), null, Set.of(combinedTitle));
        assertTrue(request.canMatchCombinedPage(combinedTitle));
        assertFalse(request.canMatchCombinedPage("凡人修仙传 第五季"));

        List<String> rows = List.of("combined:1", "combined:124", "combined:125", "combined:126",
                "old:1", "old:24", "season:124", "season:125", "local:1", "local:2");
        assertEquals(Map.of("combined", "combined:125"), SourceEpisodeMatch.combinedSeriesMatches(
                rows, request, row -> row.split(":")[0], row -> row,
                row -> Integer.parseInt(row.split(":")[1])));
    }

    @Test public void splitSeasonUsesPartSeasonAndSeriesNumbers() throws Exception {
        AnimekoSplitSeason season = AnimekoSplitSeason.fromCatalog(new JSONObject(
                "{\"selfIndex\":1,\"baseNames\":[\"作品 第二季\"],\"otherSeasonNumbers\":[1],"
                + "\"parts\":[{\"subjectId\":20,\"names\":[\"作品 第二季 前半\"],\"firstSort\":13,\"episodeCount\":12,\"inlineSpecialCount\":1},"
                + "{\"subjectId\":21,\"firstSort\":25,\"episodeCount\":12}]}"), 21);
        assertEquals(AnimekoSplitSeason.Page.OTHER_SEASON,
                season.classify("作品 第一季", Collections.singletonList("作品 第二季 后半")));
        assertEquals(AnimekoSplitSeason.Page.SEASON,
                season.classify("作品 第二季", Collections.singletonList("作品 第二季 后半")));
        assertEquals(2, season.priority(AnimekoSplitSeason.Page.OWN, 1, 14, 25, 1, 1));
        assertEquals(0, season.priority(AnimekoSplitSeason.Page.SEASON, 1, 13, 25, 1, 13));
        assertEquals(2, season.priority(AnimekoSplitSeason.Page.SEASON, 1, 14, 25, 1, 13));
        assertEquals(2, season.priority(AnimekoSplitSeason.Page.SEASON, 13, 2, 25, 1, 13));
        assertEquals(1, season.priority(AnimekoSplitSeason.Page.SEASON, 25, 2, 25, 1, 25));
    }

    @Test public void acceptsBothNumberingSystemsOnIndependentChannels() {
        SourceEpisodeMatch<String> match = new SourceEpisodeMatch<>(29, 1, "那我们走吧", 0);
        assertTrue(match.consider("continuous", "29", 29, "第29集", "continuous-29"));
        assertTrue(match.consider("season", "01", 1, "第1集", "season-01"));
        assertFalse(match.consider("season", "02", 2, "第2集", "season-02"));
        assertEquals("continuous-29", match.uniqueChannels().get("continuous"));
        assertEquals("season-01", match.uniqueChannels().get("season"));
    }

    @Test public void conflictsWithinOneChannelNeedAnExactEpisodeName() {
        SourceEpisodeMatch<String> match = new SourceEpisodeMatch<>(29, 1, "那我们走吧", 0);
        match.consider("single", "29", 29, "第29集", "continuous-29");
        match.consider("single", "01", 1, "第1集", "season-01");
        assertTrue(match.hasAmbiguity());
        assertTrue(match.uniqueChannels().isEmpty());
        match.consider("single", "named", 1, "那我们走吧", "named");
        assertFalse(match.hasAmbiguity());
        assertEquals("named", match.uniqueChannels().get("single"));
    }

    @Test public void repeatedRowsForSameEpisodeDoNotCreateAmbiguity() {
        SourceEpisodeMatch<String> match = new SourceEpisodeMatch<>(1, 1, "标题", 0);
        match.consider("single", "01", 1, "第1集", "first");
        match.consider("single", "01", 1, "第1集", "duplicate");
        assertEquals("first", match.uniqueChannels().get("single"));
    }

    @Test public void tiedResourcesStayAvailableInsteadOfErasingTheChannel() {
        SourceEpisodeMatch<String> match = new SourceEpisodeMatch<>(1, 1, "", 0);
        match.consider("line", "dub", 1, "第1集 国语", "dub");
        match.consider("line", "sub", 1, "第1集 原声", "sub");
        assertEquals(List.of("dub", "sub"), new java.util.ArrayList<>(match.allBestCandidates().values()));
    }

    @Test public void specialNameCanMatchDecoratedLabelsButNormalNamesCannotOverrideNumber() {
        SourceEpisodeMatch<String> special = new SourceEpisodeMatch<>(1, 0, "海边的特别故事", 1);
        assertTrue(special.consider("line", "sp", 0, "海边的特别故事 高清版", "special"));
        SourceEpisodeMatch<String> ordinary = new SourceEpisodeMatch<>(1, 1, "海边的特别故事", 0);
        assertFalse(ordinary.consider("line", "ep2", 2, "海边的特别故事 高清版", "wrong"));
    }
}
