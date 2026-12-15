package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import android.content.Context;
import android.os.Bundle;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.CatalogProviderClient;
import org.junit.Test;

/** An unapproved subscription ID must stop before any source request or media route. */
public final class PendingSourceAuthorizationDeviceTest {
    @Test public void unknownSubscriptionSourceIsRejectedAtConfigurationStage() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Bundle result = CatalogProviderClient.probePendingSource(context,
                "animeko-source:css1:unknown-upstream", "test fixture", "2023", 1, 0, null);
        assertEquals("configuration", result.getString("stage"));
        assertEquals("source_pending_authorization", result.getString("failure_reason"));
        assertFalse(result.getBoolean("media_probe_passed", false));
    }
}
