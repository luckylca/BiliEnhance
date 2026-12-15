package io.github.luckylca.bilienhance.data.catalog;

import android.os.IBinder;
import android.os.RemoteException;
import io.github.luckylca.bilienhance.data.media.AuthorizedMediaProxy;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Binds a staged preview route to the module process that requested it. */
final class PendingPlaybackLeases {
    private static final Map<String, Lease> LEASES = new HashMap<>();
    private static final java.util.concurrent.ScheduledExecutorService CLEANER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "bcf-pending-route-cleaner");
                thread.setDaemon(true);
                return thread;
            });
    private PendingPlaybackLeases() {}

    static void register(String route, IBinder client) throws IOException {
        register(route, client, null, null);
    }

    static synchronized void register(String route, IBinder client, CatalogModels.Subject subject,
            CatalogModels.Episode episode) throws IOException {
        if (route == null || route.isEmpty() || client == null || !client.isBinderAlive())
            throw new IOException("pending_preview_lease_missing");
        if (LEASES.size() >= 8 || LEASES.containsKey(route))
            throw new IOException("pending_preview_limit");
        Lease lease = new Lease(route, client, subject, episode);
        LEASES.put(route, lease);
        try {
            client.linkToDeath(lease, 0);
            CLEANER.schedule(() -> expireUnclaimed(route, lease), 10,
                    java.util.concurrent.TimeUnit.SECONDS);
            android.util.Log.i("BCFPendingLease", "previewRegistered");
        } catch (RemoteException gone) {
            LEASES.remove(route);
            throw new IOException("pending_preview_client_gone", gone);
        }
    }

    static synchronized boolean claim(String route, IBinder client) {
        Lease lease = LEASES.get(route);
        if (lease == null || !lease.client.equals(client) || !client.isBinderAlive()) return false;
        lease.claimed = true;
        android.util.Log.i("BCFPendingLease", "previewClaimed");
        return true;
    }

    static synchronized PreviewIdentity identity(String route, IBinder client) {
        Lease lease = LEASES.get(route);
        if (lease == null || !lease.claimed || client == null || !lease.client.equals(client)
                || !client.isBinderAlive() || lease.subject == null || lease.episode == null) return null;
        return new PreviewIdentity(lease.subject, lease.episode);
    }

    static final class PreviewIdentity {
        final CatalogModels.Subject subject;
        final CatalogModels.Episode episode;
        PreviewIdentity(CatalogModels.Subject subject, CatalogModels.Episode episode) {
            this.subject = subject;
            this.episode = episode;
        }
    }

    private static void expireUnclaimed(String route, Lease expected) {
        synchronized (PendingPlaybackLeases.class) {
            if (LEASES.get(route) != expected || expected.claimed) return;
            LEASES.remove(route);
        }
        try { expected.client.unlinkToDeath(expected, 0); }
        catch (java.util.NoSuchElementException ignored) { }
        boolean released = AuthorizedMediaProxy.releaseRoute(route);
        android.util.Log.i("BCFPendingLease", "previewExpired released=" + released);
    }

    static synchronized boolean isTracked(String route) { return LEASES.containsKey(route); }

    static boolean release(String route) {
        Lease lease;
        synchronized (PendingPlaybackLeases.class) { lease = LEASES.remove(route); }
        if (lease != null) {
            try { lease.client.unlinkToDeath(lease, 0); }
            catch (java.util.NoSuchElementException ignored) { }
        }
        boolean released = AuthorizedMediaProxy.releaseRoute(route);
        if (lease != null) android.util.Log.i("BCFPendingLease", "previewReleased released=" + released);
        return released;
    }

    private static final class Lease implements IBinder.DeathRecipient {
        final String route;
        final IBinder client;
        final CatalogModels.Subject subject;
        final CatalogModels.Episode episode;
        boolean claimed;
        Lease(String route, IBinder client, CatalogModels.Subject subject,
                CatalogModels.Episode episode) {
            this.route = route;
            this.client = client;
            this.subject = subject;
            this.episode = episode;
        }
        @Override public void binderDied() { release(route); }
    }
}
