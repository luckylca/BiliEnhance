package io.github.luckylca.bilienhance.data.danmaku;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ChronosWorkInfoPolicyTest {

    @Test public void aSiteEpisodeWithNoDurationDoesNotZeroTheTimeline() {
        assertEquals("a zero duration would leave the renderer with no span",
                ChronosWorkInfoPolicy.DEFAULT_DURATION_MS, ChronosWorkInfoPolicy.durationMs(0L, 0L));
        assertTrue(ChronosWorkInfoPolicy.durationWasDefaulted(0L, -1L));
        assertFalse(ChronosWorkInfoPolicy.durationWasDefaulted(0L, 1_425_000L));
    }

    @Test public void theRoutesOwnDurationOutranksTheStandardEpisodes() {
        assertEquals(1_425_000L, ChronosWorkInfoPolicy.durationMs(1_425_000L, 1_440_000L));
        assertEquals(1_440_000L, ChronosWorkInfoPolicy.durationMs(0L, 1_440_000L));
    }

    @Test public void theRowCountStaysInsideTheContractRange() {
        assertEquals(0, ChronosWorkInfoPolicy.dmCount(-5));
        assertEquals(0, ChronosWorkInfoPolicy.dmCount(0));
        assertEquals(83, ChronosWorkInfoPolicy.dmCount(83));
        assertEquals(ChronosWorkInfoPolicy.MAX_DM_COUNT, ChronosWorkInfoPolicy.dmCount(10_000));
    }

    @Test public void aBlankTitleFallsBackInsteadOfSendingWhitespace() {
        assertEquals("第三方剧集", ChronosWorkInfoPolicy.title("   ", "第三方剧集"));
        assertEquals("第三方剧集", ChronosWorkInfoPolicy.title(null, "第三方剧集"));
        assertEquals("第 1 话", ChronosWorkInfoPolicy.title("  第 1 话 ", "第三方剧集"));
    }
}
