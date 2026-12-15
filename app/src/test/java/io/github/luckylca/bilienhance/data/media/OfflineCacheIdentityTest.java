package io.github.luckylca.bilienhance.data.media;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import org.junit.Test;
import static org.junit.Assert.*;

public final class OfflineCacheIdentityTest {
    private CatalogIdentity id(String provider, String kind, String key) { return CatalogIdentity.fromSource(provider, kind, key); }
    @Test public void identicalEpisodeNumbersFromDifferentProvidersDoNotCollide() {
        String a = OfflineCacheIdentity.key(id("animeko", "subject", "1"), id("animeko", "episode", "2"));
        String b = OfflineCacheIdentity.key(id("animeko_src_example", "subject", "1"), id("animeko_src_example", "episode", "2"));
        assertNotEquals(a, b); assertTrue(OfflineCacheIdentity.validKey(a));
    }
    @Test public void parentSubjectIsPartOfTheKey() {
        assertNotEquals(OfflineCacheIdentity.key(id("animeko", "subject", "1"), id("animeko", "episode", "2")),
                OfflineCacheIdentity.key(id("animeko", "subject", "2"), id("animeko", "episode", "2")));
    }
    @Test public void groupIsStableNegativeAndProviderScoped() {
        CatalogIdentity s = id("animeko", "subject", "406306");
        assertTrue(OfflineCacheIdentity.groupId(s) < 0);
        assertEquals(OfflineCacheIdentity.groupId(s), OfflineCacheIdentity.groupId(s));
        assertNotEquals(OfflineCacheIdentity.groupId(s), OfflineCacheIdentity.groupId(id("animeko_src_example", "subject", "406306")));
    }
    @Test public void mixedAndOfficialIdentitiesAreRejected() {
        try { OfflineCacheIdentity.key(id("animeko", "subject", "1"), id("bilibili", "episode", "2")); fail(); }
        catch (IllegalArgumentException expected) { }
        try { OfflineCacheIdentity.key(id("bilibili", "subject", "1"), id("bilibili", "episode", "2")); fail(); }
        catch (IllegalArgumentException expected) { }
    }
    @Test public void keysCannotBecomePathsOrNativeKeys() {
        assertFalse(OfflineCacheIdentity.validKey("ep_1_2")); assertFalse(OfflineCacheIdentity.validKey("../cache"));
        assertFalse(OfflineCacheIdentity.validKey(OfflineCacheIdentity.PREFIX + "0".repeat(63) + "/"));
    }
}
