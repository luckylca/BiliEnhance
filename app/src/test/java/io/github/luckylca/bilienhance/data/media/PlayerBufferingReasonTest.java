package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class PlayerBufferingReasonTest {
    @Test public void mapsInstalledIjkNetworkAndPlaybackReasons() {
        assertEquals("seek", PlayerBufferingReason.label(1));
        assertEquals("tcp_read_timeout", PlayerBufferingReason.label(7));
        assertEquals("tcp_speed_low", PlayerBufferingReason.label(8));
        assertEquals("network_error", PlayerBufferingReason.label(10));
        assertEquals("video_decoder_error", PlayerBufferingReason.label(11));
        assertEquals("dns_fail", PlayerBufferingReason.label(16));
        assertEquals("file_unreachable", PlayerBufferingReason.label(17));
    }

    @Test public void unknownFutureReasonFailsClosed() {
        assertEquals("unrecognized", PlayerBufferingReason.label(-1));
        assertEquals("unrecognized", PlayerBufferingReason.label(999));
    }
}
