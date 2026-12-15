package io.github.luckylca.bilienhance.data.catalog;

/**
 * Turns a source's free-text duration into milliseconds, or 0 when it is not a plain clock value.
 *
 * <p>Sources write durations as "24:00", "1:26:00", sometimes with a unit suffix. The mapping row uses this to
 * decide whether two sources mean the same instalment, so a wrong conversion is worse than no conversion: only
 * something that parses cleanly as MM:SS or HH:MM:SS is accepted, everything else yields 0 and the row simply
 * carries no duration.
 */
public final class EpisodeDurationPolicy {
    private EpisodeDurationPolicy() {}

    public static long millis(String text) {
        if (text == null) return 0L;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return 0L;
        String[] parts = trimmed.split(":");
        if (parts.length < 2 || parts.length > 3) return 0L;
        long seconds = 0L;
        for (String part : parts) {
            String digits = part.trim();
            if (digits.isEmpty() || digits.length() > 3) return 0L;
            for (int index = 0; index < digits.length(); index++)
                if (!Character.isDigit(digits.charAt(index))) return 0L;
            seconds = seconds * 60L + Long.parseLong(digits);
        }
        return seconds * 1000L;
    }
}
