package io.github.luckylca.bilienhance.data.danmaku;

/** Bounds playback-rate values read from a version-specific native player interface. */
public final class PlaybackRatePolicy {
    private PlaybackRatePolicy() {}

    public static boolean isValid(float rate) {
        return !Float.isNaN(rate) && !Float.isInfinite(rate)
                && rate > 0.0f;
    }

    public static float normalize(float candidate, float fallback) {
        if (isValid(candidate)) return candidate;
        return isValid(fallback) ? fallback : 1.0f;
    }
}
