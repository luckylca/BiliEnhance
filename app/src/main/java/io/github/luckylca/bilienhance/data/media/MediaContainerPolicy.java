package io.github.luckylca.bilienhance.data.media;

import java.nio.charset.StandardCharsets;

/**
 * Recognises what a media fetch actually returned, from the bytes themselves.
 *
 * <p>A source can answer a segment request with an error page, a redirect stub or a truncated
 * fragment, and the official player turns any of those into an endless buffering state instead of a
 * visible error. Identifying the payload here is what lets the resolver reject it and try another
 * source instead.
 *
 * <p>The names returned are the ones {@link HlsSegmentAcceptancePolicy} reasons about.
 */
public final class MediaContainerPolicy {

    /** MPEG-TS packets are 188 bytes, so this is the shortest read that shows two sync bytes. */
    private static final int MPEG_TS_PACKET = 188;

    private MediaContainerPolicy() {}

    /** Container name for the payload, or {@code "unknown"} when nothing matches. */
    public static String containerOf(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "unknown";
        if (looksLikeMpegTs(bytes)) return "mpegts";
        if (bytes.length >= 8) {
            String box = new String(bytes, 4, 4, StandardCharsets.US_ASCII);
            if ("ftyp".equals(box) || "styp".equals(box) || "moof".equals(box)
                    || "moov".equals(box) || "sidx".equals(box) || "mdat".equals(box)
                    || "emsg".equals(box) || "free".equals(box)) return "mp4";
        }
        if (bytes.length >= 4 && (bytes[0] & 0xFF) == 0x1A && (bytes[1] & 0xFF) == 0x45
                && (bytes[2] & 0xFF) == 0xDF && (bytes[3] & 0xFF) == 0xA3) return "webm";
        if (bytes[0] == '<') return "html";
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) return "jpeg";
        if (bytes.length >= 4 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P'
                && bytes[2] == 'N' && bytes[3] == 'G') return "png";
        if (bytes.length >= 4 && bytes[0] == 'G' && bytes[1] == 'I'
                && bytes[2] == 'F' && bytes[3] == '8') return "gif";
        if (bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K'
                && (bytes[2] & 0xFF) == 0x03 && (bytes[3] & 0xFF) == 0x04) return "zip";
        if (bytes.length >= 4 && bytes[0] == '%' && bytes[1] == 'P'
                && bytes[2] == 'D' && bytes[3] == 'F') return "pdf";
        if (bytes.length >= 2 && bytes[0] == 0x1F && (bytes[1] & 0xFF) == 0x8B) return "gzip";
        if (bytes.length >= 4 && bytes[0] == 0x00 && bytes[1] == 0x00
                && bytes[2] == 0x01 && (bytes[3] & 0xFF) >= 0xBA) return "mpegps";
        if (isPrintableText(bytes)) {
            return bytes[0] == '{' || bytes[0] == '[' ? "json" : "text";
        }
        // A short read still begins with the sync byte. Text has already been ruled out above, so
        // a body starting with 0x47 that is not printable is a transport-stream fragment.
        if ((bytes[0] & 0xFF) == 0x47) return "mpegts";
        return "unknown";
    }

    /**
     * True when the payload starts on an MPEG-TS packet boundary.
     *
     * <p>Two whole packets are required here, because the sync byte alone is not enough: a plain
     * text body such as {@code Gateway Timeout} begins with the same byte. A read shorter than one
     * packet is handled by {@link #containerOf} after the printable check, so a genuinely valid
     * short read is still recognised instead of being reported as {@code unknown}.
     */
    private static boolean looksLikeMpegTs(byte[] bytes) {
        if (bytes.length < 2 * MPEG_TS_PACKET) return false;
        if ((bytes[0] & 0xFF) != 0x47) return false;
        if ((bytes[MPEG_TS_PACKET] & 0xFF) != 0x47) return false;
        return true;
    }

    /** True when every byte of the leading sample is printable ASCII or whitespace. */
    private static boolean isPrintableText(byte[] bytes) {
        int sample = Math.min(bytes.length, 16);
        if (sample == 0) return false;
        for (int index = 0; index < sample; index++) {
            int value = bytes[index] & 0xFF;
            if (value == 9 || value == 10 || value == 13 || (value >= 32 && value < 127)) continue;
            return false;
        }
        return true;
    }
}
