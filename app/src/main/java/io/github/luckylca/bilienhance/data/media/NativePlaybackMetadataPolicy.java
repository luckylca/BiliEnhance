package io.github.luckylca.bilienhance.data.media;

/** An opaque route may have unknown length only when Media3 will open it itself. */
public final class NativePlaybackMetadataPolicy {
    private NativePlaybackMetadataPolicy() {}
    public static boolean accepts(String format, long duration, long bytes, boolean media3) {
        return ("mp4".equals(format) || "m3u8".equals(format)) && duration > 0 && bytes >= 0
                && (!"mp4".equals(format) || bytes > 0 || media3);
    }
}
