package io.github.luckylca.bilienhance;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;

/** Exact identity and URL allowlist for the local, CC BY Big Buck Bunny HLS bridge fixture. */
final class NativeCatalogTestMediaPolicy {
    static final String BIG_BUCK_BUNNY_HLS_URL =
            "http://127.0.0.1:18765/loop/bbb30.m3u8";
    private static final String SUBJECT_KEY = "big-buck-bunny-cc-by";
    private static final String EPISODE_KEY = "big-buck-bunny-30s-hls";
    private static final long DURATION_MS = 30_000L;

    private NativeCatalogTestMediaPolicy() {}

    static boolean isAuthorizedLocalHlsFixture(CatalogIdentity subject,
            CatalogIdentity episode, String mediaUrl, long durationMs) {
        return isAuthorizedLocalHlsFixtureIdentity(subject, episode, durationMs)
                && BIG_BUCK_BUNNY_HLS_URL.equals(mediaUrl);
    }

    static boolean isAuthorizedLocalHlsProxyFixture(CatalogIdentity subject,
            CatalogIdentity episode, String mediaUrl, long durationMs) {
        return isAuthorizedLocalHlsFixtureIdentity(subject, episode, durationMs)
                && mediaUrl != null && mediaUrl.matches(
                        "http://127\\.0\\.0\\.1:[0-9]{1,5}/[0-9a-f]{32}/index\\.m3u8");
    }

    static boolean isAuthorizedLocalHlsFixtureIdentity(CatalogIdentity subject,
            CatalogIdentity episode, long durationMs) {
        return isIdentity(subject, "subject", SUBJECT_KEY)
                && isIdentity(episode, "episode", EPISODE_KEY)
                && durationMs == DURATION_MS;
    }

    private static boolean isIdentity(CatalogIdentity identity, String kind, String key) {
        return identity != null && "testmedia".equals(identity.provider)
                && kind.equals(identity.kind) && key.equals(identity.remoteKey);
    }
}
