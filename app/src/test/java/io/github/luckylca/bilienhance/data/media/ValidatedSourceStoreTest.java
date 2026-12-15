package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;

public final class ValidatedSourceStoreTest {
    private static String source_issue(AnimekoDefaultMediaSources.SourceConfig candidate) {
        return SourceProtocolValidator.structuralIssue(candidate);
    }

    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private ValidatedSourceStore store() {
        return new ValidatedSourceStore(folder.getRoot());
    }
    private static AnimekoDefaultMediaSources.SourceConfig source(String id, String factory,
            int version, String rule) throws Exception {
        String entry = "{\"mediaSources\":[{\"id\":\"" + id + "\",\"factoryId\":\""
                + factory + "\",\"version\":" + version + ",\"arguments\":{\"name\":\"x\","
                + "\"searchConfig\":{\"searchUrl\":\"https://example.test/?q={keyword}&v="
                + rule + "\",\"subjectFormatId\":\"a\","
                + "\"selectorSubjectFormatA\":{\"selectLists\":\"a\"},"
                + "\"channelFormatId\":\"no-channel\","
                + "\"selectorChannelFormatNoChannel\":{\"selectEpisodes\":\"a\"}}}}]}";
        return AnimekoDefaultMediaSources.parseFeed("css1", entry.getBytes(StandardCharsets.UTF_8)).get(0);
    }

    @Test public void revisionIgnoresObjectKeyOrderAndEquivalentNumberFormatting() throws Exception {
        String prefix = "{\"mediaSources\":[{\"id\":\"senzhiwu-dongman\","
                + "\"factoryId\":\"web-selector\",\"version\":2,\"arguments\":";
        AnimekoDefaultMediaSources.SourceConfig a = AnimekoDefaultMediaSources.parseFeed("css1",
                (prefix + "{\"name\":\"x\",\"nested\":{\"a\":1,\"b\":2}}}]}")
                        .getBytes(StandardCharsets.UTF_8)).get(0);
        AnimekoDefaultMediaSources.SourceConfig b = AnimekoDefaultMediaSources.parseFeed("css1",
                (prefix + "{\"nested\":{\"b\":2.0,\"a\":1},\"name\":\"x\"}}]}")
                        .getBytes(StandardCharsets.UTF_8)).get(0);
        assertEquals(ValidatedSourceStore.revision(a), ValidatedSourceStore.revision(b));
    }

    @Test public void promotionRequiresAllChecksBoundToExactAuthorizedRevision() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", "web-selector", 2, "old");
        AnimekoDefaultMediaSources.SourceConfig candidate = source("senzhiwu-dongman", "web-selector", 2, "new");
        String revision = ValidatedSourceStore.revision(candidate);
        ValidatedSourceStore.Evidence good = new ValidatedSourceStore.Evidence(
                revision, 123, true, true, true, true);
        assertTrue(ValidatedSourceStore.eligible(bundled, candidate, good));
        assertFalse(ValidatedSourceStore.eligible(bundled, candidate,
                new ValidatedSourceStore.Evidence(revision, 123, true, true, true, false)));
        assertFalse(ValidatedSourceStore.eligible(bundled, candidate,
                new ValidatedSourceStore.Evidence(revision, 0, true, true, true, true)));
        assertFalse(ValidatedSourceStore.eligible(bundled,
                source("senzhiwu-dongman", "web-selector", 2, "modified-after-test"), good));
        assertFalse(ValidatedSourceStore.eligible(bundled,
                source("senzhiwu-dongman", "web-selector", 3, "new"), good));
        assertFalse(ValidatedSourceStore.eligible(bundled,
                source("unknown-upstream", "web-selector", 2, "new"), good));
        assertFalse(ValidatedSourceStore.eligible(source("unknown-upstream", "web-selector", 2, "old"),
                source("unknown-upstream", "web-selector", 2, "new"), good));
    }

    private void promote(ValidatedSourceStore store,
            AnimekoDefaultMediaSources.SourceConfig bundled,
            AnimekoDefaultMediaSources.SourceConfig candidate) throws Exception {
        String revision = ValidatedSourceStore.revision(candidate);
        assertTrue(store.promote(bundled, candidate, new ValidatedSourceStore.Evidence(
                revision, 1_000L, true, true, true, true)));
    }

    @Test public void aPromotedRevisionNeedsConsecutiveFailuresBeforeItIsRolledBack()
            throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", "web-selector", 2, "old");
        AnimekoDefaultMediaSources.SourceConfig candidate = source("senzhiwu-dongman", "web-selector", 2, "new");
        AnimekoDefaultMediaSources.SourceConfig first = source("senzhiwu-dongman", "web-selector", 2, "first");
        ValidatedSourceStore store = store();
        // Promote twice so a previously validated revision exists to restore: rollback means "go
        // back to the last revision that worked", not "give up and fall to the bundled floor".
        promote(store, bundled, first);
        promote(store, bundled, candidate);
        assertEquals(ValidatedSourceStore.revision(candidate),
                ValidatedSourceStore.revision(store.load(bundled)));

        assertEquals(ValidatedSourceStore.FailureOutcome.KEPT,
                store.recordFailure(bundled, "IOException", 2_000L));
        assertEquals(ValidatedSourceStore.FailureOutcome.KEPT,
                store.recordFailure(bundled, "IOException", 3_000L));
        // A success in between restarts the streak: these sources fail on transport routinely.
        store.noteSuccess(bundled);
        assertEquals(ValidatedSourceStore.FailureOutcome.KEPT,
                store.recordFailure(bundled, "IOException", 4_000L));
        assertEquals(ValidatedSourceStore.FailureOutcome.KEPT,
                store.recordFailure(bundled, "IOException", 5_000L));
        assertEquals(ValidatedSourceStore.FailureOutcome.ROLLED_BACK,
                store.recordFailure(bundled, "SocketTimeoutException", 6_000L));
        assertEquals(ValidatedSourceStore.FailureOutcome.KEPT,
                store.recordFailure(bundled, "IOException", 7_000L));

        ValidatedSourceStore reopened = store();
        assertEquals(ValidatedSourceStore.revision(first),
                ValidatedSourceStore.revision(reopened.load(bundled)));
        assertEquals(ValidatedSourceStore.revision(first),
                reopened.state(bundled).currentRevision);
    }

    @Test public void aRolledBackRevisionIsRememberedAsRejectedWithItsReason() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", "web-selector", 2, "old");
        AnimekoDefaultMediaSources.SourceConfig candidate = source("senzhiwu-dongman", "web-selector", 2, "new");
        ValidatedSourceStore store = store();
        promote(store, bundled, candidate);
        for (int attempt = 0; attempt < ValidatedSourceStore.FAILURES_BEFORE_ROLLBACK; attempt++)
            store.recordFailure(bundled, "IOException", 2_000L + attempt);
        ValidatedSourceStore.RevisionState state = store().state(bundled);
        assertEquals("", state.currentRevision);
        assertTrue(state.rejectedRevision.startsWith(
                ValidatedSourceStore.revision(candidate).substring(0, 8)));
        assertEquals("IOException", state.rejectedReason);
    }

    @Test public void nothingIsRolledBackWhenNoRevisionWasPromoted() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", "web-selector", 2, "old");
        ValidatedSourceStore store = store();
        for (int attempt = 0; attempt < 10; attempt++)
            assertEquals(ValidatedSourceStore.FailureOutcome.NO_PROMOTION,
                    store.recordFailure(bundled, "IOException", 2_000L + attempt));
        assertEquals(ValidatedSourceStore.revision(bundled),
                ValidatedSourceStore.revision(store.load(bundled)));
    }

    @Test public void anOldFailureStreakDoesNotAccumulateAcrossTheWindow() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", "web-selector", 2, "old");
        AnimekoDefaultMediaSources.SourceConfig candidate = source("senzhiwu-dongman", "web-selector", 2, "new");
        ValidatedSourceStore store = store();
        promote(store, bundled, candidate);
        store.recordFailure(bundled, "IOException", 2_000L);
        store.recordFailure(bundled, "IOException", 3_000L);
        long later = 3_000L + ValidatedSourceStore.FAILURE_WINDOW_MS + 1L;
        assertEquals(ValidatedSourceStore.FailureOutcome.KEPT,
                store.recordFailure(bundled, "IOException", later));
        assertEquals(ValidatedSourceStore.revision(candidate),
                ValidatedSourceStore.revision(store.load(bundled)));
    }

    @Test public void failureReasonsAreBoundedAndPrintable() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", "web-selector", 2, "old");
        AnimekoDefaultMediaSources.SourceConfig candidate = source("senzhiwu-dongman", "web-selector", 2, "new");
        ValidatedSourceStore store = store();
        promote(store, bundled, candidate);
        for (int attempt = 0; attempt < ValidatedSourceStore.FAILURES_BEFORE_ROLLBACK; attempt++)
            store.recordFailure(bundled, "bad reason with spaces and 中文 \n newline", 2_000L + attempt);
        ValidatedSourceStore.RevisionState state = store().state(bundled);
        assertTrue(state.rejectedReason.length() <= 64);
        assertTrue(state.rejectedReason.matches("[A-Za-z0-9_.:-]+"));
    }

    /**
     * Promotes a rewritten definition of a real pinned source and leaves the resulting store file
     * under {@code build/device-fixtures/} so a device run can exercise the rollback path without
     * waiting for a subscription feed to publish a new revision.
     */
    @Test public void aPromotedRewrittenDefinitionSurvivesAReopenAndIsWrittenForTheDeviceRun()
            throws Exception {
        File asset = new File("src/main/assets/animeko-default-sources/css1.json");
        org.junit.Assume.assumeTrue(asset.isFile());
        java.util.List<AnimekoDefaultMediaSources.SourceConfig> feed =
                AnimekoDefaultMediaSources.parseFeed("css1",
                        java.nio.file.Files.readAllBytes(asset.toPath()));
        AnimekoDefaultMediaSources.SourceConfig bundled = null;
        for (AnimekoDefaultMediaSources.SourceConfig candidate : feed)
            if ("senzhiwu-dongman".equals(candidate.id)) bundled = candidate;
        org.junit.Assume.assumeNotNull(bundled);

        org.json.JSONObject arguments = new org.json.JSONObject(bundled.argumentsJson);
        org.json.JSONObject searchConfig = arguments.optJSONObject("searchConfig");
        org.junit.Assume.assumeNotNull(searchConfig);
        searchConfig.put("searchUrl", "https://unreachable.invalid/?q={keyword}");
        // A promotable definition must not rely on filters this module does not implement; the
        // bundled entry carries them, which is why the bundled set is never re-promoted as-is.
        searchConfig.put("filterByEpisodeSort", false);
        searchConfig.put("filterBySubjectName", false);
        searchConfig.remove("selectMedia");
        searchConfig.remove("defaultResolution");
        searchConfig.remove("defaultSubtitleLanguage");
        org.json.JSONObject subjectFormat = searchConfig.optJSONObject("selectorSubjectFormatA");
        if (subjectFormat != null) subjectFormat.put("preferShorterName", false);
        String rewritten = arguments.toString();
        AnimekoDefaultMediaSources.SourceConfig candidate = AnimekoDefaultMediaSources.parseFeed(
                "css1", ("{\"mediaSources\":[{\"id\":\"" + bundled.id + "\",\"factoryId\":\""
                        + bundled.factoryId + "\",\"version\":" + bundled.version
                        + ",\"arguments\":" + rewritten + "}]}")
                        .getBytes(StandardCharsets.UTF_8)).get(0);
        assertTrue(String.valueOf(source_issue(candidate)),
                source_issue(candidate) == null);

        ValidatedSourceStore store = store();
        String revision = ValidatedSourceStore.revision(candidate);
        assertTrue(store.promote(bundled, candidate, new ValidatedSourceStore.Evidence(
                revision, 1_000L, true, true, true, true)));
        assertEquals(revision, ValidatedSourceStore.revision(store().load(bundled)));

        File prepared = new File("build/device-fixtures");
        assertTrue(prepared.isDirectory() || prepared.mkdirs());
        for (File file : folder.getRoot().listFiles())
            java.nio.file.Files.copy(file.toPath(),
                    new File(prepared, file.getName()).toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertTrue(prepared.listFiles().length > 0);
    }
}
