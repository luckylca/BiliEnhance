package io.github.luckylca.bilienhance.data.catalog;

/**
 * Chooses the episode a third-party detail page opens with.
 *
 * <p>The obvious answer is the main episode numbered one, and that is preferred whenever the source
 * lists it. Not every source does: a long-running show's source may list only the newest episodes,
 * so its list starts at, say, episode 1116 and contains no episode one at all. Refusing to pick a
 * default there leaves the official detail page with nothing selected, which reads to the user as a
 * broken page. The first main episode the source does list is the honest default in that case.
 *
 * <p>Specials are never chosen as the default, and a list of nothing but specials has no default.
 */
public final class DefaultEpisodePolicy {

    /** Tolerance for the episode number, matching how episode numbers are compared elsewhere. */
    private static final double EPSILON = 0.0001;

    private DefaultEpisodePolicy() {}

    /**
     * Index of the episode to open with, or {@code -1} when the list has no main episode.
     *
     * @param types normalized episode types, parallel to {@code sorts}
     * @param sorts episode numbers, parallel to {@code types}
     */
    public static int indexOf(int[] types, double[] sorts) {
        if (types == null || sorts == null) return -1;
        int length = Math.min(types.length, sorts.length);
        for (int index = 0; index < length; index++) {
            if (types[index] == 0 && Math.abs(sorts[index] - 1.0) < EPSILON) return index;
        }
        for (int index = 0; index < length; index++) {
            if (types[index] == 0) return index;
        }
        return -1;
    }
}
