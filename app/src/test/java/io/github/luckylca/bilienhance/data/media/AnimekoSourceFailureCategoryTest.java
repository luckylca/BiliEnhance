package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.io.IOException;
import java.net.UnknownHostException;
import java.net.SocketTimeoutException;
import javax.net.ssl.SSLHandshakeException;

public final class AnimekoSourceFailureCategoryTest {
    @Test public void classifiesTransportFailuresWithoutReturningHostDetails() {
        assertEquals(AnimekoSourceFailureCategory.DNS,
                AnimekoSourceFailureCategory.classify(new IOException(
                        "redacted wrapper", new UnknownHostException("private-host.example"))));
        assertEquals(AnimekoSourceFailureCategory.TIMEOUT,
                AnimekoSourceFailureCategory.classify(new SocketTimeoutException("slow")));
        assertEquals(AnimekoSourceFailureCategory.TLS,
                AnimekoSourceFailureCategory.classify(new SSLHandshakeException("details")));
    }

    @Test public void classifiesHttpAndSourceConfigFailures() {
        assertEquals(AnimekoSourceFailureCategory.HTTP_RATE_LIMIT,
                AnimekoSourceFailureCategory.classify(
                        new AnimekoWebSelectorAdapter.SourceHttpException(429)));
        assertEquals(AnimekoSourceFailureCategory.HTTP_CLIENT,
                AnimekoSourceFailureCategory.classify(
                        new AnimekoWebSelectorAdapter.SourceHttpException(403)));
        assertEquals(AnimekoSourceFailureCategory.HTTP_SERVER,
                AnimekoSourceFailureCategory.classify(
                        new AnimekoWebSelectorAdapter.SourceHttpException(503)));
        assertEquals(AnimekoSourceFailureCategory.SELECTOR_CONFIG,
                AnimekoSourceFailureCategory.classify(
                        new IOException("unsupported web-selector subject format")));
    }

    @Test public void classifiesSafetyLimitsAndCancellation() {
        assertEquals(AnimekoSourceFailureCategory.URL_BLOCKED,
                AnimekoSourceFailureCategory.classify(
                        new IOException("private source host rejected")));
        assertEquals(AnimekoSourceFailureCategory.RESPONSE_LIMIT,
                AnimekoSourceFailureCategory.classify(
                        new IOException("web-selector response exceeds size limit")));
        assertEquals(AnimekoSourceFailureCategory.CANCELLED,
                AnimekoSourceFailureCategory.classify(
                        new IOException("source request cancelled")));
    }
}
