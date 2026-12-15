package io.github.luckylca.bilienhance;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.util.Log;

/** Keeps the isolated catalog/proxy process bound while the official client plays a route. */
public final class CatalogProxyLeaseService extends Service {
    private static final String TAG = "BiliCacheFixProxyLease";
    private final IBinder binder = new Binder();

    @Override
    public IBinder onBind(Intent intent) {
        // Android dispatches Service.onBind through ActivityThread, so Binder caller identity
        // here is not the original binding app. This Binder intentionally exposes no methods or
        // data; ContentProvider remains the UID-checked data boundary.
        Log.i(TAG, "leaseBound dataApi=false");
        return binder;
    }
}
