package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.*;

import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;

public final class CatalogSearchSnapshotCacheTest {
    @Test public void snapshotsAreImmutableAndExpire() {
        CatalogSearchSnapshotCache<String> cache = new CatalogSearchSnapshotCache<>(2, 100);
        ArrayList<String> rows = new ArrayList<>(Arrays.asList("one", "two"));
        cache.put("search", rows, true, 1000);
        rows.clear();
        assertEquals(2, cache.get("search", 1100).rows.size());
        assertTrue(cache.get("search", 1100).partial);
        assertNull(cache.get("search", 1101));
    }

    @Test public void boundedCacheEvictsLeastRecentlyUsedAndRejectsClockRollback() {
        CatalogSearchSnapshotCache<String> cache = new CatalogSearchSnapshotCache<>(2, 100);
        cache.put("a", Arrays.asList("a"), false, 1000);
        cache.put("b", Arrays.asList("b"), false, 1000);
        assertNotNull(cache.get("a", 1001));
        cache.put("c", Arrays.asList("c"), false, 1002);
        assertNull(cache.get("b", 1002));
        assertNull(cache.get("a", 999));
    }
}
