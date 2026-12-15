package io.github.luckylca.bilienhance.data.media;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * HTTP {@code Range} parsing and clamping for the authorized media proxy.
 *
 * <p>Pure and side-effect free so the boundary cases can be unit tested without a socket: the
 * proxy must never forward an unbounded range upstream, must never forward a malformed one, and
 * must recognise the one origin behaviour it deliberately tolerates (an HLS {@code GET bytes=0-}
 * answered with {@code 200} and a full body instead of {@code 206}).
 */
final class MediaRangePolicy {

    /** Upper bound on bytes requested from the origin in one ranged read. */
    static final long MAX_UPSTREAM_RANGE_BYTES = 4L * 1024L * 1024L;

    private static final Pattern WELL_FORMED = Pattern.compile("(?i)^bytes=\\d+-\\d*$");
    private static final Pattern OPEN_ENDED = Pattern.compile("(?i)^bytes=[0-9]+-$");

    private MediaRangePolicy() {}

    /** True for the only range syntax this proxy accepts, {@code bytes=<start>-<end?>}. */
    static boolean isWellFormed(String requestRange) {
        return requestRange != null && WELL_FORMED.matcher(requestRange.trim()).matches();
    }

    /** Clamps a well-formed range to at most {@link #MAX_UPSTREAM_RANGE_BYTES} bytes. */
    static String boundedRange(String requestRange) throws IOException {
        if (!isWellFormed(requestRange)) throw new IOException("invalid media range");
        String value = requestRange.trim().substring("bytes=".length());
        int dash = value.indexOf('-');
        long start;
        long end;
        try {
            start = Long.parseLong(value.substring(0, dash));
            long maximumEnd = start > Long.MAX_VALUE - (MAX_UPSTREAM_RANGE_BYTES - 1L)
                    ? Long.MAX_VALUE : start + MAX_UPSTREAM_RANGE_BYTES - 1L;
            String requestedEnd = value.substring(dash + 1);
            end = requestedEnd.isEmpty() ? maximumEnd
                    : Math.min(Long.parseLong(requestedEnd), maximumEnd);
        } catch (NumberFormatException error) {
            throw new IOException("invalid media range", error);
        }
        if (start < 0 || end < start) throw new IOException("invalid media range");
        return "bytes=" + start + "-" + end;
    }

    static boolean isOpenEndedRange(String requestRange) {
        return requestRange != null && OPEN_ENDED.matcher(requestRange.trim()).matches();
    }

    /** MP4 and HLS manifests keep their open end; segment reads are clamped. */
    static boolean shouldPreserveOpenRange(String format, String requestRange) {
        return ("mp4".equals(format) || "m3u8".equals(format))
                && isOpenEndedRange(requestRange);
    }

    /**
     * An HLS origin that ignores {@code Range: bytes=0-} answers {@code 200} with the whole body.
     * That is tolerable only for the zero-open range on a {@code GET}; anything else is a real
     * protocol violation and must not be cached as if it were the requested range.
     */
    static boolean mayAcceptIgnoredHlsOpenRange(String format, String requestRange,
                                                int status, String method) {
        if (!"m3u8".equals(format) || status != 200 || !"GET".equals(method)
                || !isOpenEndedRange(requestRange)) return false;
        try {
            return rangeStart(requestRange) == 0L;
        } catch (IOException invalidRange) {
            return false;
        }
    }

    static String upstreamRange(String requestRange, boolean preserveOpenRange)
            throws IOException {
        if (preserveOpenRange && isOpenEndedRange(requestRange)) return requestRange.trim();
        return boundedRange(requestRange);
    }

    static long rangeStart(String requestRange) throws IOException {
        try {
            return Long.parseLong(requestRange.trim().substring("bytes=".length())
                    .split("-", 2)[0]);
        } catch (RuntimeException error) {
            throw new IOException("invalid media range", error);
        }
    }

    static long rangeEnd(String requestRange) throws IOException {
        try {
            return Long.parseLong(requestRange.trim().substring("bytes=".length())
                    .split("-", 2)[1]);
        } catch (RuntimeException error) {
            throw new IOException("invalid media range", error);
        }
    }
}
