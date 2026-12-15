package io.github.luckylca.bilienhance.data.media;

import org.json.JSONObject;
import org.junit.Test;
import java.io.IOException;
import static org.junit.Assert.*;

public final class Dm84ParserProtocolTest {
    @Test public void readsOnlyTheExpectedPublicParserFrame() {
        assertEquals("https://hhjx.hhplayer.com/?url=abc", Dm84ParserProtocol.frame(
                "<iframe src='https://other.test/?url=no'></iframe><iframe src='https://hhjx.hhplayer.com/?url=abc'></iframe>", "https://dm84.vip/p/x"));
        assertEquals("", Dm84ParserProtocol.frame("<iframe src='https://hhjx.hhplayer.com.evil.test/?url=x'></iframe>", "https://dm84.vip/"));
    }
    @Test public void copiesOnlyFieldsUsedByThePublicParseRequest() throws Exception {
        JSONObject request = Dm84ParserProtocol.request("<script>window.__HHJX_BOOTSTRAP__="
                + "{\"url\":\"opaque\",\"t\":123,\"key\":\"0123456789abcdef0123456789abcdef\",\"ts_key\":\"not-needed\",\"act\":99};</script>");
        assertEquals("opaque", request.getString("url"));
        assertEquals(99, request.getInt("act")); assertFalse(request.getBoolean("client_fallback"));
        assertFalse(request.has("ts_key"));
    }
    @Test(expected = IOException.class) public void failsClosedOnMissingBootstrap() throws Exception {
        Dm84ParserProtocol.request("<script>location='https://other.test/a.m3u8'</script>");
    }
    @Test(expected = IOException.class) public void rejectsInvalidBootstrapFields() throws Exception {
        Dm84ParserProtocol.request("<script>window.__HHJX_BOOTSTRAP__={\"url\":\"x\",\"t\":123,\"key\":\"bad\"};</script>");
    }
    @Test public void preservesSignedMediaAndDeclinesUnimplementedTransformations() throws Exception {
        String url = "https://cdn.test/index.m3u8?sign=abc&expires=999";
        assertEquals(url, Dm84ParserProtocol.media(new JSONObject().put("code", 200).put("url", url)));
        assertEquals("", Dm84ParserProtocol.media(new JSONObject().put("code", 200).put("ext", "hls_rewrite").put("url", url)));
    }
    @Test(expected = IOException.class) public void rejectsParserFailure() throws Exception {
        Dm84ParserProtocol.media(new JSONObject().put("code", 403));
    }
    @Test(expected = IOException.class) public void rejectsNonHttpMedia() throws Exception {
        Dm84ParserProtocol.media(new JSONObject().put("code", 200).put("url", "file:///private"));
    }
}
