package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Walks the standalone engine's chain against the real providers on the device: site search,
 * detail, episode list, standard-identity match, and the danmaku rows that identity yields.
 *
 * <p>This exists because the lab activity cannot currently be driven by injected input on
 * the test device (taps and DPAD produce no change and the page's input never reaches the
 * buttons). Calling the same client the buttons call keeps the chain measurable while that is
 * unresolved, and the steps are asserted one by one so a failure names the hop that broke.
 * It is a data-chain result, not a playback result: no player is started and no frame is observed.
 */
public final class LabEngineChainDeviceTest {
    private static final String TAG = "BCFLabChain";
    private static final String KEYWORD = "葬送的芙莉莲";

    @Test public void siteSearchDetailEpisodesIdentityAndDanmakuAreReachable() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

        CatalogModels.Page<CatalogModels.Subject> subjects = CatalogProviderClient.search(
                context, AnimekoMediaSourceCatalog.SEARCH_PROVIDER, KEYWORD, 0, null);
        assertNotNull(subjects.items);
        assertTrue("site search returned no rows", subjects.items.size() > 0);
        CatalogModels.Subject site = null;
        for (CatalogModels.Subject item : subjects.items)
            if (AnimekoMediaSourceCatalog.isSourceProvider(item.identity.provider)) {
                site = item;
                break;
            }
        assertNotNull("no site-provider row in the search page", site);
        Log.i(TAG, "search rows=" + subjects.items.size() + " first=" + site.title
                + " provider=" + site.identity.provider + " key=" + site.identity.remoteKey);

        CatalogModels.Subject detail = CatalogProviderClient.detail(context, site.identity,
                KEYWORD, null);
        assertTrue("detail returned an empty title", detail.title != null
                && !detail.title.isEmpty());
        assertEquals("detail must keep the source identity", site.identity.provider,
                detail.identity.provider);
        Log.i(TAG, "detail title=" + detail.title + " cover=" + (!detail.coverUrl.isEmpty())
                + " summary=" + detail.summary.length());

        CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                context, detail.identity, 0, KEYWORD, null);
        assertTrue("episode list is empty", episodes.items.size() > 0);
        CatalogModels.Episode first = episodes.items.get(0);
        Log.i(TAG, "episodes count=" + episodes.items.size() + " first=" + first.title
                + " key=" + first.identity.remoteKey);

        CatalogProviderClient.CanonicalEpisodeMatch match =
                CatalogProviderClient.matchCanonicalEpisode(context, detail.identity,
                        first.identity, KEYWORD, null);
        Log.i(TAG, "canonical status=" + match.status
                + (match.episode == null ? "" : " standardSubject=" + match.subject.remoteId
                + " standardEpisode=" + match.episode.remoteId
                + " matchSource=" + match.matchSource));
        assertEquals("the site episode did not reach a standard identity", "matched",
                match.status);

        List<ThirdPartyDanmaku> rows = CatalogProviderClient.fetchAnimekoDanmaku(
                context, match.episode, null);
        assertTrue("the standard episode produced no danmaku rows", rows.size() > 0);
        List<String> samples = new ArrayList<>();
        for (int i = 0; i < Math.min(3, rows.size()); i++) {
            ThirdPartyDanmaku row = rows.get(i);
            samples.add(row.playTimeMillis + "ms " + row.text);
        }
        long last = rows.get(rows.size() - 1).playTimeMillis;
        assertTrue("danmaku rows are not ordered by playback time",
                rows.size() < 2 || last >= rows.get(0).playTimeMillis);
        Log.i(TAG, "danmaku rows=" + rows.size() + " orderedLastMs=" + last
                + " samples=" + samples);
    }
}
