package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class CatalogPlaybackCapabilitiesTest {
    @Test public void onlyProvidersWithAnImplementedNativeResolverAreRoutable() {
        assertTrue(CatalogPlaybackCapabilities.hasNativeResolver("animeko"));
        assertFalse(CatalogPlaybackCapabilities.hasNativeResolver("bangumi"));
        assertFalse(CatalogPlaybackCapabilities.hasNativeResolver("fongmi"));
        assertFalse(CatalogPlaybackCapabilities.hasNativeResolver(""));
        assertFalse(CatalogPlaybackCapabilities.hasNativeResolver(null));
    }
}
