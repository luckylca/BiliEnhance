package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.*;

import android.os.Bundle;
import android.os.CancellationSignal;
import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;
import org.junit.Test;
import java.util.ArrayList;

/** Synthetic provider-page fixture; this does not represent an upstream result. */
public final class DanmakuWindowPagingDeviceTest {
    @Test public void pagesAreBoundedCompleteAndEpisodeScoped() throws Exception {
        String token = "0123456789abcdef0123456789abcdef";
        CatalogIdentity episode = CatalogIdentity.fromSource("animeko", "episode", "123");
        ArrayList<ThirdPartyDanmaku> rows = new ArrayList<>();
        for (int i = 0; i < 375; i++) rows.add(new ThirdPartyDanmaku("id-" + i, "", i,
                0xffffff, "fixture-" + i, ThirdPartyDanmaku.Location.NORMAL));
        CatalogProvider.DanmakuWindowSnapshot snapshot = new CatalogProvider.DanmakuWindowSnapshot(
                episode, 0, -1, rows, 2, true);
        synchronized (CatalogProvider.DANMAKU_WINDOWS) { CatalogProvider.DANMAKU_WINDOWS.put(token, snapshot); }
        try {
            CatalogProvider provider = new CatalogProvider();
            int offset = 0, seen = 0, pages = 0;
            do {
                Bundle args = arguments(token, "123", offset);
                Bundle result = provider.fetchDanmakuWindow(args, new CancellationSignal());
                assertTrue(result.getBoolean(CatalogProvider.KEY_OK));
                assertEquals(token, result.getString("snapshot_token"));
                assertEquals(375, result.getInt("total_items"));
                assertEquals(2, result.getInt("filtered_count"));
                assertTrue(result.getBoolean("may_be_truncated"));
                ArrayList<Bundle> page = result.getParcelableArrayList("danmaku");
                assertNotNull(page);
                assertTrue(page.size() <= 150);
                for (Bundle row : page) assertEquals("id-" + seen++, row.getString("source_id"));
                offset = result.getInt("next_offset");
                pages++;
            } while (offset >= 0);
            assertEquals(375, seen);
            assertEquals(3, pages);
            Bundle wrongEpisode = provider.fetchDanmakuWindow(arguments(token, "124", 0),
                    new CancellationSignal());
            assertFalse(wrongEpisode.getBoolean(CatalogProvider.KEY_OK));
        } finally {
            synchronized (CatalogProvider.DANMAKU_WINDOWS) { CatalogProvider.DANMAKU_WINDOWS.remove(token); }
        }
    }

    private static Bundle arguments(String token, String episode, int offset) {
        Bundle args = new Bundle();
        args.putString("provider", "animeko");
        args.putString("kind", "episode");
        args.putString("remote_key", episode);
        args.putString("snapshot_token", token);
        args.putLong("from_ms", 0);
        args.putLong("to_ms", -1);
        args.putInt("offset", offset);
        return args;
    }
}
