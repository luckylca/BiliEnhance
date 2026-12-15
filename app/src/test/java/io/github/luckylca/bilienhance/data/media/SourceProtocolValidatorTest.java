package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;
import java.nio.charset.StandardCharsets;

public final class SourceProtocolValidatorTest {
    private static AnimekoDefaultMediaSources.SourceConfig source(JSONObject config) throws Exception {
        JSONObject args = new JSONObject().put("name", "fixture").put("searchConfig", config);
        JSONObject item = new JSONObject().put("id", "senzhiwu-dongman").put("factoryId", "web-selector")
                .put("version", 2).put("arguments", args);
        String feed = new JSONObject().put("mediaSources", new org.json.JSONArray().put(item)).toString();
        return AnimekoDefaultMediaSources.parseFeed("css1", feed.getBytes(StandardCharsets.UTF_8)).get(0);
    }

    private static JSONObject valid() throws Exception {
        return new JSONObject().put("searchUrl", "https://example.test/?q={keyword}")
                .put("subjectFormatId", "a")
                .put("selectorSubjectFormatA", new JSONObject().put("selectLists", "a.result"))
                .put("channelFormatId", "no-channel")
                .put("selectorChannelFormatNoChannel", new JSONObject().put("selectEpisodes", "a.episode"));
    }

    @Test public void knownFormatsPassAndUnsupportedFeaturesFailExplicitly() throws Exception {
        assertEquals("", SourceProtocolValidator.check(source(valid())));
        assertEquals("unsupported_player_restriction", SourceProtocolValidator.check(source(
                valid().put("onlySupportsPlayers", new org.json.JSONArray().put("other")))));
        assertEquals("unsupported_auto_filter", SourceProtocolValidator.check(source(
                valid().put("filterBySubjectName", true))));
        assertEquals("unsupported_web_field", SourceProtocolValidator.check(source(
                valid().put("newUnrecognizedRule", true))));
        assertEquals("unsupported_channel_format", SourceProtocolValidator.check(source(
                valid().put("channelFormatId", "future-format"))));
        assertEquals("invalid_configuration", SourceProtocolValidator.check(source(
                valid().put("selectorSubjectFormatA", new JSONObject().put("selectLists", "[")))));
    }

    @Test public void implementedDefaultsAndWebAliasSearchNoLongerReportIgnored() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig declared = source(valid().put("defaultResolution", "720P")
                .put("defaultSubtitleLanguage", "CHT").put("searchUseSubjectNamesCount", 2));
        assertEquals("", SourceProtocolValidator.check(declared));
        assertFalse(SourceProtocolValidator.ignoredPreferences(declared).contains("media_defaults"));
        assertFalse(SourceProtocolValidator.ignoredPreferences(declared).contains("alias_search"));
    }

    @Test public void jsonApiUnsupportedAutoMatchIsReportedBeforeExecution() throws Exception {
        JSONObject config = new JSONObject().put("baseUrl", "https://example.test")
                .put("autoMatch", new JSONObject().put("enabled", true));
        JSONObject args = new JSONObject().put("name", "fixture").put("searchConfig", config);
        JSONObject item = new JSONObject().put("id", "xifan-dongman-next")
                .put("factoryId", "json-api").put("version", 1).put("arguments", args);
        String feed = new JSONObject().put("mediaSources", new org.json.JSONArray().put(item)).toString();
        AnimekoDefaultMediaSources.SourceConfig source = AnimekoDefaultMediaSources.parseFeed(
                "css1", feed.getBytes(StandardCharsets.UTF_8)).get(0);
        assertEquals("unsupported_auto_match", SourceProtocolValidator.check(source));
    }

    @Test public void incompatibleProtocolCannotBePromotedByClaimedEvidence() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig bundled = source(valid());
        AnimekoDefaultMediaSources.SourceConfig candidate = source(valid().put("newRule", true));
        ValidatedSourceStore.Evidence alleged = new ValidatedSourceStore.Evidence(
                ValidatedSourceStore.revision(candidate), 1000, true, true, true, true);
        assertFalse(ValidatedSourceStore.eligible(bundled, candidate, alleged));
        assertTrue(ValidatedSourceStore.eligible(bundled, bundled, new ValidatedSourceStore.Evidence(
                ValidatedSourceStore.revision(bundled), 1000, true, true, true, true)));
    }
}
