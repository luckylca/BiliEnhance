package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class AuthorizedMediaProxyRangeTest {
    @Test public void onlyTransientPlaylistNetworkFailuresAreRetried() {
        assertTrue(AuthorizedMediaProxy.isTransientPlaylistFailure(
                new UnknownHostException("dns")));
        assertTrue(AuthorizedMediaProxy.isTransientPlaylistFailure(
                new IOException("wrapped", new ConnectException("connect"))));
        assertTrue(AuthorizedMediaProxy.isTransientPlaylistFailure(
                new SocketTimeoutException("timeout")));
        assertFalse(AuthorizedMediaProxy.isTransientPlaylistFailure(
                new IOException("HLS playlist HTTP status rejected")));
        assertFalse(AuthorizedMediaProxy.isTransientPlaylistFailure(null));
    }

    @Test public void openRangeIsCappedAtFourMiB() throws Exception {
        assertEquals("bytes=0-4194303", AuthorizedMediaProxy.boundedRange("bytes=0-"));
        assertEquals("bytes=4096-4198399",
                AuthorizedMediaProxy.boundedRange("bytes=4096-"));
    }

    @Test public void nativePlayerOpenRangeIsForwardedThroughEndOfFile() throws Exception {
        assertEquals("bytes=0-", AuthorizedMediaProxy.upstreamRange("bytes=0-", true));
        assertEquals("bytes=4096-", AuthorizedMediaProxy.upstreamRange("bytes=4096-", true));
        assertEquals("bytes=0-4194303",
                AuthorizedMediaProxy.upstreamRange("bytes=0-", false));
        assertEquals("bytes=4096-4198399",
                AuthorizedMediaProxy.upstreamRange("bytes=4096-", false));
    }

    @Test public void openEndedHlsMediaRangeIsPreservedWhileFiniteRangesStayBounded()
            throws Exception {
        org.junit.Assert.assertTrue(AuthorizedMediaProxy.shouldPreserveOpenRange(
                "m3u8", "bytes=0-"));
        org.junit.Assert.assertTrue(AuthorizedMediaProxy.shouldPreserveOpenRange(
                "m3u8", "bytes=4096-"));
        org.junit.Assert.assertFalse(AuthorizedMediaProxy.shouldPreserveOpenRange(
                "m3u8", "bytes=0-5000000"));
        org.junit.Assert.assertFalse(AuthorizedMediaProxy.shouldPreserveOpenRange(
                "unknown", "bytes=0-"));
    }

    @Test public void hlsMayUseCompleteResponseWhenOriginIgnoresZeroOpenRange() {
        assertTrue(AuthorizedMediaProxy.mayAcceptIgnoredHlsOpenRange(
                "m3u8", "bytes=0-", 200, "GET"));
        assertFalse(AuthorizedMediaProxy.mayAcceptIgnoredHlsOpenRange(
                "m3u8", "bytes=4096-", 200, "GET"));
        assertFalse(AuthorizedMediaProxy.mayAcceptIgnoredHlsOpenRange(
                "mp4", "bytes=0-", 200, "GET"));
        assertFalse(AuthorizedMediaProxy.mayAcceptIgnoredHlsOpenRange(
                "m3u8", "bytes=0-", 206, "GET"));
        assertFalse(AuthorizedMediaProxy.mayAcceptIgnoredHlsOpenRange(
                "m3u8", "bytes=0-", 200, "HEAD"));
    }

    @Test public void oversizedFiniteRangeIsCappedAndSmallRangeIsPreserved() throws Exception {
        assertEquals("bytes=0-4194303",
                AuthorizedMediaProxy.boundedRange("bytes=0-5000000"));
        assertEquals("bytes=0-1023", AuthorizedMediaProxy.boundedRange("bytes=0-1023"));
    }

    @Test public void invalidRangeFailsClosed() throws Exception {
        try {
            AuthorizedMediaProxy.boundedRange("bytes=-1024");
            fail("Suffix ranges must be rejected");
        } catch (IOException expected) {
            // Expected: the proxy only accepts explicit start offsets.
        }
    }

    @Test public void hlsAssetSuffixIsPreservedOnlyForKnownMediaTypes() {
        assertEquals(".ts", AuthorizedMediaProxy.assetSuffixForUrl(
                "https://media.example/segment-1.ts?signature=redacted"));
        assertEquals(".m3u8", AuthorizedMediaProxy.assetSuffixForUrl(
                "https://media.example/playlist.m3u8?signature=redacted"));
        assertEquals("", AuthorizedMediaProxy.assetSuffixForUrl(
                "https://media.example/opaque-asset.bin"));
    }

    @Test public void randomHlsRouteParsesWithSuffixAndRejectsPathTraversal() {
        AuthorizedMediaProxy.RouteTarget target = AuthorizedMediaProxy.parseRouteTarget(
                "/0123456789abcdef0123456789abcdef/r/17.ts");
        assertEquals(17, target.assetId);
        assertEquals(".ts", target.suffix);
        org.junit.Assert.assertNull(AuthorizedMediaProxy.parseRouteTarget(
                "/0123456789abcdef0123456789abcdef/r/17.ts/extra"));
        org.junit.Assert.assertNull(AuthorizedMediaProxy.parseRouteTarget(
                "/0123456789abcdef0123456789abcdef/r/17?url=other"));
    }
}
