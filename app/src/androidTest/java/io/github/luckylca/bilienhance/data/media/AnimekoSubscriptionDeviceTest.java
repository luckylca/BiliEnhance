package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;

import org.junit.Test;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.io.File;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assume.assumeFalse;

public class AnimekoSubscriptionDeviceTest {
    @Test public void remoteUpdatesAreReportedWithoutBecomingPlaybackGrants() throws Exception {
        BuiltinMediaSourceRegistry registry = CatalogProviderClient.animekoDefaultMediaSources(
                InstrumentationRegistry.getInstrumentation().getTargetContext(), null);
        assumeFalse("No usable remote or saved CSS1 snapshot", registry.updates.isEmpty());
        Set<String> ids = new HashSet<>();
        for (BuiltinMediaSourceRegistry.Update row : registry.updates) {
            if ("pending_validation".equals(row.status))
                android.util.Log.i("BCFSubscriptionTest", "source=" + row.id
                        + " protocolIssue=" + (row.protocolIssue.isEmpty() ? "none" : row.protocolIssue));
            assertTrue(row.id.startsWith("animeko-source:css1:"));
            assertTrue("duplicate source identity", ids.add(row.id));
            assertTrue("invalid update timestamp", row.fetchedAtMs > 0);
            assertTrue("unknown review status", row.status.equals("unchanged")
                    || row.status.equals("pending_validation")
                    || row.status.equals("pending_authorization")
                    || row.status.equals("unsupported_protocol")
                    || row.status.equals("invalid_configuration")
                    || row.status.equals("missing_from_subscription"));
            if (row.status.equals("pending_authorization"))
                assertTrue(!MediaPlaybackAuthorization.isKnownSourceKey(row.id));
        }
    }

    @Test public void bundledFeedLoadsAndAmbiguousFeedFailsClosed() throws Exception {
        AnimekoDefaultMediaSources.Snapshot snapshot =
                AnimekoDefaultMediaSources.loadPinnedBundled(
                        InstrumentationRegistry.getInstrumentation().getTargetContext());
        assertEquals(24, snapshot.sources.size());
        String duplicate = "{\"mediaSources\":["
                + "{\"id\":\"same\",\"factoryId\":\"json-api\",\"arguments\":{\"name\":\"A\"}},"
                + "{\"id\":\"same\",\"factoryId\":\"json-api\",\"arguments\":{\"name\":\"B\"}}]}";
        try {
            AnimekoDefaultMediaSources.parseFeed("css1", duplicate.getBytes(StandardCharsets.UTF_8));
            fail("duplicate source ID accepted");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Duplicate"));
        }
    }

    @Test public void persistedSnapshotSurvivesInvalidReplacement() throws Exception {
        File dir = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getCacheDir(), "subscription-device-test");
        assertTrue(dir.isDirectory() || dir.mkdirs());
        byte[] valid = ("{\"schemaVersion\":2,\"mediaSources\":[{\"id\":\"example\","
                + "\"factoryId\":\"json-api\",\"arguments\":{\"name\":\"Original\"}}]}")
                .getBytes(StandardCharsets.UTF_8);
        assertTrue(AnimekoDefaultMediaSources.writePersistedFeed(dir, "css1", valid));
        byte[] invalid = "{\"mediaSources\":[{}]}".getBytes(StandardCharsets.UTF_8);
        assertTrue(!AnimekoDefaultMediaSources.writePersistedFeed(dir, "css1", invalid));
        AnimekoDefaultMediaSources.CachedFeed restored =
                AnimekoDefaultMediaSources.readPersistedFeed(dir, "css1");
        assertEquals("Original", restored.sources.get(0).name);
        assertTrue(restored.fetchedAtMs > 0);
        assertTrue(new File(dir, "animeko-subscription-css1.json").delete());
        assertTrue(dir.delete());
    }

    @Test public void staticNestedVideoPolicyRespectsSourceSetting() throws Exception {
        JSONObject matcher = new JSONObject("{\"enableNestedUrl\":false,\"matchNestedUrl\":\"nested\"}");
        assertEquals(null, AnimekoWebSelectorAdapter.nestedVideoPattern(matcher));
        matcher.put("enableNestedUrl", true);
        assertTrue(AnimekoWebSelectorAdapter.nestedVideoPattern(matcher)
                .matcher("https://example.test/nested").find());
    }

    @Test public void configuredVideoPatternDoesNotAcceptAnUnmatchedMp4() {
        java.util.regex.Pattern matcher = java.util.regex.Pattern.compile("\\.m3u8(?:\\?.*)?$");
        assertEquals("https://cdn.example/video.m3u8?token=1",
                AnimekoWebSelectorAdapter.matchingMediaUrl(
                        "https://cdn.example/video.m3u8?token=1", matcher));
        assertEquals("", AnimekoWebSelectorAdapter.matchingMediaUrl(
                "https://cdn.example/video.mp4", matcher));
    }

    @Test public void manualJsonApiChannelDoesNotSilentlyFallback() throws Exception {
        java.util.List<Object> candidates = java.util.Collections.singletonList(
                new JSONObject("{\"channel\":\"A\",\"url\":\"https://example.test/a\"}"));
        AnimekoJsonApiAdapter.CandidateChoice manual = AnimekoJsonApiAdapter.chooseCandidate(
                candidates, "$.channel", "B", false, true);
        assertEquals(null, manual.value);
        AnimekoJsonApiAdapter.CandidateChoice automatic = AnimekoJsonApiAdapter.chooseCandidate(
                candidates, "$.channel", "B", true, true);
        assertTrue(automatic.usedFallback);
        assertEquals(candidates.get(0), automatic.value);
    }
}
