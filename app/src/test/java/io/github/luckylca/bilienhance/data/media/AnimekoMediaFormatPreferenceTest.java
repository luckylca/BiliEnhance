package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public final class AnimekoMediaFormatPreferenceTest {
    @Test
    public void prefersTheRecentlyObservedNativeMp4VariantAndKeepsHlsFallback() {
        assertEquals(Arrays.asList("mp4", "m3u8"),
                AnimekoMediaFormatPreference.defaultOrder());
    }

    @Test
    public void defaultOrderCannotBeChangedByCallers() {
        assertThrows(UnsupportedOperationException.class,
                () -> AnimekoMediaFormatPreference.defaultOrder().add("unknown"));
        assertEquals(Collections.unmodifiableList(Arrays.asList("mp4", "m3u8")),
                AnimekoMediaFormatPreference.defaultOrder());
    }

    @Test
    public void choosesMp4AheadOfEarlierHlsCandidate() {
        assertEquals(1, AnimekoMediaFormatPreference.preferredVariantIndex(
                Arrays.asList("m3u8", "mp4")));
    }

    @Test
    public void fallsBackToHlsWhenMp4IsUnavailable() {
        assertEquals(0, AnimekoMediaFormatPreference.preferredVariantIndex(
                Collections.singletonList("m3u8")));
    }

    @Test
    public void rejectsUnsupportedFormats() {
        assertEquals(-1, AnimekoMediaFormatPreference.preferredVariantIndex(
                Arrays.asList("dash", "unknown")));
        assertEquals(-1, AnimekoMediaFormatPreference.preferredVariantIndex(null));
    }
}
