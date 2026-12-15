package io.github.luckylca.bilienhance.data.media;

/**
 * Whether a speculatively fetched HLS segment may be cached for the player.
 *
 * <p>A poisoned cache entry is worse than no entry: the player reads the bogus bytes as the
 * segment and fails with an item error, while a re-fetch would have delivered the real media. A
 * source that answers the prefetch's plain {@code GET} with a tiny placeholder body (observed: 16
 * bytes with status 200) while answering the player's ranged request with the real segment is
 * exactly that case.
 *
 * <p>The check must not classify by container signature: an AES-128 segment is ciphertext and never
 * matches one, yet it is real media and must be cached. Length is the discriminator, because a
 * placeholder is orders of magnitude smaller than any real segment, encrypted or not.
 */
public final class SegmentPrefetchPolicy {

    /**
     * Floor for a cacheable segment. Well below any real segment, including a short low-bitrate
     * audio-only one, and far above an error or placeholder body.
     */
    public static final int MIN_CACHEABLE_SEGMENT_BYTES = 1024;

    /** Statuses that carry a body this module may cache. */
    public static boolean isAcceptableStatus(int status) {
        return status == 200 || status == 206;
    }

    /**
     * @param bodyLength bytes actually read for the segment; negative means nothing was read
     */
    public static boolean isCacheable(int bodyLength) {
        return bodyLength >= MIN_CACHEABLE_SEGMENT_BYTES;
    }

    private SegmentPrefetchPolicy() {}
}
