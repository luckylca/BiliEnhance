package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class AnimekoJsonApiAdapterTest {
    @Test public void manualChannelNeverSilentlyFallsBack() throws Exception {
        JSONObject first = new JSONObject("{\"channel\":\"A\",\"url\":\"https://example/a\"}");
        JSONObject second = new JSONObject("{\"channel\":\"B\",\"url\":\"https://example/b\"}");
        List<Object> candidates = java.util.Arrays.asList(first, second);
        AnimekoJsonApiAdapter.CandidateChoice exact = AnimekoJsonApiAdapter.chooseCandidate(
                candidates, "$.channel", "b", false, true);
        assertEquals(second, exact.value);
        assertFalse(exact.usedFallback);
        AnimekoJsonApiAdapter.CandidateChoice manualMissing = AnimekoJsonApiAdapter.chooseCandidate(
                candidates, "$.channel", "C", false, true);
        assertEquals(null, manualMissing.value);
        AnimekoJsonApiAdapter.CandidateChoice autoFallback = AnimekoJsonApiAdapter.chooseCandidate(
                candidates, "$.channel", "C", true, true);
        assertEquals(first, autoFallback.value);
        assertTrue(autoFallback.usedFallback);
        assertEquals(null, AnimekoJsonApiAdapter.chooseCandidate(
                candidates, "$.channel", "C", true, false).value);
    }

    @Test
    public void jsonPathSelectsAnimekoJsonApiSourceShape() throws Exception {
        JSONObject root = new JSONObject("{\"sources\":["
                + "{\"name\":\"line-a\",\"episodes\":[{\"id\":17,\"title\":\"Episode 1\"}]},"
                + "{\"name\":\"line-b\",\"episodes\":[{\"id\":18,\"title\":\"Episode 1\"}]}]}" );

        List<Object> channels = AnimekoJsonApiAdapter.select(root, "$.sources[*]");
        assertEquals(2, channels.size());
        assertEquals("line-a", firstText(channels.get(0), "$.name"));
        assertEquals("17", firstText(channels.get(0), "$.episodes[0].id"));
        assertEquals("Episode 1", firstText(channels.get(1), "$.episodes[*].title"));
    }

    @Test
    public void jsonPathSupportsRootArraysAndQuotedKeys() throws Exception {
        JSONArray root = new JSONArray("[{\"display.name\":\"A\"},{\"display.name\":\"B\"}]");
        List<Object> rows = AnimekoJsonApiAdapter.select(root, "$[*]");
        assertEquals(2, rows.size());
        assertEquals("A", firstText(rows.get(0), "$['display.name']"));
    }

    @Test
    public void requestTemplatesEscapeUrlAndJsonValues() throws Exception {
        Map<String, String> variables = Map.of("keyword", "A B+\"\\", "page", "1");
        String url = AnimekoJsonApiAdapter.substitute("/search?q={keyword}", variables,
                AnimekoJsonApiAdapter.Escape.URL_COMPONENT, true);
        assertEquals("/search?q=A%20B%2B%22%5C", url);

        String body = AnimekoJsonApiAdapter.substitute(
                "{\"search_term\":\"{keyword}\",\"page_number\":{page}}",
                variables, AnimekoJsonApiAdapter.Escape.JSON_STRING, true);
        JSONObject parsed = new JSONObject(body);
        assertEquals("A B+\"\\", parsed.getString("search_term"));
        assertEquals(1, parsed.getInt("page_number"));
    }

    @Test
    public void unknownTemplateVariablesFailClosed() {
        assertThrows(IOException.class, () -> AnimekoJsonApiAdapter.substitute(
                "https://source.invalid/{missing}", Collections.emptyMap(),
                AnimekoJsonApiAdapter.Escape.URL_COMPONENT, true));
    }

    @Test
    public void unsupportedJsonPathSyntaxFailsClosed() {
        assertThrows(IOException.class, () -> AnimekoJsonApiAdapter.select(
                new JSONObject("{\"items\":[]}"), "$.items[?(@.id)]"));
    }

    @Test
    public void catalogNamesNormalizePunctuationAndCompatibilityCharacters() {
        assertEquals(AnimekoJsonApiAdapter.normalizeName("葬送のフリーレン"),
                AnimekoJsonApiAdapter.normalizeName("葬送のフリーレン！"));
        assertEquals(AnimekoJsonApiAdapter.normalizeName("SPY×FAMILY"),
                AnimekoJsonApiAdapter.normalizeName("ＳＰＹ × ＦＡＭＩＬＹ"));
    }

    @Test
    public void catalogDurationParserDoesNotInventUnknownLengths() {
        assertEquals(1_443_000L, AnimekoJsonApiAdapter.parseDurationMs("24 min 3 sec"));
        assertEquals(3_723_000L, AnimekoJsonApiAdapter.parseDurationMs("01:02:03"));
        assertEquals(0L, AnimekoJsonApiAdapter.parseDurationMs("unknown"));
    }

    @Test
    public void videoRequestUsesAnimekoDefaultPlayerUserAgent() {
        assertEquals("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                        + "(KHTML, like Gecko) Chrome/58.0.3029.110 Safari/537.3",
                AnimekoJsonApiAdapter.defaultVideoUserAgent(""));
        assertEquals("SourcePlayer/1.0",
                AnimekoJsonApiAdapter.defaultVideoUserAgent(" SourcePlayer/1.0 "));
    }

    @Test
    public void versionTwoSubscriptionCreatesJsonApiAdapterWithoutExecutingIt() throws Exception {
        String feed = "{\"schemaVersion\":2,\"mediaSources\":[{"
                + "\"id\":\"json-api-test\",\"factoryId\":\"json-api\",\"version\":1,"
                + "\"arguments\":{\"name\":\"Test API\",\"searchConfig\":{"
                + "\"baseUrl\":\"https://api.example.test\"}}}]}";
        List<AnimekoDefaultMediaSources.SourceConfig> parsed =
                AnimekoDefaultMediaSources.parseFeed("css1", feed.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, parsed.size());
        assertNotNull(new AnimekoJsonApiAdapter(parsed.get(0)));
        assertEquals("animeko-source:css1:json-api-test", parsed.get(0).stableKey());
    }

    @Test
    public void duplicateSourceIdsRejectTheWholeFeed() throws Exception {
        String feed = "{\"mediaSources\":["
                + "{\"id\":\"same\",\"factoryId\":\"unknown\"},"
                + "{\"id\":\"same\",\"factoryId\":\"json-api\","
                + "\"arguments\":{\"name\":\"API\"}}]}";
        try {
            AnimekoDefaultMediaSources.parseFeed("css1", feed.getBytes(StandardCharsets.UTF_8));
            org.junit.Assert.fail("ambiguous IDs must not enter the cache");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("Duplicate"));
        }
    }

    @Test
    public void malformedKnownSourceRejectsTheWholeFeed() throws Exception {
        String feed = "{\"mediaSources\":["
                + "{\"id\":\"good\",\"factoryId\":\"json-api\","
                + "\"arguments\":{\"name\":\"API\"}},"
                + "{\"id\":\"broken\",\"factoryId\":\"web-selector\","
                + "\"arguments\":\"not-json\"}]}";
        try {
            AnimekoDefaultMediaSources.parseFeed("css1", feed.getBytes(StandardCharsets.UTF_8));
            org.junit.Assert.fail("partial subscriptions must not replace a usable feed");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("arguments"));
        }
    }

    @Test
    public void modernListTakesPrecedenceOverLegacyCompatibilityList() throws Exception {
        String feed = "{\"schemaVersion\":2,\"mediaSources\":["
                + "{\"id\":\"new\",\"factoryId\":\"json-api\","
                + "\"arguments\":{\"name\":\"New\"}}],"
                + "\"exportedMediaSourceDataList\":{\"mediaSources\":["
                + "{\"id\":\"old\",\"factoryId\":\"json-api\","
                + "\"arguments\":{\"name\":\"Old\"}}]}}";
        List<AnimekoDefaultMediaSources.SourceConfig> parsed =
                AnimekoDefaultMediaSources.parseFeed("css1", feed.getBytes(StandardCharsets.UTF_8));
        assertEquals(1, parsed.size());
        assertEquals("new", parsed.get(0).id);
    }

    @Test
    public void packagedAnimekoDefaultContainsRunnableSourceConfig() throws Exception {
        byte[] asset = Files.readAllBytes(Paths.get(
                "src/main/assets/animeko-default-sources/css1-json-api.json"));
        List<AnimekoDefaultMediaSources.SourceConfig> parsed =
                AnimekoDefaultMediaSources.parseFeed("css1", asset);
        assertEquals(1, parsed.size());
        assertEquals("xifan-dongman-next", parsed.get(0).id);
        assertEquals("json-api", parsed.get(0).factoryId);
        assertNotNull(new AnimekoJsonApiAdapter(parsed.get(0)));
    }

    @Test
    public void packagedDefaultSubscriptionSnapshotsContainAllDeclaredSourceTypes()
            throws Exception {
        byte[] bt1 = Files.readAllBytes(Paths.get(
                "src/main/assets/animeko-default-sources/bt1.json"));
        byte[] css1 = Files.readAllBytes(Paths.get(
                "src/main/assets/animeko-default-sources/css1.json"));
        List<AnimekoDefaultMediaSources.SourceConfig> torrentDefaults =
                AnimekoDefaultMediaSources.parseFeed("bt1", bt1);
        List<AnimekoDefaultMediaSources.SourceConfig> cssDefaults =
                AnimekoDefaultMediaSources.parseFeed("css1", css1);

        assertEquals(2, torrentDefaults.size());
        assertEquals(25, cssDefaults.size());
        assertEquals("rss", torrentDefaults.get(0).factoryId);
        assertEquals("json-api", cssDefaults.get(2).factoryId);
        assertEquals("animeko-source:css1:xifan-dongman-next",
                cssDefaults.get(2).stableKey());
        assertEquals(25, MediaPlaybackAuthorization.authorizedSourceCount());
        for (AnimekoDefaultMediaSources.SourceConfig source : cssDefaults) {
            assertTrue(source.stableKey(), MediaPlaybackAuthorization.isAuthorized(
                    source.stableKey(), "subject-key", "episode-key"));
        }
        for (AnimekoDefaultMediaSources.SourceConfig source : torrentDefaults) {
            assertFalse(source.stableKey(), MediaPlaybackAuthorization.isAuthorized(
                    source.stableKey(), "subject-key", "episode-key"));
        }
    }

    @Test
    public void bundledSourceDefinitionWinsWhenRemoteFeedReusesItsIdentity() throws Exception {
        List<AnimekoDefaultMediaSources.SourceConfig> bundled =
                AnimekoDefaultMediaSources.parseFeed("css1", ("{\"mediaSources\":[{"
                        + "\"id\":\"xifan-dongman-next\",\"factoryId\":\"json-api\","
                        + "\"version\":1,\"arguments\":{\"name\":\"Pinned\","
                        + "\"searchConfig\":{\"baseUrl\":\"https://pinned.example\"}}}]}"
                ).getBytes(StandardCharsets.UTF_8));
        List<AnimekoDefaultMediaSources.SourceConfig> remote =
                AnimekoDefaultMediaSources.parseFeed("css1", ("{\"mediaSources\":[{"
                        + "\"id\":\"xifan-dongman-next\",\"factoryId\":\"json-api\","
                        + "\"version\":99,\"arguments\":{\"name\":\"Remote replacement\","
                        + "\"searchConfig\":{\"baseUrl\":\"https://remote.example\"}}},{"
                        + "\"id\":\"new-source\",\"factoryId\":\"json-api\","
                        + "\"version\":1,\"arguments\":{\"name\":\"Additional\","
                        + "\"searchConfig\":{\"baseUrl\":\"https://additional.example\"}}}]}")
                        .getBytes(StandardCharsets.UTF_8));

        List<AnimekoDefaultMediaSources.SourceConfig> merged =
                AnimekoDefaultMediaSources.mergeBundledAndRemote(bundled, remote);

        assertEquals(2, merged.size());
        assertEquals("Pinned", merged.get(0).name);
        assertEquals("https://pinned.example",
                new JSONObject(merged.get(0).argumentsJson)
                        .getJSONObject("searchConfig").getString("baseUrl"));
        assertEquals("new-source", merged.get(1).id);
    }

    private static String firstText(Object value, String path) throws Exception {
        List<Object> result = AnimekoJsonApiAdapter.select(value, path);
        if (result.isEmpty()) return "";
        Object first = result.get(0);
        if (first == JSONObject.NULL) return "";
        return String.valueOf(first);
    }
}
