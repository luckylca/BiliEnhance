package io.github.luckylca.bilienhance.data.media;

/**
 * Decides whether the episode numbers scraped out of a source's episode list can be trusted.
 *
 * <p>An episode list is a sequence, so a real episode number either rises or falls along the list.
 * Some sites list episodes by free-form title, and the first number in such a title is whatever the
 * title happens to contain - a resolution, a year, an unrelated id. Those values are not episode
 * numbers, and keeping them is worse than useless: the detail page cannot recognise an episode one
 * (nothing is numbered one), and the exact-episode matcher compares a title's stray number against
 * another source's real episode number.
 *
 * <p>When the scraped values do not form a sequence, the position in the list is used instead,
 * because that is the episode order the site itself presents.
 */
public final class EpisodeSortNormalizer {

    private EpisodeSortNormalizer() {}

    /**
     * Episode numbers to use, in list order.
     *
     * @param parsed the number read from each row, in list order; {@code 0} means "none found"
     */
    public static double[] normalize(double[] parsed) {
        if (parsed == null || parsed.length == 0) return new double[0];
        if (isSequence(parsed)) return parsed.clone();
        double[] byPosition = new double[parsed.length];
        for (int index = 0; index < parsed.length; index++) byPosition[index] = index + 1.0;
        return byPosition;
    }

    /** True when every value is a positive number and the list only rises or only falls. */
    static boolean isSequence(double[] values) {
        if (values[0] <= 0.0 || !Double.isFinite(values[0])) return false;
        boolean ascending = true;
        boolean descending = true;
        for (int index = 1; index < values.length; index++) {
            double previous = values[index - 1];
            double current = values[index];
            if (current <= 0.0 || !Double.isFinite(current)) return false;
            if (current < previous) ascending = false;
            if (current > previous) descending = false;
        }
        return ascending || descending;
    }
}
