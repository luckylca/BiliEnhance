package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;
import static org.junit.Assert.*;

public final class MediaTransferRateTest {
    @Test public void noBytesDoesNotInventBandwidth() {
        MediaTransferRate rate = new MediaTransferRate();
        assertEquals(0, rate.bytesPerSecond(100));
        rate.record(100, 0); rate.record(100, -1);
        assertEquals(0, rate.bytesPerSecond(100));
    }
    @Test public void partialSecondDoesNotInflateToInfiniteRate() {
        MediaTransferRate rate = new MediaTransferRate(); rate.record(500, 1000);
        assertEquals(1000, rate.bytesPerSecond(500));
        assertEquals(1000, rate.bytesPerSecond(1000));
    }
    @Test public void concurrentTransfersAccumulateAndIdleExpires() {
        MediaTransferRate rate = new MediaTransferRate();
        rate.record(0, 1000); rate.record(0, 1000); rate.record(1000, 2000);
        assertEquals(2000, rate.bytesPerSecond(2000));
        assertEquals(0, rate.bytesPerSecond(5000));
    }
    @Test public void reusedBucketDoesNotCountOldTransfer() {
        MediaTransferRate rate = new MediaTransferRate();
        rate.record(0, 1000); rate.record(4000, 4000);
        assertEquals(1000, rate.bytesPerSecond(4000));
    }
    @Test public void futureSampleIsNotShownOnAnOlderClock() {
        MediaTransferRate rate = new MediaTransferRate(); rate.record(4000, 4000);
        assertEquals(0, rate.bytesPerSecond(3000));
    }
}
