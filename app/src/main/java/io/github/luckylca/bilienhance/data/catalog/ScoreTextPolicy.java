package io.github.luckylca.bilienhance.data.catalog;

/**
 * Turns a 0-100 community score into the one-decimal figure a detail header shows.
 *
 * <p>Attribution matters here: the number comes from AniList, not from the site that serves the episode, so it is
 * always rendered with the source it belongs to. An entry nobody has scored has an average of zero, and printing
 * "0.0" would be a claim about the work rather than a missing value - that case renders nothing.
 */
public final class ScoreTextPolicy {
    private ScoreTextPolicy() {}

    /** "8.7" for 87, empty for anything that is not a real score. */
    public static String figure(int averageScore) {
        if (averageScore <= 0 || averageScore > 100) return "";
        int whole = averageScore / 10;
        int tenth = averageScore % 10;
        return whole + "." + tenth;
    }

    /** "AniList 8.7", or empty when there is no score to attribute. */
    public static String labelled(int averageScore, String provider) {
        String value = figure(averageScore);
        if (value.isEmpty()) return "";
        String owner = provider == null ? "" : provider.trim();
        return owner.isEmpty() ? value : owner + " " + value;
    }
}
