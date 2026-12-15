package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.content.SharedPreferences;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;

/** Local playback history in the catalog process. */
public final class CatalogWatchProgress {
    private final SharedPreferences preferences;

    public CatalogWatchProgress(Context context) {
        preferences = context.getSharedPreferences("catalog_watch_progress", Context.MODE_PRIVATE);
    }

    public String lastEpisode(CatalogIdentity subject) {
        return preferences.getString(subject.key, "");
    }

    public long position(CatalogIdentity subject, CatalogIdentity episode) {
        return preferences.getLong(positionKey(subject, episode), 0L);
    }

    public void save(CatalogIdentity subject, CatalogIdentity episode, long position) {
        preferences.edit().putString(subject.key, episode.remoteKey)
                .putLong(positionKey(subject, episode), position).apply();
    }

    private static String positionKey(CatalogIdentity subject, CatalogIdentity episode) {
        return subject.key + "/" + episode.key;
    }
}
