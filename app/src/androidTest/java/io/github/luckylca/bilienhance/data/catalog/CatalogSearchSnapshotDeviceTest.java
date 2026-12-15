package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import androidx.test.platform.app.InstrumentationRegistry;

import io.github.luckylca.bilienhance.data.media.AnimekoDefaultMediaSources;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Exercises the production page path with a synthetic, bounded snapshot and no network. */
public final class CatalogSearchSnapshotDeviceTest {
    @Test public void secondPageUsesSameStoredBatch() throws Exception {
        android.content.Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        List<AnimekoDefaultMediaSources.SourceConfig> sources = new ArrayList<>();
        for (AnimekoDefaultMediaSources.SourceConfig source :
                AnimekoDefaultMediaSources.loadPinnedBundled(context).sources) {
            if (!AnimekoMediaSourceCatalog.providerId(source).isEmpty()) sources.add(source);
        }
        String query = "bcf_snapshot_fixture";
        Method keyMethod = AnimekoMediaSourceCatalog.class.getDeclaredMethod(
                "searchSnapshotKey", String.class, List.class);
        keyMethod.setAccessible(true);
        String key = (String) keyMethod.invoke(null, query, sources);
        Field field = AnimekoMediaSourceCatalog.class.getDeclaredField("SEARCH_SNAPSHOTS");
        field.setAccessible(true);
        @SuppressWarnings("unchecked") CatalogSearchSnapshotCache<CatalogModels.Subject> cache =
                (CatalogSearchSnapshotCache<CatalogModels.Subject>) field.get(null);
        ArrayList<CatalogModels.Subject> rows = new ArrayList<>();
        for (int i = 0; i < 150; i++) rows.add(new CatalogModels.Subject(
                CatalogIdentity.fromSource("animeko_src_senzhiwu-dongman", "subject", "fixture-" + i),
                "fixture", "", "", "", "", "", 0, 0, 0));
        cache.put(key, rows, false, android.os.SystemClock.elapsedRealtime());
        rows.clear();
        CatalogModels.Page<CatalogModels.Subject> page = AnimekoMediaSourceCatalog.searchAll(
                context, sources, query, 100, null);
        assertEquals(50, page.items.size());
        assertEquals("fixture-100", page.items.get(0).identity.remoteKey);
        assertEquals("fixture-149", page.items.get(49).identity.remoteKey);
        assertFalse(page.hasMore);
    }
}
