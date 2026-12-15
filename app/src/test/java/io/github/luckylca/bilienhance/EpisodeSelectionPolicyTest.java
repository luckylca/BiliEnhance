package io.github.luckylca.bilienhance;

import org.junit.Test;

import java.util.concurrent.ConcurrentHashMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class EpisodeSelectionPolicyTest {
    @Test public void selectsDefaultWhenRouteHasNoSelection() {
        ConcurrentHashMap<String, Long> selected = new ConcurrentHashMap<>();

        EpisodeSelectionPolicy.Result result = EpisodeSelectionPolicy.selectDefaultIfUnselected(
                selected, "route-a", 1L, episodeId -> false);

        assertTrue(result.changed);
        assertNull(result.previousEpisodeId);
        assertEquals(Long.valueOf(1L), selected.get("route-a"));
    }

    @Test public void preservesAValidNonDefaultUserSelection() {
        ConcurrentHashMap<String, Long> selected = new ConcurrentHashMap<>();
        selected.put("route-a", 5L);

        EpisodeSelectionPolicy.Result result = EpisodeSelectionPolicy.selectDefaultIfUnselected(
                selected, "route-a", 1L, episodeId -> episodeId == 5L);

        assertFalse(result.changed);
        assertEquals(Long.valueOf(5L), result.previousEpisodeId);
        assertEquals(Long.valueOf(5L), selected.get("route-a"));
    }

    @Test public void replacesASelectionThatIsNoLongerRegistered() {
        ConcurrentHashMap<String, Long> selected = new ConcurrentHashMap<>();
        selected.put("route-a", 99L);

        EpisodeSelectionPolicy.Result result = EpisodeSelectionPolicy.selectDefaultIfUnselected(
                selected, "route-a", 1L, episodeId -> false);

        assertTrue(result.changed);
        assertEquals(Long.valueOf(99L), result.previousEpisodeId);
        assertEquals(Long.valueOf(1L), selected.get("route-a"));
    }

    @Test public void doesNotOverwriteAnExplicitSelectionRacingWithDefaulting() {
        ConcurrentHashMap<String, Long> selected = new ConcurrentHashMap<>();
        selected.put("route-a", 2L);

        EpisodeSelectionPolicy.Result result = EpisodeSelectionPolicy.selectDefaultIfUnselected(
                selected, "route-a", 1L, episodeId -> {
                    selected.put("route-a", 7L);
                    return false;
                });

        assertFalse(result.changed);
        assertEquals(Long.valueOf(7L), selected.get("route-a"));
    }
}
