package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * The bundled feed is the floor every promotion is compared against, so it is also the only honest
 * test of whether the promotion gate accepts what this module actually ships.
 */
public final class BundledSourceGateSurveyTest {
    private static List<AnimekoDefaultMediaSources.SourceConfig> bundled() throws Exception {
        File asset = new File("src/main/assets/animeko-default-sources/css1.json");
        org.junit.Assume.assumeTrue(asset.isFile());
        return AnimekoDefaultMediaSources.parseFeed("css1", Files.readAllBytes(asset.toPath()));
    }

    @Test public void everyBundledSourceIsStructurallyExecutable() throws Exception {
        List<String> blocked = new ArrayList<>();
        for (AnimekoDefaultMediaSources.SourceConfig source : bundled()) {
            String issue = SourceProtocolValidator.structuralIssue(source);
            if (issue != null) blocked.add(source.id + "=" + issue);
        }
        assertTrue("bundled sources rejected structurally: " + blocked, blocked.isEmpty());
    }

    @Test public void theBundledFeedDoesDeclarePreferencesThisModuleDoesNotImplement() throws Exception {
        int withIgnored = 0;
        for (AnimekoDefaultMediaSources.SourceConfig source : bundled())
            if (!SourceProtocolValidator.ignoredPreferences(source).isEmpty()) withIgnored++;
        // This is why the promotion gate cannot be the full check(): these definitions are shipped
        // and used with those preferences ignored, so refusing to promote an identical one would be
        // a rule the module itself does not follow.
        assertTrue("no bundled source ignores anything: " + withIgnored, withIgnored > 0);
    }

    @Test public void aBrokenSearchUrlIsStillRefused() throws Exception {
        AnimekoDefaultMediaSources.SourceConfig source = bundled().get(0);
        org.json.JSONObject arguments = new org.json.JSONObject(source.argumentsJson);
        arguments.getJSONObject("searchConfig").put("searchUrl", "ftp://nope/?q={keyword}");
        String broken = arguments.toString();
        AnimekoDefaultMediaSources.SourceConfig mutated = AnimekoDefaultMediaSources.parseFeed(
                "css1", ("{\"mediaSources\":[{\"id\":\"" + source.id + "\",\"factoryId\":\""
                        + source.factoryId + "\",\"version\":" + source.version
                        + ",\"arguments\":" + broken + "}]}").getBytes("UTF-8")).get(0);
        assertFalse(SourceProtocolValidator.structuralIssue(mutated) == null);
    }
}
