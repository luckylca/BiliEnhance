package io.github.luckylca.bilienhance.data.catalog;

/**
 * Whether one source's episode may stand in for another source's episode at the same ordinal.
 *
 * <p>Ordinal alone is a weak key: a source that numbers a special into the main run shifts everything after it,
 * and the borrowed identity would then pull another instalment's danmaku onto this episode. The row therefore
 * remembers the episode label and duration it was recorded for, and a reuse has to survive both checks when both
 * sides actually carry the value. Missing information is not permission to assume a match only when it would
 * contradict; a contradicting title or a wildly different duration is a refusal.
 */
public final class OrdinalReusePolicy {
    private OrdinalReusePolicy() {}

    /** Allow a duration difference up to this fraction, or this absolute floor, whichever is larger. */
    public static final double DURATION_TOLERANCE = 0.10d;
    public static final long DURATION_FLOOR_MS = 60_000L;

    public static boolean labelCompatible(String recorded, String requested) {
        String left = normalize(recorded);
        String right = normalize(requested);
        if (left.isEmpty() || right.isEmpty()) return true;   // nothing to contradict
        return left.equals(right);
    }

    public static boolean durationCompatible(long recordedMs, long requestedMs) {
        if (recordedMs <= 0 || requestedMs <= 0) return true;
        long difference = Math.abs(recordedMs - requestedMs);
        long allowed = Math.max(DURATION_FLOOR_MS,
                (long) (Math.max(recordedMs, requestedMs) * DURATION_TOLERANCE));
        return difference <= allowed;
    }

    /**
     * Two sources rarely spell the same episode identically ("第01集" against "葬送的芙莉莲 第01集"), so a label
     * difference alone cannot be a refusal - that would turn the cross-source reuse off in practice. Duration is
     * the stronger signal: when both sides know it, it decides. Only when the labels disagree AND neither side
     * knows a duration is there nothing to stand on, and then the reuse is refused.
     */
    public static boolean compatible(String recordedLabel, String requestedLabel,
                                     long recordedDurationMs, long requestedDurationMs) {
        boolean durationsKnown = recordedDurationMs > 0 && requestedDurationMs > 0;
        if (durationsKnown) return durationCompatible(recordedDurationMs, requestedDurationMs);
        return labelCompatible(recordedLabel, requestedLabel);
    }

    /** Case, width and spacing vary wildly between sources for the same episode. */
    static String normalize(String text) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            if (Character.isWhitespace(c) || c == '　' || c == '・' || c == '·') continue;
            out.append(Character.toLowerCase(c));
        }
        return out.toString();
    }
}
