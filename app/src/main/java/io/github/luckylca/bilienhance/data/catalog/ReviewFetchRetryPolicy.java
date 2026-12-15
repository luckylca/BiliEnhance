package io.github.luckylca.bilienhance.data.catalog;

/**
 * Decides how many times a read-only review page fetch is worth retrying and how long to wait.
 *
 * <p>Reviews are fetched from a third-party provider over the public internet. Both adapters
 * (AniList primary, Kitsu fallback) occasionally fail with a transport error while the same
 * request succeeds moments later; on device this showed up as {@code CatalogHttpException}
 * followed by {@code reason=io_error} on the fallback, with the identical build rendering real
 * rows in an earlier session. A single attempt therefore reports a transient upstream hiccup as
 * if the subject had no reviews at all, which is a wrong answer rather than a slow one.
 *
 * <p>The policy is deliberately conservative. It retries only failures that are plausibly
 * transient, never retries a cancelled request, and stops growing the wait once the remaining
 * attempts would not fit in the budget. A page that legitimately has no reviews is a successful
 * empty result and is never retried.
 *
 * <p>Pure and side-effect free so the decisions are covered by JVM cases.
 */
public final class ReviewFetchRetryPolicy {

    /** Total attempts per page, including the first. */
    public static final int MAX_ATTEMPTS = 3;

    /** Wait before attempt 2, then attempt 3. */
    private static final long[] BACKOFF_MS = {400L, 1_200L};

    /** Wall-clock ceiling for retrying one page; a page never waits past this. */
    public static final long BUDGET_MS = 8_000L;

    private ReviewFetchRetryPolicy() {
    }

    /** Whether another attempt is allowed after the attempt numbered {@code attempt} (1-based). */
    public static boolean shouldRetry(int attempt, long elapsedMs, boolean retryable) {
        if (!retryable) return false;
        if (attempt < 1 || attempt >= MAX_ATTEMPTS) return false;
        if (elapsedMs < 0L) return false;
        return elapsedMs + waitBeforeNextAttempt(attempt) < BUDGET_MS;
    }

    /** Wait before the attempt that follows the attempt numbered {@code attempt} (1-based). */
    public static long waitBeforeNextAttempt(int attempt) {
        if (attempt < 1) return BACKOFF_MS[0];
        int index = attempt - 1;
        if (index >= BACKOFF_MS.length) return BACKOFF_MS[BACKOFF_MS.length - 1];
        return BACKOFF_MS[index];
    }

    /**
     * Whether a failure is plausibly transient.
     *
     * <p>Transport-level failures are worth another attempt. A failure to map the subject to a
     * standard identity is not: the same input would map the same way, and retrying spends the
     * budget on an answer that cannot change.
     */
    public static boolean isRetryable(String errorKind) {
        if (errorKind == null) return false;
        switch (errorKind) {
            case "CatalogHttpException":
            case "IOException":
            case "SocketTimeoutException":
            case "SocketException":
            case "UnknownHostException":
            case "SSLException":
            case "SSLHandshakeException":
            case "ConnectException":
            case "EOFException":
                return true;
            default:
                return false;
        }
    }
}
