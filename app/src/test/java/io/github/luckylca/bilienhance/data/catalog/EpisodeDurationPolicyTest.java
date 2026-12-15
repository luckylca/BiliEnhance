package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class EpisodeDurationPolicyTest {

    @Test public void minutesAndSeconds() {
        assertEquals(1_440_000L, EpisodeDurationPolicy.millis("24:00"));
    }

    @Test public void hoursMinutesAndSeconds() {
        assertEquals(5_160_000L, EpisodeDurationPolicy.millis("1:26:00"));
    }

    @Test public void textThatIsNotAClockYieldsNothing() {
        assertEquals(0L, EpisodeDurationPolicy.millis("24分钟"));
        assertEquals(0L, EpisodeDurationPolicy.millis("unknown"));
        assertEquals(0L, EpisodeDurationPolicy.millis(""));
        assertEquals(0L, EpisodeDurationPolicy.millis(null));
    }

    @Test public void anOverlongFieldIsNotGuessed() {
        assertEquals(0L, EpisodeDurationPolicy.millis("1234:56"));
    }
}
