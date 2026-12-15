package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.*;
import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;

public final class CanonicalMatchPolicyTest {
    private static CatalogModels.Subject subject(String provider, String id, String title,
            String original, String date) {
        return new CatalogModels.Subject(CatalogIdentity.fromSource(provider, "subject", id),
                title, original, "", "", date, "", 2, 12, 0);
    }
    private static CatalogModels.Episode episode(CatalogModels.Subject parent, String id,
            int type, double sort) {
        return new CatalogModels.Episode(CatalogIdentity.fromSource(parent.identity.provider,
                "episode", id), parent.identity, type, sort, "", "", "", "", "", 0);
    }
    @Test public void requiresKnownYearExactTitleAndCompleteUnambiguousSearch() {
        CatalogModels.Subject source = subject("animeko_src_senzhiwu-dongman", "site", "作品", "", "2023");
        CatalogModels.Subject same = subject("animeko", "11", "作品", "日本語", "2023-10-01");
        CatalogModels.Subject sequel = subject("animeko", "12", "作品", "日本語", "2024-01-01");
        assertEquals(same, CanonicalMatchPolicy.uniqueSubject(source, Arrays.asList(same, sequel), true));
        assertNull(CanonicalMatchPolicy.uniqueSubject(source, Arrays.asList(same, sequel), false));
        assertNull(CanonicalMatchPolicy.uniqueSubject(subject(source.identity.provider, "x", "作品", "", ""),
                Collections.singletonList(same), true));
        assertNull(CanonicalMatchPolicy.uniqueSubject(source, Arrays.asList(same,
                subject("animeko", "13", "作品", "", "2023")), true));
        assertNull(CanonicalMatchPolicy.uniqueSubject(source, Collections.singletonList(
                subject("animeko", "14", "作品 特别篇", "", "2023")), true));
    }
    @Test public void episodeRequiresMatchingParentTypeNumberAndUniqueId() {
        CatalogModels.Subject site = subject("animeko_src_senzhiwu-dongman", "site", "作品", "", "2023");
        CatalogModels.Subject standard = subject("animeko", "11", "作品", "", "2023");
        CatalogModels.Subject other = subject("animeko", "12", "作品", "", "2023");
        CatalogModels.Episode target = episode(site, "s1", 0, 1);
        CatalogModels.Episode normal = episode(standard, "e1", 0, 1);
        assertEquals(normal, CanonicalMatchPolicy.uniqueEpisode(target, standard.identity,
                Arrays.asList(episode(other, "wrong", 0, 1), episode(standard, "sp", 1, 1), normal), true));
        assertNull(CanonicalMatchPolicy.uniqueEpisode(target, standard.identity,
                Arrays.asList(normal, episode(standard, "e2", 0, 1)), true));
        assertNull(CanonicalMatchPolicy.uniqueEpisode(target, standard.identity,
                Collections.singletonList(normal), false));
    }

    @Test public void fallbackRequiresBothSameValidatedStandardIds() {
        assertTrue(CanonicalMatchPolicy.sameStandardEpisode("matched", "400602", "1227087", "matched", "400602", "1227087"));
        assertFalse(CanonicalMatchPolicy.sameStandardEpisode("matched", "400602", "1227087", "matched", "400603", "1227087"));
        assertFalse(CanonicalMatchPolicy.sameStandardEpisode("matched", "400602", "1227087", "matched", "400602", "1227088"));
        assertFalse(CanonicalMatchPolicy.sameStandardEpisode("matched", "400602", "1227087", "source_year_missing", "400602", "1227087"));
        assertFalse(CanonicalMatchPolicy.sameStandardEpisode("matched", "", "1227087", "matched", "", "1227087"));
        assertFalse(CanonicalMatchPolicy.sameStandardEpisode("matched", "400602", "0", "matched", "400602", "0"));
        assertFalse(CanonicalMatchPolicy.sameStandardEpisode("matched", null, "1", "matched", null, "1"));
        assertFalse(CanonicalMatchPolicy.sameStandardEpisode("matched", "9999999999999999999", "1", "matched", "9999999999999999999", "1"));
    }

    @Test public void explicitLabSessionRejectsAChangedCanonicalEpisode() {
        assertTrue(CanonicalMatchPolicy.matchesExpectedEpisode("1227087", "1227087"));
        assertFalse(CanonicalMatchPolicy.matchesExpectedEpisode("1227087", "1227088"));
        assertFalse(CanonicalMatchPolicy.matchesExpectedEpisode("0", "0"));
        assertFalse(CanonicalMatchPolicy.matchesExpectedEpisode(null, "1227087"));
        assertTrue(CanonicalMatchPolicy.matchesExpectedEpisode("", "1227087"));
    }

    @Test public void independentlyMatchedSourcesCannotCrossIntoASequel() {
        CatalogModels.Subject sourceA = subject("animeko_src_first", "a", "作品", "", "2023");
        CatalogModels.Subject sourceB = subject("animeko_src_second", "b", "作品", "", "2023");
        CatalogModels.Subject sequelSource = subject("animeko_src_second", "c", "作品", "", "2024");
        CatalogModels.Subject standard = subject("animeko", "11", "作品", "", "2023");
        CatalogModels.Subject sequel = subject("animeko", "12", "作品", "", "2024");
        java.util.List<CatalogModels.Subject> results = Arrays.asList(standard, sequel);
        CatalogModels.Subject mappedA = CanonicalMatchPolicy.uniqueSubject(sourceA, results, true);
        CatalogModels.Subject mappedB = CanonicalMatchPolicy.uniqueSubject(sourceB, results, true);
        CatalogModels.Subject mappedSequel = CanonicalMatchPolicy.uniqueSubject(sequelSource, results, true);
        CatalogModels.Episode a = CanonicalMatchPolicy.uniqueEpisode(episode(sourceA, "a1", 0, 1),
                mappedA.identity, Collections.singletonList(episode(standard, "101", 0, 1)), true);
        CatalogModels.Episode b = CanonicalMatchPolicy.uniqueEpisode(episode(sourceB, "b1", 0, 1),
                mappedB.identity, Collections.singletonList(episode(standard, "101", 0, 1)), true);
        CatalogModels.Episode c = CanonicalMatchPolicy.uniqueEpisode(episode(sequelSource, "c1", 0, 1),
                mappedSequel.identity, Collections.singletonList(episode(sequel, "201", 0, 1)), true);
        assertTrue(CanonicalMatchPolicy.sameStandardEpisode("matched", mappedA.identity.remoteKey,
                a.identity.remoteKey, "matched", mappedB.identity.remoteKey, b.identity.remoteKey));
        assertFalse(CanonicalMatchPolicy.sameStandardEpisode("matched", mappedA.identity.remoteKey,
                a.identity.remoteKey, "matched", mappedSequel.identity.remoteKey, c.identity.remoteKey));
    }

    @Test public void aSiteWithNoAirDateMatchesOnATitleThatIsAlone() {
        CatalogModels.Subject source = subject("animeko_src_jibi-dongman", "site",
                "葬送的芙莉莲【全28集】", "", "");
        CatalogModels.Subject same = subject("animeko", "11", "葬送的芙莉莲", "葬送のフリーレン", "");
        CatalogModels.Subject other = subject("animeko", "12", "葬送的芙莉莲 第二季", "", "");
        org.junit.Assert.assertEquals(same,
                CanonicalMatchPolicy.uniqueSubjectWithoutYear(source,
                        java.util.Arrays.asList(same, other), true));
        // No year means the title must be unique all by itself.
        org.junit.Assert.assertNull(CanonicalMatchPolicy.uniqueSubjectWithoutYear(source,
                java.util.Arrays.asList(same, subject("animeko", "13", "葬送的芙莉莲", "", "")), true));
        org.junit.Assert.assertNull(CanonicalMatchPolicy.uniqueSubjectWithoutYear(source,
                java.util.Arrays.asList(same), false));
    }
}
