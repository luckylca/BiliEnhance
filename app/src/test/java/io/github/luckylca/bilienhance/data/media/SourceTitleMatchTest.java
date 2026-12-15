package io.github.luckylca.bilienhance.data.media;

import java.util.List;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public final class SourceTitleMatchTest {
    @Test public void comparesExactContainingAndSimilarNamesWithoutAQueryPrefixAlias() {
        assertEquals(SourceTitleMatch.SIMILAR, SourceTitleMatch.strength(List.of("作品 第二季"), "【作品】 第2期"));
        assertEquals(SourceTitleMatch.CONTAINS, SourceTitleMatch.strength(List.of("星海航行"), "星海航行 国语版"));
        assertEquals(SourceTitleMatch.SIMILAR, SourceTitleMatch.strength(List.of("银河探索者的旅程"), "银河探索者之旅程"));
        assertEquals(SourceTitleMatch.NONE, SourceTitleMatch.strength(List.of("C++"), "C"));
        assertEquals(SourceTitleMatch.CONTAINS, SourceTitleMatch.strength(List.of("K"), "K星计划"));
        assertEquals(SourceTitleMatch.NONE, SourceTitleMatch.strength(List.of("银河探索者的旅程"), "完全不同的其他作品"));
        assertEquals(SourceTitleMatch.NONE, SourceTitleMatch.strength(List.of("银河探索者 第2季"), "银河探索者 第二期 国语版"));
    }

    @Test public void webNamesUseUpstreamSimilarityInsteadOfGuessedSeasonVetoes() {
        SourceEpisodeRequest request = SelectorRequestFixture.request("银河探索者 第二季", Set.of());
        assertTrue(request.acceptsCandidatePage("银河探索者 第2季 国语版"));
        assertTrue(request.acceptsCandidatePage("银河探索者 第三季"));
        assertFalse(request.acceptsCandidatePage("银河探索者 III"));
        assertTrue(request.acceptsCandidatePage("银河探索者 第2季 剧场版"));
    }

    @Test public void discoveryDoesNotAddFuzzyNamesToExactAliasesOrTorrentMatching() {
        SourceEpisodeRequest request = SelectorRequestFixture.request("银河探索者的旅程", Set.of());
        assertTrue(request.acceptsCandidatePage("银河探索者之旅程"));
        assertFalse(request.acceptsPage("银河探索者之旅程"));
        assertFalse(request.aliases.contains("银河探索者之旅程"));
    }

    @Test public void formatMarkersUseCategoriesAndDoNotSplitOrdinaryWords() {
        assertEquals(Set.of("movie"), SourceTitleMatch.formats("MOVIE"));
        assertEquals(Set.of("movie"), SourceTitleMatch.formats("作品 劇場版"));
        assertEquals(Set.of(), SourceTitleMatch.formats("Novara"));
        assertEquals(Set.of("ova"), SourceTitleMatch.formats("作品 OVA"));
    }

    private static final class SelectorRequestFixture {
        static SourceEpisodeRequest request(String title, Set<String> aliases) {
            io.github.luckylca.bilienhance.data.catalog.CatalogIdentity id =
                    io.github.luckylca.bilienhance.data.catalog.CatalogIdentity.fromSource("animeko", "subject", "100");
            io.github.luckylca.bilienhance.data.catalog.CatalogModels.Subject subject =
                    new io.github.luckylca.bilienhance.data.catalog.CatalogModels.Subject(id, title, "", "", "", "", "", 2, 1, 0);
            io.github.luckylca.bilienhance.data.catalog.CatalogModels.Episode episode =
                    new io.github.luckylca.bilienhance.data.catalog.CatalogModels.Episode(
                            io.github.luckylca.bilienhance.data.catalog.CatalogIdentity.fromSource("animeko", "episode", "101"),
                            id, 0, 1, "", "", "", "", "", 0);
            return new SourceEpisodeRequest(subject, episode, 1, List.of(episode), java.util.Map.of("101", 1), aliases, false);
        }
    }
}
