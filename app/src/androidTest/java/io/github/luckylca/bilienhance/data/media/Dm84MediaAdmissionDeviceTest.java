package io.github.luckylca.bilienhance.data.media;

import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import org.junit.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public final class Dm84MediaAdmissionDeviceTest {
    @Test public void deniedSegmentsRejectEvenThoughThePlaylistIsValid() throws Exception {
        for (int status : new int[]{401,403,404,410}) try (Origin origin = new Origin()) {
            origin.status = status;
            String route = origin.route("m3u8");
            try {
                try { Dm84MediaAdmission.verify(route,"m3u8", null); fail("Denied segment admitted"); }
                catch (AnimekoWebSelectorAdapter.SourceHttpException expected) { assertEquals(status, expected.statusCode); }
                assertEquals(1, origin.segments.get());
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }
    @Test public void hlsUsesPlayerHeadersNormalGetAndReadsOnlyAPrefix() throws Exception {
        try (Origin origin = new Origin()) {
            String route = origin.route("m3u8");
            try {
                Dm84MediaAdmission.Result result = Dm84MediaAdmission.probe(route,"m3u8", null);
                assertEquals("prefix_read", result.outcome); assertEquals(1024,result.bytes);
                assertEquals(2,origin.requests.size());
                for (String request : origin.requests) {
                    assertTrue(request.contains("user-agent: fixture-player"));
                    assertTrue(request.contains("referer: https://fixture.test/"));
                    assertTrue(request.contains("cookie: quality=fixture"));
                    assertFalse(request.contains("range:"));
                }
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }
    @Test public void byterangeUsesTheDeclaredObjectWindow() throws Exception {
        try (Origin origin = new Origin()) {
            origin.byterange = true; String route = origin.route("m3u8");
            try {
                assertEquals("prefix_read", Dm84MediaAdmission.probe(route,"m3u8",null).outcome);
                assertTrue(origin.requests.get(1).contains("range: bytes=2048-6143"));
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }
    @Test public void multipleRenditionsCannotBeRejectedByTestingOnlyOne() throws Exception {
        try (Origin origin = new Origin()) {
            origin.master = true; origin.status=403; String route=origin.route("m3u8");
            try {
                assertEquals("multiple_or_no_variants",Dm84MediaAdmission.probe(route,"m3u8",null).outcome);
                assertEquals(0,origin.segments.get());
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }
    @Test public void temporaryHttpOrShortBodiesDoNotPermanentlyRejectALine() throws Exception {
        for (int status : new int[]{429,503,200}) try (Origin origin=new Origin()) {
            origin.status=status; origin.size=16; String route=origin.route("m3u8");
            try {
                Dm84MediaAdmission.verify(route,"m3u8",null);
                assertEquals(1,origin.segments.get());
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }
    @Test public void mp4AlsoChecksTheRealObjectInsteadOfOnlyItsAddress() throws Exception {
        try (Origin origin = new Origin()) {
            origin.status=403; String route=origin.route("mp4");
            try {
                assertEquals(403,Dm84MediaAdmission.probe(route,"mp4",null).status);
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }
    @Test public void cancellationBeforeProbeDoesNotReachOrigin() throws Exception {
        try (Origin origin = new Origin()) {
            String route=origin.route("m3u8"); CancellationSignal signal=new CancellationSignal(); signal.cancel();
            try {
                try { Dm84MediaAdmission.verify(route,"m3u8",signal); fail(); } catch(OperationCanceledException expected) { }
                assertTrue(origin.requests.isEmpty());
            } finally { AuthorizedMediaProxy.releaseRoute(route); }
        }
    }

    static final class Origin implements AutoCloseable {
        final ServerSocket server=new ServerSocket(0,8,InetAddress.getByName("127.0.0.1"));
        final ExecutorService worker=Executors.newSingleThreadExecutor();
        final List<String> requests=new CopyOnWriteArrayList<>();
        final AtomicInteger segments=new AtomicInteger();
        volatile int status=200,size=16384; volatile boolean byterange,master;
        Origin() throws IOException { worker.submit(() -> {
            while (!server.isClosed()) try(Socket socket=server.accept()) {
                BufferedReader input=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));
                String first=input.readLine(),line; StringBuilder headers=new StringBuilder(first+"\n");
                while ((line=input.readLine())!=null&&!line.isEmpty()) headers.append(line.toLowerCase(Locale.ROOT)).append('\n');
                requests.add(headers.toString());
                boolean playlist=first.contains(".m3u8"); byte[] body;
                int code=200; String extra="";
                if(playlist) {
                    String text=master ? "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\na.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2000\nb.m3u8\n"
                        : "#EXTM3U\n#EXT-X-VERSION:4\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\n"
                            +(byterange?"#EXT-X-BYTERANGE:4096@2048\n":"")+"segment.ts\n#EXT-X-ENDLIST\n";
                    body=text.getBytes(StandardCharsets.US_ASCII);
                } else {
                    segments.incrementAndGet(); code=status; body=new byte[byterange?4096:size];
                    if(byterange && status==200){code=206;extra="Content-Range: bytes 2048-6143/16384\r\n";}
                }
                socket.getOutputStream().write(("HTTP/1.1 "+code+" Test\r\n"+extra+"Content-Length: "+body.length
                    +"\r\nContent-Type: "+(playlist?"application/vnd.apple.mpegurl":"video/mp2t")+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(body);
            } catch(IOException ignored) { }
        }); }
        String route(String format) throws IOException {
            String url="http://127.0.0.1:"+server.getLocalPort()+ ("m3u8".equals(format)?"/index.m3u8":"/media.mp4");
            return "m3u8".equals(format)? AuthorizedMediaProxy.createHlsRoute(MediaPlaybackAuthorization.CUSTOM_DM84_KEY,"fixture","episode",url,"fixture-player","https://fixture.test/","quality=fixture")
                : AuthorizedMediaProxy.createMp4Route(MediaPlaybackAuthorization.CUSTOM_DM84_KEY,"fixture","episode",url,"fixture-player","https://fixture.test/","quality=fixture");
        }
        @Override public void close() throws IOException {server.close();worker.shutdownNow();}
    }
}
