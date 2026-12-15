package io.github.luckylca.bilienhance;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.XposedBridge;

/**
 * Ref-counted bindings that keep the isolated {@code :catalog} process alive while the Bilibili
 * process still needs something from it: a third-party cover or avatar over the loopback image
 * server, or the media proxy for a route that is about to play.
 *
 * <p>Kept out of {@link NativeCatalogPlaybackBridge} so the lifetime rules can be read on their
 * own. Every acquire is keyed and idempotent, and every release is matched to its acquire.
 */
final class CatalogProxyLeaseRegistry {

    private static final String TAG = "BiliCacheFix";
    private static final Map<String, Lease> LEASES = new ConcurrentHashMap<>();
    private static volatile Context applicationContext;

    private CatalogProxyLeaseRegistry() {}

    static void setApplicationContext(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        applicationContext = app == null ? context : app;
    }

    /** Hold {@code :catalog} alive for the lifetime of one media route. */
    static void acquire(String routeToken) {
        Context context = applicationContext;
        if (context == null || routeToken == null || LEASES.containsKey(routeToken)) return;
        Lease lease = new Lease(context);
        Lease previous = LEASES.putIfAbsent(routeToken, lease);
        if (previous != null) return;
        synchronized (lease) {
            if (LEASES.get(routeToken) != lease) return;
            try {
                Intent intent = new Intent().setComponent(new ComponentName(
                        "io.github.luckylca.bilienhance",
                        "io.github.luckylca.bilienhance.CatalogProxyLeaseService"));
                lease.bound = context.bindService(intent, lease.connection,
                        Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
                if (!lease.bound) {
                    LEASES.remove(routeToken, lease);
                    XposedBridge.log(TAG + ": catalogProxyLeaseBindFailed");
                } else {
                    XposedBridge.log(TAG + ": catalogProxyLeaseRequested");
                }
            } catch (Throwable t) {
                LEASES.remove(routeToken, lease);
                XposedBridge.log(TAG + ": catalogProxyLeaseBindError type="
                        + t.getClass().getSimpleName());
            }
        }
    }

    static void release(String routeToken) {
        if (routeToken == null) return;
        Lease lease = LEASES.remove(routeToken);
        if (lease == null) return;
        synchronized (lease) {
            if (!lease.bound) return;
            lease.bound = false;
            try {
                lease.context.unbindService(lease.connection);
                XposedBridge.log(TAG + ": catalogProxyLeaseReleased");
            } catch (IllegalArgumentException ignored) {
                // A dead process may already have invalidated the connection.
            }
        }
    }

    /** Hold {@code :catalog} alive while native CommentV3 rows load loopback avatars. */
    static void acquireCommentAvatar(String routeToken) {
        if (routeToken != null) acquire("comment-avatar:" + routeToken);
    }

    static void releaseCommentAvatar(String routeToken) {
        if (routeToken != null) release("comment-avatar:" + routeToken);
    }

    /** Hold {@code :catalog} alive while a loopback cover image is being fetched. */
    static void acquireImage(Context context, String key) {
        if (context != null) NativeCatalogPlaybackBridge.setApplicationContext(context);
        if (key != null && !key.isEmpty()) acquire("catalog-image:" + key);
    }

    static void releaseImage(String key) {
        if (key != null && !key.isEmpty()) release("catalog-image:" + key);
    }

    private static final class Lease {
        final Context context;
        volatile boolean bound;
        final ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                XposedBridge.log(TAG + ": catalogProxyLeaseConnected");
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                XposedBridge.log(TAG + ": catalogProxyLeaseDisconnected");
            }

            @Override public void onBindingDied(ComponentName name) {
                XposedBridge.log(TAG + ": catalogProxyLeaseBindingDied");
            }

            @Override public void onNullBinding(ComponentName name) {
                XposedBridge.log(TAG + ": catalogProxyLeaseNullBinding");
            }
        };

        Lease(Context context) { this.context = context; }
    }
}
