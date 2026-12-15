package io.github.luckylca.bilienhance;

import org.junit.Test;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.fail;

public final class EpisodeRouteKeyTest {
    private static EpisodeRouteKey key(String route, String subject, String episode) {
        return new EpisodeRouteKey(9_100_000_000_000_000_001L, route,
                CatalogIdentity.fromSource("animeko", "subject", subject),
                CatalogIdentity.fromSource("animeko", "episode", episode));
    }

    @Test public void detailReplyRebuildRetainsSameRouteAndProviderEpisodeIdentity() {
        EpisodeRouteKey initial = key("route-a", "subject-1", "episode-1");
        EpisodeRouteKey rebuilt = key("route-a", "subject-1", "episode-1");

        assertEquals(initial, rebuilt);
        assertEquals(initial.hashCode(), rebuilt.hashCode());
    }

    @Test public void identityDoesNotCrossRouteSubjectOrEpisode() {
        EpisodeRouteKey initial = key("route-a", "subject-1", "episode-1");

        assertNotEquals(initial, key("route-b", "subject-1", "episode-1"));
        assertNotEquals(initial, key("route-a", "subject-2", "episode-1"));
        assertNotEquals(initial, key("route-a", "subject-1", "episode-2"));
    }

    @Test public void rejectsInvalidRouteIdentity() {
        try {
            new EpisodeRouteKey(-1L, "route-a",
                    CatalogIdentity.fromSource("animeko", "subject", "subject-1"),
                    CatalogIdentity.fromSource("animeko", "episode", "episode-1"));
            fail("expected negative synthetic ID rejection");
        } catch (IllegalArgumentException expected) { }

        try {
            key("", "subject-1", "episode-1");
            fail("expected empty route token rejection");
        } catch (IllegalArgumentException expected) { }
    }
}
