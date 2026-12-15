package io.github.luckylca.bilienhance.data.catalog;

import android.os.CancellationSignal;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;

/** A partial list cannot establish that an episode or its identity is unique. */
final class CatalogEpisodePages {
    private CatalogEpisodePages() { }

    static List<CatalogModels.Episode> readComplete(CatalogSource source, CatalogIdentity subject,
            CancellationSignal signal) throws IOException, JSONException {
        ArrayList<CatalogModels.Episode> episodes = new ArrayList<>();
        int offset = 0;
        for (int page = 0; page < 10; page++) {
            CatalogModels.Page<CatalogModels.Episode> result = source.episodes(subject, offset, signal);
            episodes.addAll(result.items);
            if (!result.hasMore) return episodes;
            offset = result.nextOffset();
        }
        return null;
    }
}
