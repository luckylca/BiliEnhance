package io.github.luckylca.bilienhance.data.media;

import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import java.io.IOException;
import java.net.SocketException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public final class SourceRequestPolicyDeviceTest {
    @Test public void oneTransientNetworkFailureIsRetriedButNotUnboundedly() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        assertEquals("resource", SourceRequestPolicy.call(null, () -> {
            if (calls.incrementAndGet() == 1) throw new SocketException("fixture disconnect");
            return "resource";
        }));
        assertEquals(2, calls.get());
        calls.set(0);
        try { SourceRequestPolicy.call(null, () -> { calls.incrementAndGet(); throw new SocketException("down"); }); fail(); }
        catch (SocketException expected) { assertEquals(2, calls.get()); }
    }

    @Test public void configurationFailureDoesNotSpendANetworkRetry() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try { SourceRequestPolicy.call(null, () -> { calls.incrementAndGet(); throw new IOException("invalid configuration"); }); fail(); }
        catch (IOException expected) { assertEquals(1, calls.get()); }
    }

    @Test public void cancelledSelectionCannotRetryItsNetworkRequest() throws Exception {
        CancellationSignal signal = new CancellationSignal();
        AtomicInteger calls = new AtomicInteger();
        try { SourceRequestPolicy.call(signal, () -> { calls.incrementAndGet(); signal.cancel(); throw new SocketException("cancel"); }); fail(); }
        catch (OperationCanceledException expected) { assertEquals(1, calls.get()); }
    }
}
