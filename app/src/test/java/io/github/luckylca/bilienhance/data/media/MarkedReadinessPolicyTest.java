package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;

import io.github.luckylca.bilienhance.data.media.MarkedReadinessPolicy.Decision;
import org.junit.Test;

public class MarkedReadinessPolicyTest {

    private static final long TIMEOUT = 20_000L;

    @Test public void servesAsSoonAsTheSelectedEpisodeHasMedia() {
        assertEquals(Decision.SERVE,
                MarkedReadinessPolicy.decide(true, false, false, 0, TIMEOUT));
    }

    @Test public void servingWinsEvenWhenTheRouteAlreadyLeft() {
        assertEquals(Decision.SERVE,
                MarkedReadinessPolicy.decide(true, false, true, 19_000, TIMEOUT));
    }

    @Test public void waitsWhileTheLaunchingPageHasNotMarkedTheRouteForegroundYet() {
        // The regression: this returned "abandon" on the first poll, so the detail page's very
        // first playViewUnite request was denied with "no matching source" 1 ms after launch.
        assertEquals(Decision.WAIT,
                MarkedReadinessPolicy.decide(false, false, false, 1, TIMEOUT));
    }

    @Test public void keepsWaitingOnceTheRouteIsForeground() {
        assertEquals(Decision.WAIT,
                MarkedReadinessPolicy.decide(false, true, true, 5_000, TIMEOUT));
    }

    @Test public void abandonsImmediatelyWhenAForegroundRouteLeaves() {
        assertEquals(Decision.ABANDON_LEFT_FOREGROUND,
                MarkedReadinessPolicy.decide(false, false, true, 5_000, TIMEOUT));
    }

    @Test public void reportsTheNeverForegroundCaseAtTheDeadline() {
        assertEquals(Decision.ABANDON_NEVER_FOREGROUND,
                MarkedReadinessPolicy.decide(false, false, false, TIMEOUT, TIMEOUT));
    }

    @Test public void reportsATimeoutWhenTheRouteWasForegroundButMediaNeverArrived() {
        assertEquals(Decision.TIMED_OUT,
                MarkedReadinessPolicy.decide(false, true, true, TIMEOUT, TIMEOUT));
    }

    @Test public void keepsWaitingUpToButNotIncludingTheDeadline() {
        assertEquals(Decision.WAIT,
                MarkedReadinessPolicy.decide(false, true, true, TIMEOUT - 1, TIMEOUT));
        assertEquals(Decision.TIMED_OUT,
                MarkedReadinessPolicy.decide(false, true, true, TIMEOUT, TIMEOUT));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsANonPositiveTimeout() {
        MarkedReadinessPolicy.decide(false, true, true, 0, 0);
    }
}
