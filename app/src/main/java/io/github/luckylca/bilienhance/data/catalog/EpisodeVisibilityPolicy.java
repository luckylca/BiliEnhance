package io.github.luckylca.bilienhance.data.catalog;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Decides which episode rows a source's episode list should actually show.
 *
 * <p>A MACCMS-style site exposes the same episode through several play lines ("线路"), so a
 * twenty-four row list for an eight episode show is three channels of the same eight episodes, not
 * twenty-four episodes. Those duplicates are media alternatives for one episode, so only the first
 * channel's copy is listed and the rest are dropped.
 *
 * <p>Identity is the episode number, which is what makes the copies recognisably the same episode.
 * A source whose titles carry no number at all has no usable number, so those rows fall back to
 * their title: collapsing them by number would merge a whole season into one row.
 *
 * <p>Rows are meant to be offered to this class in source order, because "the first channel wins"
 * is the whole point.
 */
public final class EpisodeVisibilityPolicy {

    private final Set<String> seen = new HashSet<>();

    /** True when this row should be listed, false when an earlier channel already listed it. */
    public boolean shouldShow(int type, double sort, String name) {
        String key = sort > 0.0
                ? type + "\u0000" + sort
                : type + "\u0000" + normalize(name);
        return seen.add(key);
    }

    static String normalize(String value) {
        String normalized = Normalizer.normalize(value == null ? "" : value,
                Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder result = new StringBuilder(normalized.length());
        for (int index = 0; index < normalized.length(); index++) {
            char character = normalized.charAt(index);
            if (Character.isLetterOrDigit(character)) result.append(character);
        }
        return result.toString();
    }
}
