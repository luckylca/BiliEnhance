package io.github.luckylca.bilienhance.data.catalog;

import java.io.IOException;
import java.net.SocketTimeoutException;

/**
 * Coarse bucket for a failure inside the cross-source episode lookup.
 *
 * <p>That catch used to log a single {@code reason=episode_lookup_failed}, which said nothing about what broke:
 * a source that timed out, a source whose page parsed into nothing, and a bug in our own matching all looked
 * the same. The bucket keeps the log content-free - a class of failure, never a body or a URL - while making
 * the next attempt diagnosable.
 */
public final class FallbackLookupFailure {
    private FallbackLookupFailure() {}

    public static String bucketOf(Throwable failure) {
        if (failure == null) return "unknown";
        if (failure instanceof SocketTimeoutException) return "timeout";
        if (failure instanceof IOException) return "io";
        String name = failure.getClass().getSimpleName();
        if (name.contains("JSON") || name.contains("Parse")) return "parse";
        if (failure instanceof RuntimeException) return "runtime";
        return "other";
    }
}
