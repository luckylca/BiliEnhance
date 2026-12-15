package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Real source, isolated provider IPC, and exact source episode identity. */
public final class SourceEpisodeChannelsDeviceTest {
    @Test public void wedmEpisodeListsDistinctSameEpisodeLines() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String query = "葬送的芙莉莲";
        CatalogModels.Page<CatalogModels.Subject> search = CatalogProviderClient.search(
                context, "animeko_src_wedm", query, 0, null);
        CatalogModels.Subject subject = null;
        for (CatalogModels.Subject row : search.items) {
            if (query.equals(row.title)) {
                assertTrue("ambiguous source title", subject == null);
                subject = row;
            }
        }
        assertNotNull("exact source subject unavailable", subject);
        CatalogModels.Page<CatalogModels.Episode> episodes = CatalogProviderClient.episodes(
                context, subject.identity, 0, query, null);
        CatalogModels.Episode selected = null;
        for (CatalogModels.Episode episode : episodes.items)
            if (episode.type == 0 && Math.abs(episode.sort - 1) < 0.0001) selected = episode;
        assertNotNull("source episode 1 unavailable", selected);
        List<CatalogProviderClient.EpisodeChannel> channels = CatalogProviderClient
                .sourceEpisodeChannels(context, subject.identity, selected.identity, query, null);
        Set<String> ids = new HashSet<>();
        for (CatalogProviderClient.EpisodeChannel channel : channels) {
            assertEquals(selected.identity.provider, channel.episode.provider);
            assertTrue(ids.add(channel.episode.remoteKey));
        }
        Log.i("BiliCacheFix/ChannelTest", "sameEpisodeChannels=" + channels.size());
        assertTrue("expected at least two real lines for this fixture", channels.size() >= 2);
    }
}
