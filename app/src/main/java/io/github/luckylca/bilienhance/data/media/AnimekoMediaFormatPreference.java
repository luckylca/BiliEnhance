package io.github.luckylca.bilienhance.data.media;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Default ordering for the exact authorized Animeko source's native-player variants. */
public final class AnimekoMediaFormatPreference {
    private static final List<String> DEFAULT_ORDER = Collections.unmodifiableList(
            Arrays.asList("mp4", "m3u8"));

    private AnimekoMediaFormatPreference() {}

    /**
     * On the exact Animeko E1 route, the latest MP4 switch advanced farther than the HLS route;
     * the official search route also stalled on its first HLS segment. Prefer MP4 when both are
     * available, while retaining HLS in the native source picker. Neither route is fully stable.
     */
    public static List<String> defaultOrder() {
        return DEFAULT_ORDER;
    }

    /** Return the first candidate index accepted by the current native-format preference. */
    public static int preferredVariantIndex(List<String> candidateFormats) {
        if (candidateFormats == null || candidateFormats.isEmpty()) return -1;
        for (String preferred : DEFAULT_ORDER) {
            for (int index = 0; index < candidateFormats.size(); index++) {
                if (preferred.equals(candidateFormats.get(index))) return index;
            }
        }
        return -1;
    }
}
