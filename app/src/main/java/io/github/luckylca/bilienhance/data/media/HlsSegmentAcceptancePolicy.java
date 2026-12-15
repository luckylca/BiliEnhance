package io.github.luckylca.bilienhance.data.media;

/**
 * Decides whether the first segment of a resolved HLS route is media the official player can open.
 *
 * <p>The gate exists because a source can answer the manifest and still serve an HTML error page or
 * a JSON error object as the "segment". Signature sniffing catches those, but it cannot catch
 * anything about an encrypted segment: an AES-128 HLS segment is ciphertext, so it has no container
 * signature at all and every check reports {@code unknown}. Rejecting that is wrong twice over - the
 * manifest probe already validated the playlist and rewrote the key URI, and IJK decrypts AES-128
 * natively - so a keyed playlist is accepted when the bytes are merely unrecognisable, while an
 * unkeyed playlist still has to prove it is carrying real media.
 *
 * <p>A playlist that declares a key but lists no segment is still rejected: that is a broken
 * manifest, not an opaque one.
 */
public final class HlsSegmentAcceptancePolicy {

    private HlsSegmentAcceptancePolicy() {
    }

    /** Container names {@link AuthorizedMediaProxy} can positively identify as playable media. */
    private static boolean isKnownMediaContainer(String container) {
        return "mpegts".equals(container) || "mp4".equals(container) || "webm".equals(container);
    }

    public static boolean accepts(String container, boolean declaresKey) {
        if (isKnownMediaContainer(container)) return true;
        // Only genuinely opaque bytes are tolerated, and only when a key explains them.
        return declaresKey && "unknown".equals(container);
    }
}
