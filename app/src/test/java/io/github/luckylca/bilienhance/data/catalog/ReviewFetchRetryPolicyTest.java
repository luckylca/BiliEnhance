package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ReviewFetchRetryPolicyTest {

    @Test
    public void transportFailuresAreWorthAnotherAttempt() {
        assertTrue(ReviewFetchRetryPolicy.isRetryable("CatalogHttpException"));
        assertTrue(ReviewFetchRetryPolicy.isRetryable("IOException"));
        assertTrue(ReviewFetchRetryPolicy.isRetryable("SocketTimeoutException"));
        assertTrue(ReviewFetchRetryPolicy.isRetryable("SSLHandshakeException"));
    }

    @Test
    public void nonTransportFailuresAreNotRetried() {
        assertFalse(ReviewFetchRetryPolicy.isRetryable(null));
        assertFalse(ReviewFetchRetryPolicy.isRetryable(""));
        assertFalse(ReviewFetchRetryPolicy.isRetryable("IllegalStateException"));
        // A subject that cannot be mapped to a standard identity would map the same way again.
        assertFalse(ReviewFetchRetryPolicy.isRetryable("NoSuchElementException"));
    }

    @Test
    public void attemptsStopAtTheCap() {
        assertTrue(ReviewFetchRetryPolicy.shouldRetry(1, 0L, true));
        assertTrue(ReviewFetchRetryPolicy.shouldRetry(2, 0L, true));
        assertFalse(ReviewFetchRetryPolicy.shouldRetry(3, 0L, true));
        assertFalse(ReviewFetchRetryPolicy.shouldRetry(4, 0L, true));
    }

    @Test
    public void unretryableNeverRetries() {
        assertFalse(ReviewFetchRetryPolicy.shouldRetry(1, 0L, false));
    }

    @Test
    public void backoffGrowsThenPlateaus() {
        assertEquals(400L, ReviewFetchRetryPolicy.waitBeforeNextAttempt(1));
        assertEquals(1_200L, ReviewFetchRetryPolicy.waitBeforeNextAttempt(2));
        assertEquals(1_200L, ReviewFetchRetryPolicy.waitBeforeNextAttempt(9));
        assertEquals(400L, ReviewFetchRetryPolicy.waitBeforeNextAttempt(0));
    }

    @Test
    public void budgetStopsFurtherAttempts() {
        long nearBudget = ReviewFetchRetryPolicy.BUDGET_MS - 1L;
        assertFalse(ReviewFetchRetryPolicy.shouldRetry(1, nearBudget, true));
        assertTrue(ReviewFetchRetryPolicy.shouldRetry(1, 0L, true));
    }

    @Test
    public void negativeElapsedIsRejectedRatherThanTrusted() {
        assertFalse(ReviewFetchRetryPolicy.shouldRetry(1, -1L, true));
    }

    @Test
    public void attemptsAreBoundedAndPositive() {
        assertTrue(ReviewFetchRetryPolicy.MAX_ATTEMPTS >= 2);
        assertTrue(ReviewFetchRetryPolicy.waitBeforeNextAttempt(1)
                < ReviewFetchRetryPolicy.BUDGET_MS);
    }
}
