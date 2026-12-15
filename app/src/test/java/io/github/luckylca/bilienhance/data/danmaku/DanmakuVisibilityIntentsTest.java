package io.github.luckylca.bilienhance.data.danmaku;

import org.junit.Test;
import static org.junit.Assert.*;

public final class DanmakuVisibilityIntentsTest {
    @Test public void hideAndShowAreConsumedOnce() {
        DanmakuVisibilityIntents intents = new DanmakuVisibilityIntents();
        Object layer = new Object();
        intents.record(layer, "route/episode", false, 1000);
        assertEquals(Boolean.FALSE, intents.consume(layer, "route/episode", 1100));
        assertNull(intents.consume(layer, "route/episode", 1101));
        intents.record(layer, "route/episode", true, 1200);
        assertEquals(Boolean.TRUE, intents.consume(layer, "route/episode", 1300));
    }

    @Test public void anotherLayerCannotReadOrOverwriteTheIntent() {
        DanmakuVisibilityIntents intents = new DanmakuVisibilityIntents();
        Object first = new Object(), second = new Object();
        intents.record(first, "same-route/episode", false, 1000);
        intents.record(second, "same-route/episode", true, 1001);
        assertEquals(Boolean.FALSE, intents.consume(first, "same-route/episode", 1100));
        assertEquals(Boolean.TRUE, intents.consume(second, "same-route/episode", 1100));
    }

    @Test public void reusedLayerCannotCarryStateAcrossEpisodes() {
        DanmakuVisibilityIntents intents = new DanmakuVisibilityIntents();
        Object layer = new Object();
        intents.record(layer, "route/e1", false, 1000);
        assertNull(intents.consume(layer, "route/e2", 1100));
    }

    @Test public void reusedLayerCannotCarryStateAcrossRoutes() {
        DanmakuVisibilityIntents intents = new DanmakuVisibilityIntents();
        Object layer = new Object();
        intents.record(layer, "first/e1", false, 1000);
        assertNull(intents.consume(layer, "second/e1", 1100));
    }

    @Test public void staleOrBackwardsClockIsIgnored() {
        DanmakuVisibilityIntents intents = new DanmakuVisibilityIntents();
        Object layer = new Object();
        intents.record(layer, "route/e1", false, 1000);
        assertNull(intents.consume(layer, "route/e1", 1601));
        intents.record(layer, "route/e1", false, 2000);
        assertNull(intents.consume(layer, "route/e1", 1999));
    }
}
