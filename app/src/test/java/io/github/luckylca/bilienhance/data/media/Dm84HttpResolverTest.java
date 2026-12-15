package io.github.luckylca.bilienhance.data.media;

import org.json.JSONObject;
import org.junit.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

public final class Dm84HttpResolverTest {
    static final String PLAYER = "https://dm84.test/play/1", FRAME = "https://hhjx.hhplayer.com/?url=fixture";
    static final String MEDIA = "https://media.test/video.m3u8";
    static String bootstrap(int number) {
        return "<script>window.__HHJX_BOOTSTRAP__={\"url\":\"fixture" + number
                + "\",\"t\":123,\"key\":\"0123456789abcdef0123456789abcdef\"};</script>";
    }
    static final class Script implements Dm84HttpResolver.Transport {
        final Deque<Object> replies = new ArrayDeque<>();
        final List<String> stages = new ArrayList<>(), bodies = new ArrayList<>();
        Script(Object... values) { Collections.addAll(replies, values); }
        @Override public Dm84HttpResolver.Reply exchange(String stage, String url, byte[] body, String ref, int timeout) throws IOException {
            assertTrue(timeout > 0 && timeout <= 8000);
            stages.add(stage); bodies.add(body == null ? "" : new String(body, StandardCharsets.UTF_8));
            assertFalse("Unexpected extra HTTP request", replies.isEmpty());
            Object value = replies.removeFirst();
            if (value instanceof IOException) throw (IOException) value;
            return new Dm84HttpResolver.Reply(value instanceof Integer ? (Integer) value : 200, url,
                    value instanceof String ? (String) value : "");
        }
        Dm84HttpResolver resolver() { return resolver(new AtomicBoolean(), new AtomicLong()); }
        Dm84HttpResolver resolver(AtomicBoolean cancelled, AtomicLong clock) {
            return new Dm84HttpResolver(this, cancelled::get, (s,a,h,t,b,e) -> {}, clock::get, 16000, 0);
        }
    }
    static String frame() { return "<iframe src='" + FRAME + "'></iframe>"; }
    static String success() { return "{\"code\":200,\"url\":\"" + MEDIA + "\"}"; }
    @Test public void normalProtocolNeedsThreeRequests() throws Exception {
        Script script = new Script(frame(), bootstrap(1), success());
        assertEquals(MEDIA, script.resolver().resolve(PLAYER));
        assertEquals(Arrays.asList("player", "bootstrap", "api"), script.stages);
        assertFalse(new JSONObject(script.bodies.get(2)).getBoolean("client_fallback"));
    }
    @Test public void playerAndBootstrapTransientDisconnectsHaveIndependentRetry() throws Exception {
        Script script = new Script(new SocketException(), frame(), new SocketTimeoutException(), bootstrap(1), success());
        assertEquals(MEDIA, script.resolver().resolve(PLAYER));
        assertEquals(Arrays.asList("player", "player", "bootstrap", "bootstrap", "api"), script.stages);
    }
    @Test public void postFailureFetchesFreshBootstrapInsteadOfReplayingTheConsumedBody() throws Exception {
        for (Object failure : Arrays.asList(new EOFException(), 503)) {
            Script script = new Script(frame(), bootstrap(1), failure, bootstrap(2), success());
            assertEquals(MEDIA, script.resolver().resolve(PLAYER));
            assertEquals(Arrays.asList("player", "bootstrap", "api", "bootstrap", "api"), script.stages);
            assertEquals("fixture1", new JSONObject(script.bodies.get(2)).getString("url"));
            assertEquals("fixture2", new JSONObject(script.bodies.get(4)).getString("url"));
        }
    }
    @Test public void usesPublishedClientFallbackForUnsupportedBrowserInstructions() throws Exception {
        Script script = new Script(frame(), bootstrap(1), "{\"code\":200,\"url\":\"x\",\"ext\":\"youku\"}", success());
        assertEquals(MEDIA, script.resolver().resolve(PLAYER));
        assertEquals("api_fallback", script.stages.get(3));
        assertTrue(new JSONObject(script.bodies.get(3)).getBoolean("client_fallback"));
    }
    @Test public void secondUnsupportedInstructionYieldsToBrowser() throws Exception {
        String unsupported = "{\"code\":200,\"url\":\"x\",\"ext\":\"other\"}";
        Script script = new Script(frame(), bootstrap(1), unsupported, unsupported);
        assertNull(script.resolver().resolve(PLAYER));
        assertEquals(4, script.stages.size());
    }
    @Test public void transientFailuresStopAfterTwoAttempts() throws Exception {
        Script script = new Script(new SocketException(), new SocketException());
        try { script.resolver().resolve(PLAYER); fail(); }
        catch (Dm84HttpResolver.Failure expected) { assertEquals("player", expected.stage); assertFalse(expected.browserMayHelp()); }
        assertEquals(2, script.stages.size());
    }
    @Test public void permanentStatusesAreNotRetriedAndOnlyPage403MayNeedBrowser() throws Exception {
        for (int status : new int[]{403, 404, 429}) {
            Script script = new Script(status);
            try { script.resolver().resolve(PLAYER); fail(); }
            catch (Dm84HttpResolver.Failure expected) { assertEquals(status == 403, expected.browserMayHelp()); }
            assertEquals(1, script.stages.size());
        }
        Script api = new Script(frame(), bootstrap(1), 403);
        try { api.resolver().resolve(PLAYER); fail(); }
        catch (Dm84HttpResolver.Failure expected) { assertFalse(expected.browserMayHelp()); }
        assertEquals(3, api.stages.size());
    }
    @Test public void missingProtocolYieldsToBrowserButInvalidFieldsFailClosed() throws Exception {
        assertNull(new Script("<html>ordinary player</html>").resolver().resolve(PLAYER));
        assertNull(new Script(frame(), "<html>no bootstrap</html>").resolver().resolve(PLAYER));
        Script invalid = new Script(frame(), "<script>window.__HHJX_BOOTSTRAP__={\"url\":\"x\",\"t\":123,\"key\":\"bad\"};</script>");
        try { invalid.resolver().resolve(PLAYER); fail(); }
        catch (Dm84HttpResolver.Failure expected) { assertEquals("bootstrap", expected.stage); }
    }
    @Test public void invalidApiResponseIsNotTreatedAsATransientNetworkFailure() throws Exception {
        for (String response : new String[]{"<html>error</html>", "{\"code\":403}", "{\"code\":200,\"url\":\"file:///private\"}"}) {
            Script script = new Script(frame(), bootstrap(1), response);
            try { script.resolver().resolve(PLAYER); fail(); } catch (Dm84HttpResolver.Failure expected) { }
            assertEquals(3, script.stages.size());
        }
    }
    @Test public void cancelledOrInterruptedWorkDoesNotOpenAConnection() throws Exception {
        Script script = new Script(); AtomicBoolean cancelled = new AtomicBoolean(true);
        try { script.resolver(cancelled, new AtomicLong()).resolve(PLAYER); fail(); } catch (InterruptedIOException expected) { }
        Thread.currentThread().interrupt();
        try { script.resolver().resolve(PLAYER); fail(); } catch (InterruptedIOException expected) { }
        finally { Thread.interrupted(); }
        assertTrue(script.stages.isEmpty());
    }
    @Test public void expiredBudgetStopsBeforeTheNextStage() throws Exception {
        AtomicLong clock = new AtomicLong(); AtomicInteger calls = new AtomicInteger();
        Dm84HttpResolver resolver = new Dm84HttpResolver((s,u,b,r,t) -> {
            calls.incrementAndGet(); clock.set(16000); return new Dm84HttpResolver.Reply(200,u,frame());
        }, () -> false, (s,a,h,t,b,e) -> {}, clock::get,16000,0);
        try { resolver.resolve(PLAYER); fail(); } catch (SocketTimeoutException expected) { }
        assertEquals(1, calls.get());
    }
}
