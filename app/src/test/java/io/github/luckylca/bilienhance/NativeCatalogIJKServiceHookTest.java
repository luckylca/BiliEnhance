package io.github.luckylca.bilienhance;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public final class NativeCatalogIJKServiceHookTest {
    private static final String MP4 = "http://127.0.0.1:18765/"
            + "0123456789abcdef0123456789abcdef/media.mp4";

    @Test public void unwrapsOnlyRandomCatalogRoutesBehindIjkWrappers() {
        assertEquals(MP4, NativeCatalogIJKServiceHook.unwrapLocalCatalogRoute(
                "ijkio:cache:ffio:ijkhttphook:ijkp2p:" + MP4));
        assertEquals(MP4, NativeCatalogIJKServiceHook.unwrapLocalCatalogRoute(
                "ijkhttphook:ijkp2p:" + MP4));
    }

    @Test public void leavesDirectOrNonCatalogUrlsUnchanged() {
        assertNull(NativeCatalogIJKServiceHook.unwrapLocalCatalogRoute(MP4));
        assertNull(NativeCatalogIJKServiceHook.unwrapLocalCatalogRoute(
                "ijkhttphook:https://media.example/video.mp4"));
        assertNull(NativeCatalogIJKServiceHook.unwrapLocalCatalogRoute(
                "ijkhttphook:http://127.0.0.1:18765/loop/bbb30.m3u8"));
        assertNull(NativeCatalogIJKServiceHook.unwrapLocalCatalogRoute(
                "ijkhttphook:http://127.0.0.1:18765/"
                        + "0123456789abcdef0123456789abcdef/other.txt"));
    }
}
