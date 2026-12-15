package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.luckylca.bilienhance.data.media.AuthorizedMediaProxy;

import org.junit.Test;

public final class CandidateRoutePoolDeviceTest {
    @Test public void abandonedRoutesAreRemovedAndSelectedRouteRemains() throws Exception {
        CatalogIdentity subject = CatalogIdentity.fromSource(
                "testmedia", "subject", "big-buck-bunny-cc-by");
        CatalogIdentity episode = CatalogIdentity.fromSource(
                "testmedia", "episode", "big-buck-bunny-30s-hls");
        String unused = AuthorizedMediaProxy.createLicensedTestHlsRoute(subject, episode);
        String selected = AuthorizedMediaProxy.createLicensedTestHlsRoute(subject, episode);
        CandidateRoutePool routes = new CandidateRoutePool(AuthorizedMediaProxy::releaseRoute);
        assertTrue(routes.register(unused));
        assertTrue(routes.register(selected));
        routes.close(selected);
        assertFalse("discarded route remained registered", AuthorizedMediaProxy.releaseRoute(unused));
        assertTrue("selected route was released too early", AuthorizedMediaProxy.releaseRoute(selected));
        String late = AuthorizedMediaProxy.createLicensedTestHlsRoute(subject, episode);
        assertFalse("closed discovery accepted a late route", routes.register(late));
        assertTrue("caller must release an unregistered late route", AuthorizedMediaProxy.releaseRoute(late));
    }
}
