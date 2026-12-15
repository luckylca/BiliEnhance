package io.github.luckylca.bilienhance.data.media;
import org.junit.Test;
import static org.junit.Assert.*;
public final class NativePlaybackMetadataPolicyTest {
    @Test public void unknownMp4LengthIsOnlyAcceptedByMedia3() {
        assertTrue(NativePlaybackMetadataPolicy.accepts("mp4", 1000, 0, true));
        assertFalse(NativePlaybackMetadataPolicy.accepts("mp4", 1000, 0, false));
        assertTrue(NativePlaybackMetadataPolicy.accepts("mp4", 1000, 1024, false));
    }
    @Test public void replacingKernelDoesNotAuthorizeBadMetadata() {
        assertFalse(NativePlaybackMetadataPolicy.accepts("mp4", 0, 100, true));
        assertFalse(NativePlaybackMetadataPolicy.accepts("mp4", 100, -1, true));
        assertFalse(NativePlaybackMetadataPolicy.accepts("html", 100, 100, true));
        assertTrue(NativePlaybackMetadataPolicy.accepts("m3u8", 1000, 0, false));
    }
}
