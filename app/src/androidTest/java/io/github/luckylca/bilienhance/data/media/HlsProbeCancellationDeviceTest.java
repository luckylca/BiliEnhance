package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/** Controlled stalled origin: releasing a route must stop its in-flight playlist probe. */
public final class HlsProbeCancellationDeviceTest {
    @Test public void releasingRouteCancelsStalledPlaylistProbe() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(3);
        CountDownLatch connected = new CountDownLatch(1);
        CountDownLatch finishOrigin = new CountDownLatch(1);
        try (ServerSocket origin = new ServerSocket()) {
            origin.setReuseAddress(true);
            origin.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 18765));
            Future<?> server = workers.submit(() -> {
                try (Socket ignored = origin.accept()) {
                    connected.countDown();
                    finishOrigin.await(15, TimeUnit.SECONDS);
                } catch (Exception failure) { throw new RuntimeException(failure); }
            });
            String route = AuthorizedMediaProxy.createLicensedTestHlsRoute(
                    CatalogIdentity.fromSource("testmedia", "subject", "big-buck-bunny-cc-by"),
                    CatalogIdentity.fromSource("testmedia", "episode", "big-buck-bunny-30s-hls"));
            try {
                Future<AuthorizedMediaProxy.HlsPlayability> probe = workers.submit(
                        () -> AuthorizedMediaProxy.probeHlsPlayability(route));
                assertTrue("probe never reached the controlled origin", connected.await(5, TimeUnit.SECONDS));
                Future<Boolean> release = workers.submit(() -> AuthorizedMediaProxy.releaseRoute(route));
                assertTrue("route release did not complete", release.get(5, TimeUnit.SECONDS));
                assertFalse("cancelled probe cannot succeed", probe.get(5, TimeUnit.SECONDS).playlistValid);
            } finally {
                finishOrigin.countDown();
                AuthorizedMediaProxy.releaseRoute(route);
                server.get(5, TimeUnit.SECONDS);
            }
        } finally {
            workers.shutdownNow();
        }
    }
}
