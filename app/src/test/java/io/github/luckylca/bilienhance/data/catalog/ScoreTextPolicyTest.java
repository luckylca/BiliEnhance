package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class ScoreTextPolicyTest {

    @Test public void twoDigitsBecomeOneDecimal() {
        assertEquals("8.7", ScoreTextPolicy.figure(87));
        assertEquals("10.0", ScoreTextPolicy.figure(100));
        assertEquals("6.0", ScoreTextPolicy.figure(60));
    }

    @Test public void anUnscoredEntryRendersNothingRatherThanZero() {
        assertEquals("", ScoreTextPolicy.figure(0));
        assertEquals("", ScoreTextPolicy.figure(-5));
        assertEquals("", ScoreTextPolicy.figure(101));
    }

    @Test public void theScoreAlwaysCarriesWhereItCameFrom() {
        assertEquals("AniList 8.7", ScoreTextPolicy.labelled(87, "AniList"));
        assertEquals("8.7", ScoreTextPolicy.labelled(87, ""));
        assertEquals("", ScoreTextPolicy.labelled(0, "AniList"));
    }
}
