package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.content.SharedPreferences;

/** Module-player settings, independent of Bilibili preferences and account state. */
public final class CatalogPlaybackPreferences {
    enum HlsMode { SMART, ALL, OFF }
    private final SharedPreferences store;

    public CatalogPlaybackPreferences(Context context) {
        store = context.getSharedPreferences("catalog_playback_preferences", Context.MODE_PRIVATE);
    }

    HlsMode hlsMode() {
        try { return HlsMode.valueOf(store.getString("hls_mode", "SMART")); }
        catch (IllegalArgumentException invalid) { return HlsMode.SMART; }
    }

    void setHlsMode(HlsMode mode) { store.edit().putString("hls_mode", mode.name()).apply(); }

    boolean filterHls(boolean sourceTagged) {
        return hlsMode() == HlsMode.ALL || (hlsMode() == HlsMode.SMART && sourceTagged);
    }

    float speed() {
        float value = store.getFloat("speed", 1f);
        return Float.isFinite(value) && value >= .25f && value <= 3f ? value : 1f;
    }

    void setSpeed(float speed) { store.edit().putFloat("speed", speed).apply(); }

    public io.github.luckylca.bilienhance.data.catalog.AutomaticSourceSelection.Preference sourcePreference() {
        return new io.github.luckylca.bilienhance.data.catalog.AutomaticSourceSelection.Preference(
                store.getString("source_resolution", ""), store.getString("source_language", ""));
    }

    void setSourcePreference(String resolution, String language) {
        store.edit().putString("source_resolution", resolution).putString("source_language", language).apply();
    }
}
