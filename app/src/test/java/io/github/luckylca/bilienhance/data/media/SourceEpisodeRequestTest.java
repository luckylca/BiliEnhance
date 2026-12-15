package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import io.github.luckylca.bilienhance.data.catalog.CatalogModels;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class SourceEpisodeRequestTest {
    @Test public void annualPartDerivesCombinedBaseFromOwnAliasesWhenRelationsOmitIt() {
        SourceEpisodeRequest request = annualRequest(77, 78);
        assertTrue(request.seriesBases.contains("凡人修仙传"));
        assertTrue(request.canMatchCombinedPage("凡人修仙传"));
        assertFalse(request.acceptsPage("凡人修仙传"));
        assertFalse(request.canMatchCombinedPage("凡人修仙传 第四季"));
        assertFalse(request.canMatchCombinedPage("凡人修仙传之凡人风起天南"));
        assertTrue(request.onlineQueries(1, true, String::trim).contains("凡人修仙传"));
        assertTrue(request.onlineQueries(1, true,
                name -> SourceEpisodeRequest.onlineKeyword(name, new org.json.JSONObject())).isEmpty());
    }

    @Test public void combinedBaseNeedsConsistentCatalogSortAndLocalNumbers() {
        SourceEpisodeRequest inconsistent = annualRequest(77, 79);
        assertFalse(inconsistent.canMatchCombinedPage("凡人修仙传"));
        SourceEpisodeRequest localOnly = annualRequest(1, 2);
        assertFalse(localOnly.canMatchCombinedPage("凡人修仙传"));
    }

    private static SourceEpisodeRequest annualRequest(int firstSort, int secondSort) {
        CatalogIdentity identity = CatalogIdentity.fromSource("animeko", "subject", "406306");
        CatalogModels.Subject subject = new CatalogModels.Subject(identity, "凡人修仙传 新年番", "",
                "", "", "", "", 2, 48, 0);
        CatalogModels.Episode first = episode(identity, "1202370", firstSort);
        CatalogModels.Episode next = episode(identity, "1202371", secondSort);
        return new SourceEpisodeRequest(subject, first, 1, Arrays.asList(first, next),
                Map.of("1202370", 1, "1202371", 2),
                new LinkedHashSet<>(Arrays.asList("凡人修仙传 第三季", "凡人修仙传 星海飞驰篇")),
                false, Collections.emptySet(), null, Collections.emptySet());
    }

    @Test public void torrentRejectsConflictingSeasonEvenWhenAnotherTitleMatches() {
        CatalogIdentity identity = CatalogIdentity.fromSource("animeko", "subject", "248175");
        String own = "辉夜大小姐想让我告白～天才们的恋爱头脑战～";
        String sibling = "辉夜大小姐想让我告白？～天才们的恋爱头脑战～";
        CatalogModels.Subject subject = new CatalogModels.Subject(identity, own,
                "Kaguya-sama wa Kokurasetai", "", "", "", "", 2, 12, 0);
        CatalogModels.Episode ep = episode(identity, "850264", 1);
        CatalogModels.Episode next = episode(identity, "850265", 2);
        SourceEpisodeRequest request = new SourceEpisodeRequest(subject, ep, 1,
                Arrays.asList(ep, next), Map.of("850264", 1, "850265", 2),
                Collections.emptySet(), true, java.util.Set.of(own, sibling), null);
        assertTrue(AnimekoBtSource.matchesRelease("[Team][" + own + "][01]", request.aliases, 1, request));
        assertFalse(AnimekoBtSource.matchesRelease("[Team][" + sibling + "][01]", request.aliases, 1, request));
        assertFalse(AnimekoBtSource.matchesRelease("[Team][" + own
                + "_Kaguya-sama wa Kokurasetai~第二季][01]", request.aliases, 1, request));
        assertFalse(AnimekoBtSource.matchesBatch("[Team][" + own
                + "_Kaguya-sama wa Kokurasetai S2][01-12]", request.aliases, 1, request));
        // Upstream WEB discovery preserves decorated fuzzy candidates; BT keeps its exact guard above.
        assertTrue(request.acceptsCandidatePage(sibling + " 国语版"));
    }

    @Test public void queryRemovesTitleDecorationButPreservesSeasonSuffix() {
        assertEquals("推しの子 第2期", SourceEpisodeRequest.plainTitle("【推しの子】 第2期"));
        assertEquals("我推的孩子", SourceEpisodeRequest.plainTitle("【我推的孩子】"));
        assertEquals("我推的孩子 第2季", SourceEpisodeRequest.plainTitle("《我推的孩子》／第２季"));
        assertEquals("我推的孩子", SourceEpisodeRequest.plainTitle("✨『我推的孩子』✨"));
        assertEquals("Fate stay night", SourceEpisodeRequest.plainTitle("Fate／stay　night"));
        assertEquals("C++", SourceEpisodeRequest.plainTitle("Ｃ＋＋"));
        assertEquals("", SourceEpisodeRequest.plainTitle("【】／《》"));
    }

    @Test public void searchKeepsPrimaryLiteralsAndMatchKeepsSeasonAndMeaningfulSymbols() {
        CatalogIdentity identity = CatalogIdentity.fromSource("animeko", "subject", "443428");
        CatalogModels.Subject subject = new CatalogModels.Subject(identity, "《我推的孩子》／第２季",
                "【推しの子】 第2期", "", "", "", "", 2, 1, 0);
        CatalogModels.Episode episode = episode(identity, "101", 12);
        SourceEpisodeRequest request = new SourceEpisodeRequest(subject, episode, 1,
                Collections.singletonList(episode), Collections.singletonMap("101", 1),
                new LinkedHashSet<>(Arrays.asList("Oshi no Ko Season 2", "Oshi no Ko 2",
                        "Other name", "More aliases")), false);

        assertEquals(Arrays.asList("《我推的孩子》／第２季", "【推しの子】 第2期"),
                request.onlineQueries(2, false, String::trim));
        assertEquals(Collections.singletonList("《我推的孩子》／第２季"), request.onlineQueries(1, false,
                name -> SourceEpisodeRequest.onlineKeyword(name, new org.json.JSONObject())));
        assertTrue(SourceEpisodeRequest.matchesTitle(request.aliases, "我推的孩子 第2季"));
        assertFalse(SourceEpisodeRequest.matchesTitle(request.aliases, "我推的孩子"));
        assertFalse(SourceEpisodeRequest.matchesTitle(Collections.singletonList("C++"), "C"));
    }

    @Test public void packUsesCatalogEpisodesWithTheSameNumbering() {
        CatalogIdentity identity = CatalogIdentity.fromSource("animeko", "subject", "515759");
        CatalogModels.Subject subject = new CatalogModels.Subject(identity, "第二季", "",
                "", "", "", "", 2, 2, 0);
        CatalogModels.Episode first = episode(identity, "101", 29);
        CatalogModels.Episode second = episode(identity, "102", 32);
        Map<String, Integer> localNumbers = new HashMap<>();
        localNumbers.put("101", 1);
        localNumbers.put("102", 4);
        SourceEpisodeRequest request = new SourceEpisodeRequest(subject, first, 1,
                Arrays.asList(first, second), localNumbers, Collections.singleton("第二季"), false);

        assertTrue(request.includesBatch(1, 4, 1));
        assertTrue(request.includesBatch(29, 32, 29));
        assertFalse(request.includesBatch(1, 3, 1));
        assertFalse(request.includesBatch(29, 31, 29));
    }

    @Test public void relatedBaseIsOnlyASeparateQueryForContinuousNumbering() {
        CatalogIdentity identity = CatalogIdentity.fromSource("animeko", "subject", "481211");
        CatalogModels.Subject subject = new CatalogModels.Subject(identity, "仙逆 年番", "",
                "", "", "", "", 2, 52, 0);
        CatalogModels.Episode first = episode(identity, "101", 25);
        CatalogModels.Episode last = episode(identity, "102", 76);
        Map<String, Integer> localNumbers = new HashMap<>();
        localNumbers.put("101", 1);
        localNumbers.put("102", 52);
        SourceEpisodeRequest request = new SourceEpisodeRequest(subject, first, 1,
                Arrays.asList(first, last), localNumbers, Collections.emptySet(), false,
                new LinkedHashSet<>(Arrays.asList("仙逆", "仙逆 年番", "仙逆 年番2", "其他作品")), null);

        assertEquals(Collections.singletonList("仙逆"), request.seriesBases);
        assertFalse(SourceEpisodeRequest.matchesTitle(request.aliases, "仙逆"));
        assertFalse(request.acceptsPage("仙逆"));
        assertTrue(request.isOtherSeriesPart("仙逆"));
        assertFalse(request.isOtherSeriesPart("仙逆 年番"));
        assertFalse(request.isOtherSeriesPart("其他网文"));
    }

    @Test public void seasonNumeralsAndPunctuationKeepSameTitle() {
        assertTrue(SourceEpisodeRequest.matchesTitle(
                Collections.singletonList("【我推的孩子】 第二季"), "我推的孩子 第２期"));
        assertFalse(SourceEpisodeRequest.matchesTitle(
                Collections.singletonList("【我推的孩子】 第二季"), "我推的孩子 第3期"));
    }

    @Test public void cacheFreshnessUsesNewestAiredRegularEpisodeAndPreservesLocalNumbering() {
        CatalogIdentity identity = CatalogIdentity.fromSource("animeko", "subject", "1");
        CatalogModels.Subject subject = new CatalogModels.Subject(identity, "Fixture", "", "", "", "", "", 2, 12, 0);
        CatalogModels.Episode first = new CatalogModels.Episode(
                CatalogIdentity.fromSource("animeko", "episode", "10"), identity, 0, 13,
                "", "", "", "2025-01-01", "", 0);
        CatalogModels.Episode latest = new CatalogModels.Episode(
                CatalogIdentity.fromSource("animeko", "episode", "11"), identity, 0, 14,
                "", "", "", "2025-01-08", "", 0);
        CatalogModels.Episode future = new CatalogModels.Episode(
                CatalogIdentity.fromSource("animeko", "episode", "12"), identity, 0, 15,
                "", "", "", "2025-01-15", "", 0);
        Map<String, Integer> numbers = new HashMap<>();
        numbers.put("10", 1); numbers.put("11", 2); numbers.put("12", 3);
        SourceEpisodeRequest request = new SourceEpisodeRequest(subject, first, 1,
                Arrays.asList(first, latest, future), numbers, new LinkedHashSet<>(), false);
        SourceEpisodeRequest probe = request.freshnessRequest(java.time.LocalDate.of(2025, 1, 10));
        assertEquals(latest.identity, probe.episode.identity);
        assertEquals(2, probe.localNumber);
        assertEquals(request.aliases, probe.aliases);
    }

    @Test public void unknownAirDatesUseRequestedEpisodeForCacheFreshness() {
        CatalogIdentity identity = CatalogIdentity.fromSource("animeko", "subject", "1");
        CatalogModels.Subject subject = new CatalogModels.Subject(identity, "Fixture", "", "", "", "", "", 2, 12, 0);
        CatalogModels.Episode first = episode(identity, "10", 1);
        SourceEpisodeRequest request = new SourceEpisodeRequest(subject, first, 1,
                Collections.singletonList(first), Collections.singletonMap("10", 1),
                new LinkedHashSet<>(), false);
        assertEquals(first.identity, request.freshnessRequest(java.time.LocalDate.of(2025, 1, 10)).episode.identity);
    }

    private static CatalogModels.Episode episode(CatalogIdentity subject, String key, int sort) {
        return new CatalogModels.Episode(CatalogIdentity.fromSource("animeko", "episode", key),
                subject, 0, sort, "", "", "", "", "", 0);
    }
}
