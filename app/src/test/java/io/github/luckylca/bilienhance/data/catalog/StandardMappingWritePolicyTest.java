package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class StandardMappingWritePolicyTest {

    @Test public void aSiteToStandardEpisodeIsAccepted() {
        assertTrue(StandardMappingWritePolicy.accepts("animeko_src_wedm", "episode", "abc",
                "animeko", "episode", "1227087"));
    }

    @Test public void aBilibiliEpisodeIsNotASiteSource() {
        assertFalse(StandardMappingWritePolicy.accepts("bilibili", "episode", "1",
                "animeko", "episode", "1227087"));
    }

    @Test public void theStandardSideMustBeAnimeko() {
        assertFalse(StandardMappingWritePolicy.accepts("animeko_src_wedm", "episode", "abc",
                "bangumi", "episode", "1227087"));
    }

    @Test public void theWrongKindAndEmptyKeysAreRefused() {
        assertFalse(StandardMappingWritePolicy.accepts("animeko_src_wedm", "subject", "abc",
                "animeko", "episode", "1227087"));
        assertFalse(StandardMappingWritePolicy.accepts("animeko_src_wedm", "episode", "",
                "animeko", "episode", "1227087"));
    }

    @Test public void aStandardEpisodeCannotMapToItself() {
        assertFalse(StandardMappingWritePolicy.accepts("animeko", "episode", "1227087",
                "animeko", "episode", "1"));
    }
}
