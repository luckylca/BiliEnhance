package io.github.luckylca.bilienhance;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;

import org.junit.Test;

public final class NativeCatalogTestMediaPolicyTest {
    private static final CatalogIdentity SUBJECT = CatalogIdentity.fromSource(
            "testmedia", "subject", "big-buck-bunny-cc-by");
    private static final CatalogIdentity EPISODE = CatalogIdentity.fromSource(
            "testmedia", "episode", "big-buck-bunny-30s-hls");

    @Test public void allowsOnlyExactLicensedLocalHlsFixture() {
        assertTrue(NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsFixture(SUBJECT,
                EPISODE, NativeCatalogTestMediaPolicy.BIG_BUCK_BUNNY_HLS_URL, 30_000L));
    }

    @Test public void rejectsOtherSourcesEpisodesUrlsAndDurations() {
        assertFalse(NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsFixture(
                CatalogIdentity.fromSource("animeko", "subject", SUBJECT.remoteKey),
                EPISODE, NativeCatalogTestMediaPolicy.BIG_BUCK_BUNNY_HLS_URL, 30_000L));
        assertFalse(NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsFixture(SUBJECT,
                CatalogIdentity.fromSource("testmedia", "episode", "other"),
                NativeCatalogTestMediaPolicy.BIG_BUCK_BUNNY_HLS_URL, 30_000L));
        assertFalse(NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsFixture(SUBJECT,
                EPISODE, "http://127.0.0.1:18766/loop/bbb30.m3u8", 30_000L));
        assertFalse(NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsFixture(SUBJECT,
                EPISODE, NativeCatalogTestMediaPolicy.BIG_BUCK_BUNNY_HLS_URL, 31_000L));
    }

    @Test public void acceptsOnlyExactLicensedFixtureProxyRoute() {
        String route = "http://127.0.0.1:43210/0123456789abcdef0123456789abcdef/index.m3u8";
        assertTrue(NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsProxyFixture(
                SUBJECT, EPISODE, route, 30_000L));
        assertFalse(NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsProxyFixture(
                SUBJECT, EPISODE,
                "http://127.0.0.1:43210/0123456789abcdef0123456789abcdef/media.mp4",
                30_000L));
        assertFalse(NativeCatalogTestMediaPolicy.isAuthorizedLocalHlsProxyFixture(
                SUBJECT, EPISODE, route, 29_000L));
    }
}
