package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

/** The keyword a CSS1 site row was found with is what makes its detail resolvable later. */
public final class SiteSourceQueryRegistryTest {
    private static final CatalogIdentity SITE_SUBJECT = CatalogIdentity.fromSource(
            "animeko_src_senzhiwu-dongman", "subject", "4242");
    private static final CatalogIdentity SITE_EPISODE = CatalogIdentity.fromSource(
            "animeko_src_senzhiwu-dongman", "episode", "4242-1");

    @Before public void reset() {
        SiteSourceQueryRegistry.clear();
    }

    @Test public void recordsAndReturnsTheKeywordForASiteSubject() {
        SiteSourceQueryRegistry.remember(SITE_SUBJECT, "  葬送的芙莉莲  ");
        assertEquals("葬送的芙莉莲", SiteSourceQueryRegistry.queryFor(SITE_SUBJECT));
    }

    @Test public void nativeAndBilibiliProvidersAreNeverRecorded() {
        SiteSourceQueryRegistry.remember(CatalogIdentity.fromSource("animeko", "subject", "400602"),
                "葬送的芙莉莲");
        SiteSourceQueryRegistry.remember(CatalogIdentity.fromSource("bangumi", "subject", "400602"),
                "葬送的芙莉莲");
        assertEquals("", SiteSourceQueryRegistry.queryFor(
                CatalogIdentity.fromSource("animeko", "subject", "400602")));
        assertEquals("", SiteSourceQueryRegistry.queryFor(
                CatalogIdentity.fromSource("bangumi", "subject", "400602")));
    }

    @Test public void episodesAndOtherKindsCarryNoKeyword() {
        SiteSourceQueryRegistry.remember(SITE_EPISODE, "葬送的芙莉莲");
        assertEquals("", SiteSourceQueryRegistry.queryFor(SITE_EPISODE));
        assertTrue(SiteSourceQueryRegistry.isSiteProvider(SITE_EPISODE.provider));
    }

    @Test public void emptyAndOversizedKeywordsAreRefused() {
        SiteSourceQueryRegistry.remember(SITE_SUBJECT, "   ");
        assertEquals("", SiteSourceQueryRegistry.queryFor(SITE_SUBJECT));
        StringBuilder oversized = new StringBuilder();
        for (int index = 0; index < 101; index++) oversized.append('a');
        SiteSourceQueryRegistry.remember(SITE_SUBJECT, oversized.toString());
        assertEquals("", SiteSourceQueryRegistry.queryFor(SITE_SUBJECT));
    }

    @Test public void keysAreProviderScopedSoDifferentSitesNeverShareAKeyword() {
        CatalogIdentity otherSite = CatalogIdentity.fromSource(
                "animeko_src_wedm", "subject", "4242");
        SiteSourceQueryRegistry.remember(SITE_SUBJECT, "葬送的芙莉莲");
        SiteSourceQueryRegistry.remember(otherSite, "Frieren");
        assertEquals("葬送的芙莉莲", SiteSourceQueryRegistry.queryFor(SITE_SUBJECT));
        assertEquals("Frieren", SiteSourceQueryRegistry.queryFor(otherSite));
        assertEquals("", SiteSourceQueryRegistry.queryFor(
                CatalogIdentity.fromSource("animeko_src_wedm", "subject", "9999")));
    }

    @Test public void siteProviderDetectionIsExact() {
        assertTrue(SiteSourceQueryRegistry.isSiteProvider("animeko_src_jibi-dongman"));
        assertFalse(SiteSourceQueryRegistry.isSiteProvider("animeko"));
        assertFalse(SiteSourceQueryRegistry.isSiteProvider("animeko_src"));
        assertFalse(SiteSourceQueryRegistry.isSiteProvider("bilibili"));
        assertFalse(SiteSourceQueryRegistry.isSiteProvider(null));
    }
}
