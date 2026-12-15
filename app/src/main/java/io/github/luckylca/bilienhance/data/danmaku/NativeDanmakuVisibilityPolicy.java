package io.github.luckylca.bilienhance.data.danmaku;

/** Fail-closed gate matching the installed Bilibili player's danmaku visibility state. */
public final class NativeDanmakuVisibilityPolicy {
    private NativeDanmakuVisibilityPolicy() { }

    public static boolean shouldDispatch(Boolean enabled, Boolean forbidden, Boolean visible) {
        return Boolean.TRUE.equals(enabled)
                && Boolean.FALSE.equals(forbidden)
                && Boolean.TRUE.equals(visible);
    }
}
