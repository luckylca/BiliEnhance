package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Drives the promotion/rollback path on a real device with a definition that cannot work.
 *
 * <p>Promotion itself depends on evidence collected by the isolated validation workflow, which no
 * subscription feed has produced on this device yet. This test therefore promotes a rewritten copy
 * of a real pinned source whose search host cannot resolve, then lets the module's own runtime
 * accounting see three consecutive failures. What is being verified is the part that has never run
 * outside the JVM: that the store in the module's data directory puts that revision in force, that
 * the runtime failure path demotes it, and that the source falls back to the bundled definition.
 */
public final class SourceRevisionRollbackDeviceTest {
    private static final String TAG = "BCFSourcesRevision";
    private static final String KEYWORD = "葬送的芙莉莲";

    private static byte[] asset(Context context, String name) throws IOException {
        try (InputStream input = context.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) > 0) out.write(buffer, 0, count);
            return out.toByteArray();
        }
    }

    private static AnimekoDefaultMediaSources.SourceConfig bundledWedm(Context context)
            throws Exception {
        List<AnimekoDefaultMediaSources.SourceConfig> sources =
                AnimekoDefaultMediaSources.parseFeed("css1",
                        asset(context, "animeko-default-sources/css1.json"));
        for (AnimekoDefaultMediaSources.SourceConfig source : sources)
            if ("senzhiwu-dongman".equals(source.id)) return source;
        throw new AssertionError("bundled senzhiwu-dongman source is missing from the installed assets");
    }

    private static AnimekoDefaultMediaSources.SourceConfig unreachableWedm(
            AnimekoDefaultMediaSources.SourceConfig bundled) throws Exception {
        JSONObject arguments = new JSONObject(bundled.argumentsJson);
        JSONObject searchConfig = arguments.getJSONObject("searchConfig");
        searchConfig.put("searchUrl", "https://unreachable.invalid/?q={keyword}");
        // A promotable definition must not rely on the preferences this module does not implement;
        // the bundled entry carries them, which is why the bundled set is never re-promoted as-is.
        searchConfig.put("filterByEpisodeSort", false);
        searchConfig.put("filterBySubjectName", false);
        searchConfig.remove("selectMedia");
        searchConfig.remove("defaultResolution");
        searchConfig.remove("defaultSubtitleLanguage");
        JSONObject subjectFormat = searchConfig.optJSONObject("selectorSubjectFormatA");
        if (subjectFormat != null) subjectFormat.put("preferShorterName", false);
        return AnimekoDefaultMediaSources.parseFeed("css1",
                ("{\"mediaSources\":[{\"id\":\"" + bundled.id + "\",\"factoryId\":\""
                        + bundled.factoryId + "\",\"version\":" + bundled.version
                        + ",\"arguments\":" + arguments + "}]}")
                        .getBytes(StandardCharsets.UTF_8)).get(0);
    }

    @Test public void aPromotedDefinitionThatKeepsFailingFallsBackToBundled() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        AnimekoDefaultMediaSources.SourceConfig bundled = bundledWedm(context);
        AnimekoDefaultMediaSources.SourceConfig candidate = unreachableWedm(bundled);
        String bundledRevision = ValidatedSourceStore.revision(bundled);
        String candidateRevision = ValidatedSourceStore.revision(candidate);
        assertTrue("the rewritten definition must be a different revision",
                !candidateRevision.equals(bundledRevision));

        File directory = new File(context.getFilesDir(), "validated-source-revisions");
        ValidatedSourceStore store = new ValidatedSourceStore(directory);
        try {
            assertTrue(store.promote(bundled, candidate, new ValidatedSourceStore.Evidence(
                    candidateRevision, System.currentTimeMillis(), true, true, true, true)));
            assertEquals("the promoted revision must be the one in force on this device",
                    candidateRevision, ValidatedSourceStore.revision(store.load(bundled)));

            String providerId = io.github.luckylca.bilienhance.data.catalog.AnimekoMediaSourceCatalog
                    .providerId(bundled);
            assertTrue("the source must resolve to a site provider", !providerId.isEmpty());

            for (int attempt = 1; attempt <= ValidatedSourceStore.FAILURES_BEFORE_ROLLBACK;
                    attempt++) {
                String reason = "unknown";
                try {
                    new io.github.luckylca.bilienhance.data.catalog.AnimekoMediaSourceCatalog(
                            context, store.load(bundled), KEYWORD)
                            .search(KEYWORD, 0, null);
                } catch (IOException expected) {
                    reason = expected.getClass().getSimpleName();
                }
                AnimekoDefaultMediaSources.recordSourceOutcome(context, providerId, false, reason);
                ValidatedSourceStore.RevisionState state = store.state(bundled);
                Log.i(TAG, "attempt=" + attempt + " reason=" + reason + " " + state.describe());
            }

            ValidatedSourceStore.RevisionState state = store.state(bundled);
            assertTrue("the failing revision must be remembered as rejected",
                    state.rejectedRevision.startsWith(candidateRevision.substring(0, 8)));
            assertEquals("no earlier validated revision exists, so the source is blocked",
                    "", state.currentRevision);
            assertEquals("the source falls back to the bundled definition", bundledRevision,
                    ValidatedSourceStore.revision(store.load(bundled)));
            Log.i(TAG, "rolledBack candidate=" + candidateRevision.substring(0, 8)
                    + " bundled=" + bundledRevision.substring(0, 8) + " " + state.describe());
        } finally {
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) assertTrue(file.delete() || !file.exists());
        }
    }
}
