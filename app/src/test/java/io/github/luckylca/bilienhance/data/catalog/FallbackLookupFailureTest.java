package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;

import org.json.JSONException;
import org.junit.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;

public final class FallbackLookupFailureTest {

    @Test public void aTimeoutIsItsOwnBucket() {
        assertEquals("timeout", FallbackLookupFailure.bucketOf(new SocketTimeoutException("x")));
    }

    @Test public void anOrdinaryIoFailureIsSeparatedFromATimeout() {
        assertEquals("io", FallbackLookupFailure.bucketOf(new IOException("closed")));
    }

    @Test public void aParseFailureIsNotReportedAsIo() {
        assertEquals("parse", FallbackLookupFailure.bucketOf(new JSONException("bad")));
    }

    @Test public void ourOwnBugIsNotBlamedOnTheSource() {
        assertEquals("runtime", FallbackLookupFailure.bucketOf(new IllegalStateException("x")));
        assertEquals("unknown", FallbackLookupFailure.bucketOf(null));
    }
}
