package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class MediaRequestHeadersTest {
    @Test public void sourceTransportPreservesHttpRefererWithoutBroadeningNativeHeaders() {
        assertEquals("http://source.example/watch/1",
                MediaRequestHeaders.safeSourceReferer("http://source.example/watch/1"));
        assertEquals("", MediaRequestHeaders.safeReferer("http://source.example/watch/1"));
        assertEquals("", MediaRequestHeaders.safeSourceReferer("file:///watch/1"));
        assertEquals("", MediaRequestHeaders.safeSourceReferer("http://user:pass@source.example/"));
        assertEquals("", MediaRequestHeaders.safeSourceReferer("http://source.example/#fragment"));
        assertEquals("", MediaRequestHeaders.safeSourceReferer("http://source.example/\r\nCookie: injected"));
    }
    @Test
    public void acceptsOrdinarySourceHeaders() {
        assertEquals("Mozilla/5.0 test", MediaRequestHeaders.safeUserAgent(" Mozilla/5.0 test "));
        assertEquals("https://media.example/watch/42",
                MediaRequestHeaders.safeReferer("https://media.example/watch/42"));
    }

    @Test
    public void rejectsHeaderInjectionAndNonHttpsReferers() {
        assertEquals("", MediaRequestHeaders.safeUserAgent("test\r\nCookie: secret"));
        assertEquals("", MediaRequestHeaders.safeReferer("http://media.example/watch/42"));
        assertEquals("", MediaRequestHeaders.safeReferer("https://user:pass@media.example/"));
        assertEquals("", MediaRequestHeaders.safeReferer("https://media.example/#fragment"));
    }

    @Test
    public void rejectsOversizedHeaders() {
        StringBuilder value = new StringBuilder();
        for (int i = 0; i < 513; i++) value.append('a');
        assertEquals("", MediaRequestHeaders.safeUserAgent(value.toString()));
    }
}
