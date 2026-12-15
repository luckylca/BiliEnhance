package io.github.luckylca.bilienhance;

import android.app.Activity;
import android.os.Bundle;

/**
 * Explicit foreground launch for the catalog process when an OEM blocks a cold provider bind.
 * Providers in this process are installed before onCreate. No catalog or account data is passed
 * through this activity; the original read-only IPC request is retried by its owner afterward.
 */
public final class CatalogBootstrapActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String caller = getCallingPackage();
        setResult("tv.danmaku.bili".equals(caller) || getPackageName().equals(caller)
                ? RESULT_OK : RESULT_CANCELED);
        finish();
        overridePendingTransition(0, 0);
    }
}
