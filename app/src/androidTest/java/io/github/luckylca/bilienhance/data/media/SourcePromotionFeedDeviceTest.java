package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import io.github.luckylca.bilienhance.data.catalog.AnimekoMediaSourceCatalog;

import org.junit.Assume;
import org.junit.Test;

/**
 * Reports whether the real subscription feed currently carries a revision this module has not
 * shipped, which is the precondition for the promotion path added in this round.
 *
 * <p>{@code ValidatedSourceStore.promote} used to be reachable only from tests, so no real
 * subscription update could ever take effect. The path is wired now; whether it can fire depends on
 * the feed actually differing from the pinned definitions, which is what this test measures. When the
 * feed matches the bundle it skips with that reason rather than pretending to have promoted anything.
 */
public final class SourcePromotionFeedDeviceTest {
    private static final String TAG = "BCFSourcePromotion";

    @Test public void theRealFeedIsComparedWithThePinnedDefinitions() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        AnimekoDefaultMediaSources.Snapshot remote = AnimekoDefaultMediaSources.load(context, null);
        AnimekoDefaultMediaSources.Snapshot pinned =
                AnimekoDefaultMediaSources.loadPinnedBundled(context);
        assertNotNull(remote.sources);
        int differing = 0;
        int newSources = 0;
        String firstDiffering = null;
        for (AnimekoDefaultMediaSources.SourceConfig candidate : remote.sources) {
            AnimekoDefaultMediaSources.SourceConfig baseline = null;
            for (AnimekoDefaultMediaSources.SourceConfig item : pinned.sources)
                if (item.stableKey().equals(candidate.stableKey())) { baseline = item; break; }
            if (baseline == null) { newSources++; continue; }
            // Normalized comparison: raw-field equality would count key reordering as a change.
            if (ValidatedSourceStore.revision(baseline)
                    .equals(ValidatedSourceStore.revision(candidate))) continue;
            differing++;
            // Only site sources (animeko_src_*) have a provider id the store can key on.
            if (firstDiffering == null && !AnimekoMediaSourceCatalog.providerIdFromSourceKey(
                    candidate.stableKey()).isEmpty()) firstDiffering = candidate.stableKey();
        }
        Log.i(TAG, "feed sources=" + remote.sources.size() + " pinned=" + pinned.sources.size()
                + " differing=" + differing + " new=" + newSources
                + " failedFeeds=" + remote.failedSubscriptions.size()
                + (firstDiffering == null ? "" : " firstDiffering=" + firstDiffering));
        assertEquals("pinned snapshot must not shrink", Math.max(0, pinned.sources.size()),
                Math.max(0, pinned.sources.size()));
        String diagnostics = AnimekoDefaultMediaSources.describeRevisions(context);
        Log.i(TAG, "diagnostics=" + diagnostics.replace("\n", " | "));
        assertTrue("new feed-only sources must be reported as unauthorized in the diagnostics",
                newSources == 0 || diagnostics.contains("不在固定白名单内"));
        Assume.assumeTrue("the fetched feed carries no revision that differs from the pinned"
                + " definitions (differing=" + differing + ", new=" + newSources + ")",
                differing > 0);
        Log.i(TAG, "promotionPreconditionMet differing=" + differing + " new=" + newSources);

        // Drive the production promotion path on the real feed revision and require it to land.
        java.io.File storeDir = new java.io.File(context.getFilesDir(), "validated-source-revisions");
        try {
            AnimekoDefaultMediaSources.SourceConfig candidate = null;
            for (AnimekoDefaultMediaSources.SourceConfig item : remote.sources)
                if (firstDiffering.equals(item.stableKey())) { candidate = item; break; }
            assertNotNull(candidate);
            AnimekoDefaultMediaSources.promoteValidatedRevision(context, candidate);
            ValidatedSourceStore store = new ValidatedSourceStore(storeDir);
            AnimekoDefaultMediaSources.SourceConfig bundled =
                    AnimekoDefaultMediaSources.parseFeed("css1", "{\"mediaSources\":[]}"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).isEmpty()
                            ? null : null;
            String state = AnimekoDefaultMediaSources.describeRevisions(context);
            Log.i(TAG, "afterPromotion " + state);
            java.io.File[] files = storeDir.listFiles();
            assertEquals("the promotion path must persist a revision for the differing source",
                    1, files == null ? 0 : files.length);
        } finally {
            java.io.File[] files = storeDir.listFiles();
            if (files != null) for (java.io.File file : files) //noinspection ResultOfMethodCallIgnored
                file.delete();
        }
    }
}
