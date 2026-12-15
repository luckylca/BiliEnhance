package io.github.luckylca.bilienhance.data.catalog;

import org.junit.Test;
import static org.junit.Assert.*;

public final class NativePlaybackSourceKeyTest {
    @Test public void admitsTheExplicitlyAuthorizedBundledCustomSource() {
        assertTrue(CatalogProviderClient.isSafeAnimekoSourceKey("custom-source:dm84"));
        assertFalse(CatalogProviderClient.isSafeAnimekoSourceKey("custom-source:unknown"));
        assertFalse(CatalogProviderClient.isSafeAnimekoSourceKey("custom-source:dm84/other"));
    }
    @Test public void keepsUpstreamNamespacedMetadataCompatible() {
        assertTrue(CatalogProviderClient.isSafeAnimekoSourceKey("animeko-source:css1:haixing-dongman"));
        assertFalse(CatalogProviderClient.isSafeAnimekoSourceKey("animeko-source:"));
    }
    @Test public void rejectsWhitespaceControlsAndEmptyKeys() {
        assertFalse(CatalogProviderClient.isSafeAnimekoSourceKey(null));
        assertFalse(CatalogProviderClient.isSafeAnimekoSourceKey(""));
        assertFalse(CatalogProviderClient.isSafeAnimekoSourceKey("animeko-source:css1:bad name"));
        assertFalse(CatalogProviderClient.isSafeAnimekoSourceKey("custom-source:dm84\n"));
    }
}
