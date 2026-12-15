package io.github.luckylca.bilienhance.data.catalog;

import org.junit.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class AnimekoCatalogSourceRetryTest {
    @Test public void retriesUnknownHostFailure() {
        assertTrue(AnimekoCatalogSource.isRetryableConnectFailure(
                new UnknownHostException("offline test")));
    }

    @Test public void retriesWrappedConnectionFailure() {
        assertTrue(AnimekoCatalogSource.isRetryableConnectFailure(
                new IOException("connection failed", new ConnectException("offline test"))));
    }

    @Test public void retriesReadTimeoutButNotAnHttpResponse() {
        assertTrue(AnimekoCatalogSource.isRetryableConnectFailure(
                new SocketTimeoutException("read timed out")));
        assertFalse(AnimekoCatalogSource.isRetryableConnectFailure(
                new AnimekoCatalogSource.CatalogHttpException(503)));
    }

    @Test public void retriesWrappedTlsAndPrematureDisconnectFailures() {
        assertTrue(AnimekoCatalogSource.isRetryableConnectFailure(
                new IOException("read", new javax.net.ssl.SSLHandshakeException("fixture reset"))));
        assertTrue(AnimekoCatalogSource.isRetryableConnectFailure(new java.io.EOFException("fixture EOF")));
    }
}
