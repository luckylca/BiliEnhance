package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;

/** Real-network probe of a staged definition. Never promotes it to an executable revision. */
public final class UpdatedSourceLiveDeviceTest {
    private static final String TAG = "BCFUpdatedSourceTest";

    @Test public void stagedPreviewUsesMatchingCanonicalEpisode() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.os.IBinder client = new android.os.Binder();
        android.os.Bundle result = io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient
                .previewPendingSource(context, "animeko-source:css1:girigiri-ai-dongman",
                        "葬送的芙莉莲", "2023", 1, 0, client, null);
        String route = result.getString("playback_url", "");
        try {
            assertTrue("media probe failed at " + result.getString("stage"),
                    result.getBoolean("media_probe_passed", false));
            assertTrue("no preview route", !route.isEmpty());
            io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.CanonicalEpisodeMatch match =
                    io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient
                            .matchPendingPreview(context, route, client, null);
            Log.i(TAG, "preview canonical=" + match.status);
            assertEquals("matched", match.status);
            assertEquals(400602, match.subject.remoteId);
            assertEquals(1227087, match.episode.remoteId);
        } finally {
            if (!route.isEmpty())
                io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient.releaseLabRoute(context, route);
        }
    }

    @Test public void girigiriStagedDefinitionSearchesAndResolvesAuthorizedFirstEpisode()
            throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.os.Bundle result = io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient
                .probePendingSource(context, "animeko-source:css1:girigiri-ai-dongman",
                        "葬送的芙莉莲", "2023", 1, 0, null);
        Log.i(TAG, "source=girigiri stage=" + result.getString("stage", "unknown")
                + " category=" + result.getString("failure_category", "none")
                + " reason=" + result.getString("failure_reason", "none")
                + " format=" + result.getString("media_format", "none")
                + " mediaProbe=" + result.getBoolean("media_probe_passed", false));
        assertTrue("staged media probe did not pass: " + result.getString("stage") + "/"
                + result.getString("failure_reason", "unknown"),
                result.getBoolean("media_probe_passed", false));
        // A media probe is not proof that an Android player actually rendered the video.
    }
}
