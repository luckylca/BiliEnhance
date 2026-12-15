package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;

public final class CandidateRoutePoolTest {
    @Test public void keepsWinnerAndReleasesAllOtherFinishedCandidates() {
        List<String> released = new ArrayList<>();
        CandidateRoutePool pool = new CandidateRoutePool(released::add);
        assertTrue(pool.register("first"));
        assertTrue(pool.register("winner"));
        assertTrue(pool.register("last"));
        pool.close("winner");
        pool.close("first");
        assertEquals(Arrays.asList("first", "last"), released);
        assertFalse(pool.register("finished-after-close"));
    }

    @Test public void cancellationReleasesAllCompletedCandidates() {
        List<String> released = new ArrayList<>();
        CandidateRoutePool pool = new CandidateRoutePool(released::add);
        assertTrue(pool.register("candidate"));
        pool.close(null);
        assertEquals(Collections.singletonList("candidate"), released);
    }

    @Test public void keepsRankedAlternativesAndClosesUnselectedOrInFlightRoutes() {
        List<String> released = new ArrayList<>();
        CandidateRoutePool pool = new CandidateRoutePool(released::add);
        pool.register("winner");
        pool.register("alternate");
        pool.register("slow");
        pool.register("still-probing");
        pool.closeKeeping(new HashSet<>(Arrays.asList("winner", "alternate")));
        assertEquals(Arrays.asList("slow", "still-probing"), released);
        assertFalse(pool.register("finished-late"));
    }

    @Test public void failedInFlightRouteIsReleasedOnceAcrossDiscardAndClose() {
        List<String> released = new ArrayList<>();
        CandidateRoutePool pool = new CandidateRoutePool(released::add);
        assertTrue(pool.register("probing"));
        pool.discard("probing");
        pool.close(null);
        pool.discard("probing");
        assertEquals(Collections.singletonList("probing"), released);
    }

    @Test public void timeoutClosesRouteWhileProbeIsStillRunning() {
        List<String> released = new ArrayList<>();
        CandidateRoutePool pool = new CandidateRoutePool(released::add);
        assertTrue(pool.register("probing"));
        pool.close(null);
        pool.discard("probing");
        assertEquals(Collections.singletonList("probing"), released);
    }
}
