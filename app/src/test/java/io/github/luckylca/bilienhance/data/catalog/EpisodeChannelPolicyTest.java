package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public final class EpisodeChannelPolicyTest {
    @Test public void exposesOnlySameEpisodeAndDropsAmbiguousChannel() {
        EpisodeChannelPolicy.Row main = row("1a", 0, 1, "线路 A");
        List<EpisodeChannelPolicy.Row> options = EpisodeChannelPolicy.channels(Arrays.asList(
                main, row("1b", 0, 1, "线路 B"), row("2a", 0, 2, "线路 A"),
                row("special", 1, 1, "线路 C"), row("1c", 0, 1, "线路 B")), main.episode);
        assertEquals(1, options.size());
        assertEquals(main.episode, options.get(0).episode);
    }

    @Test public void refusesUnknownAndDuplicateSelectedEpisodeIdentity() {
        EpisodeChannelPolicy.Row unknown = row("unknown", 0, 0, "main");
        assertTrue(EpisodeChannelPolicy.channels(Arrays.asList(unknown), unknown.episode).isEmpty());
        EpisodeChannelPolicy.Row duplicate = row("duplicate", 0, 1, "main");
        assertTrue(EpisodeChannelPolicy.channels(Arrays.asList(duplicate, duplicate),
                duplicate.episode).isEmpty());
    }

    @Test public void sameNumberSpecialsWithDifferentNamesAreNotCombined() {
        EpisodeChannelPolicy.Row first = new EpisodeChannelPolicy.Row(
                CatalogIdentity.fromSource("animeko_src_wedm", "episode", "sp1"),
                1, 1, "A", "SP1 Holiday");
        EpisodeChannelPolicy.Row other = new EpisodeChannelPolicy.Row(
                CatalogIdentity.fromSource("animeko_src_wedm", "episode", "sp2"),
                1, 1, "B", "SP1 Special Event");
        assertEquals(1, EpisodeChannelPolicy.channels(Arrays.asList(first, other),
                first.episode).size());
    }

    private static EpisodeChannelPolicy.Row row(String id, int type, double sort, String channel) {
        return new EpisodeChannelPolicy.Row(CatalogIdentity.fromSource(
                "animeko_src_wedm", "episode", id), type, sort, channel, "第" + sort + "集");
    }
}
