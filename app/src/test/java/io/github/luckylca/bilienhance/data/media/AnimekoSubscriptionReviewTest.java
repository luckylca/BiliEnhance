package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class AnimekoSubscriptionReviewTest {
    @Test public void reorderedJsonKeysDoNotCreateAFalseUpdate() throws Exception {
        String start = "{\"mediaSources\":[{\"id\":\"senzhiwu-dongman\",\"factoryId\":\"web-selector\","
                + "\"version\":2,\"arguments\":";
        List<AnimekoDefaultMediaSources.SourceConfig> bundled = AnimekoDefaultMediaSources
                .parseFeed("css1", (start + "{\"name\":\"Example\",\"options\":{\"a\":1,\"b\":2}}}]}")
                        .getBytes(StandardCharsets.UTF_8));
        List<AnimekoDefaultMediaSources.SourceConfig> remote = AnimekoDefaultMediaSources
                .parseFeed("css1", (start + "{\"options\":{\"b\":2,\"a\":1.0},\"name\":\"Example\"}}]}")
                        .getBytes(StandardCharsets.UTF_8));
        assertEquals("unchanged", AnimekoDefaultMediaSources.reviewUpdates(
                bundled, remote, 1L).get(0).status);
    }

    @Test public void changedKnownIdsAreCandidatesWhileNewAndIncompatibleStayBlocked()
            throws Exception {
        List<AnimekoDefaultMediaSources.SourceConfig> bundled = parse(
                entry("senzhiwu-dongman", "web-selector", 2, "A", "old") + ","
                + entry("jibi-dongman", "web-selector", 2, "B", "same") + ","
                + entry("dilidili", "web-selector", 2, "C", "old") + ","
                + entry("qukanba", "web-selector", 2, "D", "old"));
        List<AnimekoDefaultMediaSources.SourceConfig> remote = parse(
                entry("senzhiwu-dongman", "web-selector", 2, "renamed", "new") + ","
                + entry("jibi-dongman", "web-selector", 2, "B", "same") + ","
                + entry("dilidili", "web-selector", 3, "C", "new") + ","
                + entry("unknown-upstream", "web-selector", 2, "new source", "new"));
        Map<String, String> statuses = new HashMap<>();
        for (AnimekoDefaultMediaSources.SourceUpdate update :
                AnimekoDefaultMediaSources.reviewUpdates(bundled, remote, 1234L)) {
            statuses.put(update.sourceKey, update.status);
            assertEquals(1234L, update.fetchedAtMs);
        }
        assertEquals("pending_validation", statuses.get("animeko-source:css1:senzhiwu-dongman"));
        assertEquals("unchanged", statuses.get("animeko-source:css1:jibi-dongman"));
        assertEquals("unsupported_protocol", statuses.get("animeko-source:css1:dilidili"));
        assertEquals("pending_authorization", statuses.get("animeko-source:css1:unknown-upstream"));
        assertEquals("missing_from_subscription", statuses.get("animeko-source:css1:qukanba"));
    }

    private static List<AnimekoDefaultMediaSources.SourceConfig> parse(String entries)
            throws Exception {
        return AnimekoDefaultMediaSources.parseFeed("css1", ("{\"mediaSources\":[" + entries
                + "]}").getBytes(StandardCharsets.UTF_8));
    }

    private static String entry(String id, String factory, int version, String name, String value) {
        return "{\"id\":\"" + id + "\",\"factoryId\":\"" + factory + "\",\"version\":"
                + version + ",\"arguments\":{\"name\":\"" + name + "\",\"rule\":\""
                + value + "\"}}";
    }
}
