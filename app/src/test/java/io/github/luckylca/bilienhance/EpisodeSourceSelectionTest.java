package io.github.luckylca.bilienhance;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

public final class EpisodeSourceSelectionTest {
    @Test public void sourceIndexAppliesOnlyToEpisodeThatProducedItsResponse() {
        EpisodeSourceSelection selection = new EpisodeSourceSelection(401L, 2);

        assertEquals(Integer.valueOf(2), selection.sourceIndexFor(401L));
        assertNull(selection.sourceIndexFor(402L));
    }

    @Test public void rejectsInvalidEpisodeAndSourceIndexes() {
        try {
            new EpisodeSourceSelection(0L, 0);
            fail("expected invalid synthetic episode rejection");
        } catch (IllegalArgumentException expected) { }

        try {
            new EpisodeSourceSelection(401L, -1);
            fail("expected negative response-local source index rejection");
        } catch (IllegalArgumentException expected) { }
    }
}
