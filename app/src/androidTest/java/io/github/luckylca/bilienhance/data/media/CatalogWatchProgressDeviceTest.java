package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import org.junit.Test;
import java.util.UUID;
import static org.junit.Assert.*;

public final class CatalogWatchProgressDeviceTest {
    @Test public void nativeAndModuleReadersSharePerEpisodeProgressWithoutMergingSubjects() {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String fixture = "native_progress_fixture_" + UUID.randomUUID();
        Context scoped = new ContextWrapper(target) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return target.getSharedPreferences(fixture, mode);
            }
        };
        CatalogIdentity first = CatalogIdentity.fromSource("animeko", "subject", "900000001");
        CatalogIdentity other = CatalogIdentity.fromSource("animeko", "subject", "900000002");
        CatalogIdentity episode = CatalogIdentity.fromSource("animeko", "episode", "900000003");
        try {
            CatalogWatchProgress module = new CatalogWatchProgress(scoped);
            module.save(first, episode, 123_456L);
            CatalogWatchProgress nativePlayer = new CatalogWatchProgress(scoped);
            assertEquals(123_456L, nativePlayer.position(first, episode));
            assertEquals(0L, nativePlayer.position(other, episode));
            nativePlayer.save(first, episode, 135_000L);
            assertEquals(135_000L, module.position(first, episode));
            assertEquals(episode.remoteKey, module.lastEpisode(first));
            nativePlayer.save(first, episode, 0L);
            assertEquals(0L, module.position(first, episode));
        } finally { target.deleteSharedPreferences(fixture); }
    }
}
