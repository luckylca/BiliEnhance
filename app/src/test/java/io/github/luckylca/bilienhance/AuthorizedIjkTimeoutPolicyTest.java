package io.github.luckylca.bilienhance;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class AuthorizedIjkTimeoutPolicyTest {
    @Test public void raisesOnlyTheSelectedAuthorizedLocalRouteFloor() {
        assertEquals(60_000_000L,
                AuthorizedIjkTimeoutPolicy.forSelectedLocalRoute(15_000_000L, true));
    }

    @Test public void preservesHigherConfiguredTimeout() {
        assertEquals(90_000_000L,
                AuthorizedIjkTimeoutPolicy.forSelectedLocalRoute(90_000_000L, true));
    }

    @Test public void leavesOtherRoutesUntouched() {
        assertEquals(15_000_000L,
                AuthorizedIjkTimeoutPolicy.forSelectedLocalRoute(15_000_000L, false));
        assertEquals(-1L,
                AuthorizedIjkTimeoutPolicy.forSelectedLocalRoute(-1L, true));
    }
}
