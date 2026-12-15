package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.File;

/**
 * Device check for the operator-authorization path: the record is read back, and it does not widen the
 * executable allowlist.
 *
 * <p>It also confirms a record written outside the app (scripts/authorize-source.sh writes the same file
 * through su) is what the module reads, by seeding the same file the script uses and reloading it.
 */
public final class SourceAuthorizationDeviceTest {
    private static final String TAG = "BCFSourceAuth";

    @Test public void anAuthorizationIsReadBackAndNeverBecomesExecutable() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir = context.getFilesDir();
        String key = "animeko_src_device-probe";
        SourceAuthorizationStore store = new SourceAuthorizationStore(dir);
        store.load();
        assertTrue(store.authorize(key, "device test: record only", System.currentTimeMillis()));

        SourceAuthorizationStore reopened = new SourceAuthorizationStore(dir);
        reopened.load();
        assertTrue("the module must read the record back", reopened.isAuthorized(key));
        Log.i(TAG, "authorizationReadBack key=" + key + " size=" + reopened.size()
                + " knownSourceKey=" + MediaPlaybackAuthorization.isKnownSourceKey(key));
        assertFalse("an authorization must not widen the executable allowlist",
                MediaPlaybackAuthorization.isKnownSourceKey(key));
        assertTrue(reopened.revoke(key));
    }
}
