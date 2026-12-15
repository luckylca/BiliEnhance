package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The promotion gate must accept only a proven, structurally sound, differing revision. */
public final class SourcePromotionGateTest {
    private static AnimekoDefaultMediaSources.SourceConfig source(String id, int version,
            String rule) throws Exception {
        String entry = "{\"mediaSources\":[{\"id\":\"" + id + "\",\"factoryId\":\"web-selector\","
                + "\"version\":" + version + ",\"arguments\":{\"name\":\"x\","
                + "\"searchConfig\":{\"searchUrl\":\"https://example.test/?q={keyword}&v=" + rule + "\","
                + "\"subjectFormatId\":\"a\",\"selectorSubjectFormatA\":{\"selectLists\":\"a\"},"
                + "\"channelFormatId\":\"no-channel\","
                + "\"selectorChannelFormatNoChannel\":{\"selectEpisodes\":\"a\"}}}}]}";
        return AnimekoDefaultMediaSources.parseFeed("css1",
                entry.getBytes(java.nio.charset.StandardCharsets.UTF_8)).get(0);
    }

    private static ValidatedSourceStore.Evidence evidence(String revision, boolean mediaProbe) {
        return new ValidatedSourceStore.Evidence(revision, 1_700_000_000_000L,
                true, true, true, mediaProbe);
    }

    @Test public void aProvenDifferingRevisionIsEligible() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", 2, "a");
        AnimekoDefaultMediaSources.SourceConfig remote = source("senzhiwu-dongman", 2, "b");
        String revision = ValidatedSourceStore.revision(remote);
        assertTrue(ValidatedSourceStore.eligible(bundled, remote, evidence(revision, true)));
    }

    @Test public void theMediaProbeStepCannotBeSkipped() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", 2, "a");
        AnimekoDefaultMediaSources.SourceConfig remote = source("senzhiwu-dongman", 2, "b");
        String revision = ValidatedSourceStore.revision(remote);
        assertFalse(ValidatedSourceStore.eligible(bundled, remote, evidence(revision, false)));
    }

    @Test public void aRevisionThatIsNotTheOneThatWasProvenIsRefused() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", 2, "a");
        AnimekoDefaultMediaSources.SourceConfig remote = source("senzhiwu-dongman", 2, "b");
        AnimekoDefaultMediaSources.SourceConfig other = source("senzhiwu-dongman", 2, "c");
        assertFalse(ValidatedSourceStore.eligible(bundled, remote,
                evidence(ValidatedSourceStore.revision(other), true)));
    }

    @Test public void aRevisionForAnotherSourceIdentityIsRefused() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", 2, "a");
        AnimekoDefaultMediaSources.SourceConfig otherSource = source("jibi", 2, "a");
        assertFalse(ValidatedSourceStore.eligible(bundled, otherSource,
                evidence(ValidatedSourceStore.revision(otherSource), true)));
    }
}
