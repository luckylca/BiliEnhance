package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.os.Binder;
import io.github.luckylca.bilienhance.data.media.AuthorizedMediaProxy;
import org.junit.Test;

public final class PendingPlaybackLeasesDeviceTest {
    @Test public void previewIdentityRequiresClaimAndOwningClient() throws Exception {
        Binder owner = new Binder();
        Binder other = new Binder();
        String route = "http://127.0.0.1/fixture-identity";
        CatalogIdentity subjectId = CatalogIdentity.fromSource("testmedia", "subject", "subject-1");
        CatalogModels.Subject subject = new CatalogModels.Subject(subjectId, "Example", "", "",
                "", "2023-01-01", "TV", 2, 12, 0);
        CatalogModels.Episode episode = new CatalogModels.Episode(
                CatalogIdentity.fromSource("testmedia", "episode", "episode-1"), subjectId,
                0, 1, "Episode 1", "", "", "", "", 0);
        PendingPlaybackLeases.register(route, owner, subject, episode);
        assertNull(PendingPlaybackLeases.identity(route, owner));
        assertTrue(PendingPlaybackLeases.claim(route, owner));
        assertNull(PendingPlaybackLeases.identity(route, other));
        PendingPlaybackLeases.PreviewIdentity result = PendingPlaybackLeases.identity(route, owner);
        assertNotNull(result);
        assertSame(subject, result.subject);
        assertSame(episode, result.episode);
        PendingPlaybackLeases.release(route);
        assertNull(PendingPlaybackLeases.identity(route, owner));
    }

    @Test public void releasingClaimedLeaseAlsoReleasesItsProxyRoute() throws Exception {
        String route = AuthorizedMediaProxy.createLicensedTestHlsRoute(
                CatalogIdentity.fromSource("testmedia", "subject", "big-buck-bunny-cc-by"),
                CatalogIdentity.fromSource("testmedia", "episode", "big-buck-bunny-30s-hls"));
        Binder owner = new Binder();
        PendingPlaybackLeases.register(route, owner);
        assertTrue(PendingPlaybackLeases.claim(route, owner));
        assertTrue(PendingPlaybackLeases.release(route));
        assertFalse(AuthorizedMediaProxy.releaseRoute(route));
        assertFalse(PendingPlaybackLeases.isTracked(route));
    }

    @Test public void onlyOwningClientCanClaimAndUnclaimedLeaseExpires() throws Exception {
        Binder owner = new Binder();
        Binder other = new Binder();
        String claimed = "http://127.0.0.1/fixture-claimed";
        String abandoned = "http://127.0.0.1/fixture-abandoned";
        PendingPlaybackLeases.register(claimed, owner);
        assertTrue(PendingPlaybackLeases.isTracked(claimed));
        assertFalse(PendingPlaybackLeases.claim(claimed, other));
        assertTrue(PendingPlaybackLeases.claim(claimed, owner));
        PendingPlaybackLeases.release(claimed);
        assertFalse(PendingPlaybackLeases.isTracked(claimed));
        PendingPlaybackLeases.register(abandoned, owner);
        assertTrue(PendingPlaybackLeases.isTracked(abandoned));
        Thread.sleep(11000);
        assertFalse(PendingPlaybackLeases.isTracked(abandoned));
    }
}
