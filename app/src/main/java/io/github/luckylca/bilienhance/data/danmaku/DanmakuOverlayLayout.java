package io.github.luckylca.bilienhance.data.danmaku;

/**
 * Lane and horizontal progress for the lab's own danmaku overlay.
 *
 * <p>Pure arithmetic so the drawing can be checked without a device: the lane must be stable for the same
 * item (otherwise a screenshot cannot be compared with another run) and progress must stay inside one
 * screen width so an item is either visibly travelling or reported absent.
 */
public final class DanmakuOverlayLayout {
    /** An item is drawn while its own travel window has not expired. */
    public static final long TRAVEL_MS = 8_000L;

    private DanmakuOverlayLayout() {
    }

    /** Stable lane index in {@code [0, lanes)} for one item. */
    public static int laneOf(ThirdPartyDanmaku item, int lanes) {
        if (item == null || lanes <= 0) return 0;
        String text = item.text == null ? "" : item.text;
        int hash = text.hashCode() * 31 + (int) (item.playTimeMillis ^ (item.playTimeMillis >>> 32));
        return Math.floorMod(hash, lanes);
    }

    /**
     * Fraction of the screen width already travelled, in {@code [0, 1]}, or a negative value when the item
     * is not on screen yet or has finished travelling.
     */
    public static float progressOf(ThirdPartyDanmaku item, long positionMs) {
        if (item == null) return -1f;
        long elapsed = positionMs - item.playTimeMillis;
        if (elapsed < 0L || elapsed > TRAVEL_MS) return -1f;
        return Math.min(1f, (float) elapsed / (float) TRAVEL_MS);
    }

    /**
     * Progress for a row that may be dispatched late.
     *
     * <p>The timeline tolerates late rows - it hands over an item whose time already passed - so starting
     * the travel clock at the item's own time would make it invisible the moment it arrived. The clock
     * starts at whichever is later: the row's time or the position it was handed over at.
     */
    public static float progressOf(long playTimeMs, long arrivalMs, long positionMs) {
        long start = Math.max(playTimeMs, arrivalMs);
        long elapsed = positionMs - start;
        if (elapsed < 0L || elapsed > TRAVEL_MS) return -1f;
        return Math.min(1f, (float) elapsed / (float) TRAVEL_MS);
    }

    /** True when the item belongs in the fixed top or bottom band rather than the scrolling lanes. */
    public static boolean isFixedBand(ThirdPartyDanmaku item) {
        if (item == null || item.location == null) return false;
        String name = item.location.name();
        return "TOP".equals(name) || "BOTTOM".equals(name);
    }

    /** How long a fixed-band item stays on screen. */
    public static boolean isFixedVisible(ThirdPartyDanmaku item, long positionMs) {
        if (item == null) return false;
        long elapsed = positionMs - item.playTimeMillis;
        return elapsed >= 0L && elapsed <= 4_000L;
    }
}
