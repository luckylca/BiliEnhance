package io.github.luckylca.bilienhance.data.danmaku;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class DanmakuOverlayLayoutTest {
    private static ThirdPartyDanmaku item(String text, long timeMs,
            ThirdPartyDanmaku.Location location) {
        return new ThirdPartyDanmaku("animeko_src_wedm", "s", timeMs, 0xFFFFFF, text, location);
    }

    @Test public void theSameItemAlwaysGetsTheSameLane() {
        ThirdPartyDanmaku one = item("这是谁啊", 66_027L, ThirdPartyDanmaku.Location.NORMAL);
        ThirdPartyDanmaku twin = item("这是谁啊", 66_027L, ThirdPartyDanmaku.Location.NORMAL);
        assertEquals(DanmakuOverlayLayout.laneOf(one, 8), DanmakuOverlayLayout.laneOf(twin, 8));
    }

    @Test public void lanesStayInsideTheRequestedRange() {
        for (int i = 0; i < 200; i++) {
            int lane = DanmakuOverlayLayout.laneOf(
                    item("行" + i, i * 1_000L, ThirdPartyDanmaku.Location.NORMAL), 8);
            assertTrue("lane " + lane, lane >= 0 && lane < 8);
        }
    }

    @Test public void anItemIsNotDrawnBeforeOrAfterItsTravelWindow() {
        ThirdPartyDanmaku one = item("x", 10_000L, ThirdPartyDanmaku.Location.NORMAL);
        assertTrue(DanmakuOverlayLayout.progressOf(one, 9_999L) < 0f);
        assertEquals(0f, DanmakuOverlayLayout.progressOf(one, 10_000L), 0.0001f);
        assertTrue(DanmakuOverlayLayout.progressOf(one, 14_000L) > 0f);
        assertTrue(DanmakuOverlayLayout.progressOf(one, 18_001L) < 0f);
    }

    @Test public void progressNeverExceedsOneScreen() {
        ThirdPartyDanmaku one = item("x", 0L, ThirdPartyDanmaku.Location.NORMAL);
        assertEquals(1f, DanmakuOverlayLayout.progressOf(one, 8_000L), 0.0001f);
        assertTrue(DanmakuOverlayLayout.progressOf(one, 7_999L) <= 1f);
    }

    @Test public void aLateRowStillGetsItsFullTravel() {
        // Dispatched at position 50 000 for a row stamped 20 000: its own clock would hide it at once.
        assertEquals(0f, DanmakuOverlayLayout.progressOf(20_000L, 50_000L, 50_000L), 0.0001f);
        assertTrue(DanmakuOverlayLayout.progressOf(20_000L, 50_000L, 54_000L) > 0f);
        assertTrue(DanmakuOverlayLayout.progressOf(20_000L, 50_000L, 58_001L) < 0f);
    }

    @Test public void topAndBottomAreFixedBandsNotScrollingLanes() {
        ThirdPartyDanmaku top = item("t", 0L, ThirdPartyDanmaku.Location.TOP);
        ThirdPartyDanmaku bottom = item("b", 0L, ThirdPartyDanmaku.Location.BOTTOM);
        ThirdPartyDanmaku normal = item("n", 0L, ThirdPartyDanmaku.Location.NORMAL);
        assertTrue(DanmakuOverlayLayout.isFixedBand(top));
        assertTrue(DanmakuOverlayLayout.isFixedBand(bottom));
        assertFalse(DanmakuOverlayLayout.isFixedBand(normal));
        assertTrue(DanmakuOverlayLayout.isFixedVisible(top, 1_000L));
        assertFalse(DanmakuOverlayLayout.isFixedVisible(top, 4_001L));
        assertFalse(DanmakuOverlayLayout.isFixedVisible(top, -1L));
    }
}
