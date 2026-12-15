package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Test;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public class ValidatedSourceStoreDeviceTest {
    private static AnimekoDefaultMediaSources.SourceConfig source(String id, int version,
            String rule) throws Exception {
        String json = "{\"mediaSources\":[{\"id\":\"" + id
                + "\",\"factoryId\":\"web-selector\",\"version\":" + version
                + ",\"arguments\":{\"name\":\"source\",\"searchConfig\":{"
                + "\"searchUrl\":\"https://example.test/?q={keyword}&v=" + rule + "\","
                + "\"subjectFormatId\":\"a\",\"selectorSubjectFormatA\":{\"selectLists\":\"a\"},"
                + "\"channelFormatId\":\"no-channel\","
                + "\"selectorChannelFormatNoChannel\":{\"selectEpisodes\":\"a\"}}}}]}";
        return AnimekoDefaultMediaSources.parseFeed("css1", json.getBytes(StandardCharsets.UTF_8)).get(0);
    }

    private static ValidatedSourceStore.Evidence proof(AnimekoDefaultMediaSources.SourceConfig source)
            throws Exception {
        return new ValidatedSourceStore.Evidence(ValidatedSourceStore.revision(source),
                System.currentTimeMillis(), true, true, true, true);
    }

    @Test public void validatedRevisionsPersistAndFallBackWithoutAcceptingUnknownSources()
            throws Exception {
        File directory = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getCacheDir().toPath(), "revision-device-").toFile();
        ValidatedSourceStore store = new ValidatedSourceStore(directory);
        AnimekoDefaultMediaSources.SourceConfig bundled = source("senzhiwu-dongman", 2, "bundled");
        AnimekoDefaultMediaSources.SourceConfig first = source("senzhiwu-dongman", 2, "first");
        AnimekoDefaultMediaSources.SourceConfig second = source("senzhiwu-dongman", 2, "second");
        assertEquals(bundled.argumentsJson, store.load(bundled).argumentsJson);
        assertTrue(store.promote(bundled, first, proof(first)));
        assertTrue(store.promote(bundled, second, proof(second)));
        assertEquals(second.argumentsJson, new ValidatedSourceStore(directory).load(bundled).argumentsJson);
        assertEquals(second.argumentsJson, AnimekoDefaultMediaSources.applyValidated(
                java.util.Collections.singletonList(bundled), store).get(0).argumentsJson);
        // A newly bundled definition invalidates evidence tied to the previous APK baseline.
        assertTrue(new JSONObject(store.load(source("senzhiwu-dongman", 2, "new-bundle"))
                .argumentsJson).getJSONObject("searchConfig").getString("searchUrl")
                .contains("v=new-bundle"));
        assertFalse(store.promote(bundled, first, proof(second)));
        AnimekoDefaultMediaSources.SourceConfig unknown = source("unknown-upstream", 2, "third");
        assertFalse(store.promote(unknown, unknown, proof(unknown)));
        File[] files = directory.listFiles();
        assertNotNull(files);
        assertEquals(1, files.length);
        JSONObject saved = new JSONObject(new String(Files.readAllBytes(files[0].toPath()),
                StandardCharsets.UTF_8));
        JSONObject current = saved.getJSONObject("current");
        JSONObject entry = current.getJSONObject("entry");
        entry.getJSONObject("arguments").getJSONObject("searchConfig")
                .put("filterBySubjectName", true);
        String feed = new JSONObject().put("mediaSources", new org.json.JSONArray().put(entry)).toString();
        AnimekoDefaultMediaSources.SourceConfig unsupported = AnimekoDefaultMediaSources.parseFeed(
                "css1", feed.getBytes(StandardCharsets.UTF_8)).get(0);
        current.put("revision", ValidatedSourceStore.revision(unsupported));
        Files.write(files[0].toPath(), saved.toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(first.argumentsJson, new ValidatedSourceStore(directory).load(bundled).argumentsJson);
        saved.getJSONObject("current").put("revision", "bad");
        Files.write(files[0].toPath(), saved.toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(first.argumentsJson, new ValidatedSourceStore(directory).load(bundled).argumentsJson);
        assertTrue(files[0].delete());
        assertTrue(directory.delete());
    }
}
