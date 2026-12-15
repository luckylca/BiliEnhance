package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import org.junit.Test;

public final class SourceMetadataCacheTest {
    @Test public void respectsExpiryAndRejectsClockReversal() {
        SourceMetadataCache<String, String> cache = new SourceMetadataCache<>(2);
        cache.put("revision-a/query", "value", 100, 50);
        assertEquals("value", cache.get("revision-a/query", 149));
        assertNull(cache.get("revision-a/query", 150));
        cache.put("revision-a/query", "value", 100, 50);
        assertNull(cache.get("revision-a/query", 99));
        cache.put("disabled", "value", 100, 0);
        assertNull(cache.get("disabled", 100));
    }

    @Test public void keepsRevisionKeysIndependentAndEvictsLeastRecentlyUsed() {
        SourceMetadataCache<String, String> cache = new SourceMetadataCache<>(2);
        cache.put("revision-a/query", "a", 100, 1000);
        cache.put("revision-b/query", "b", 100, 1000);
        assertEquals("a", cache.get("revision-a/query", 101));
        cache.put("revision-c/query", "c", 102, 1000);
        assertNull(cache.get("revision-b/query", 103));
        assertEquals("a", cache.get("revision-a/query", 103));
        assertEquals("c", cache.get("revision-c/query", 103));
    }
}
