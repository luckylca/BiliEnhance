package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import java.util.UUID;
import static org.junit.Assert.*;

public final class CatalogPlaybackPreferencesDeviceTest {
    @Test public void smartModeAndSpeedSurvivePlayerRecreationWithoutChangingUserPreferences() {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String fixture = "playback_preferences_fixture_" + UUID.randomUUID();
        Context scoped = new ContextWrapper(target) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return target.getSharedPreferences(fixture, mode);
            }
        };
        try {
            CatalogPlaybackPreferences first = new CatalogPlaybackPreferences(scoped);
            assertTrue(first.filterHls(true)); assertFalse(first.filterHls(false));
            first.setHlsMode(CatalogPlaybackPreferences.HlsMode.ALL);
            assertTrue(first.filterHls(false));
            first.setSpeed(1.5f);
            first.setSourcePreference("720P", "CHT");
            CatalogPlaybackPreferences second = new CatalogPlaybackPreferences(scoped);
            assertEquals("720P", second.sourcePreference().resolution);
            assertEquals("CHT", second.sourcePreference().language);
            assertEquals(1.5f, second.speed(), 0);
            assertEquals(CatalogPlaybackPreferences.HlsMode.ALL, second.hlsMode());
            second.setHlsMode(CatalogPlaybackPreferences.HlsMode.OFF);
            assertFalse(second.filterHls(true));
            second.setSpeed(Float.NaN);
            assertEquals(1f, second.speed(), 0);
        } finally { target.deleteSharedPreferences(fixture); }
    }
}
