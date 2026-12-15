package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public final class Mp4SeekWindowDeviceTest {
    @Test public void joinsBoundedOriginRangesIntoOneOpenSeek() throws Exception {
        verifyOpenRange(137, false);
    }

    @Test public void servesVerifiedOpeningBytesWithoutFetchingThemAgain() throws Exception {
        verifyOpenRange(0, true);
    }

    private static void verifyOpenRange(int start, boolean useProbe) throws Exception {
        int total = 5 * 1024 * 1024;
        byte[] expected = new byte[total - start];
        for (int index = 0; index < expected.length; index++)
            expected[index] = (byte) ((index + start) % 251);
        if (useProbe) {
            byte[] ftyp = {0, 0, 0, 8, 'f', 't', 'y', 'p'};
            System.arraycopy(ftyp, 0, expected, 0, ftyp.length);
        }
        ExecutorService server = Executors.newSingleThreadExecutor();
        try (ServerSocket origin = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            origin.setSoTimeout(10_000);
            Future<?> originResult = server.submit(() -> {
                long next = start;
                int requestNumber = 0;
                while (next < total) {
                    try (Socket client = origin.accept()) {
                        client.setSoTimeout(10_000);
                        BufferedReader request = new BufferedReader(new InputStreamReader(
                                client.getInputStream(), StandardCharsets.US_ASCII));
                        Pattern rangePattern = Pattern.compile("(?i)^Range: bytes=(\\d+)-(\\d+)$");
                        long expectedStart = useProbe && requestNumber == 1 ? total - 1024L : next;
                        long end = -1L;
                        for (String line; (line = request.readLine()) != null && !line.isEmpty();) {
                            Matcher range = rangePattern.matcher(line);
                            if (range.matches()) {
                                assertEquals(expectedStart, Long.parseLong(range.group(1)));
                                end = Math.min(total - 1L, Long.parseLong(range.group(2)));
                            }
                        }
                        if (end < expectedStart) throw new AssertionError("Expected a bounded Range");
                        int length = (int) (end - expectedStart + 1);
                        OutputStream response = client.getOutputStream();
                        response.write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes "
                                + expectedStart + "-" + end + "/" + total + "\r\nContent-Length: "
                                + length + "\r\nConnection: close\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                        response.write(expected, (int) expectedStart - start, length);
                        if (!useProbe || requestNumber != 1) next = end + 1;
                        requestNumber++;
                    }
                }
                return null;
            });
            Method create = AuthorizedMediaProxy.class.getDeclaredMethod(
                    "createRouteForAuthorizedIdentity", String.class, String.class, String.class,
                    String.class, String.class, String.class, String.class);
            create.setAccessible(true);
            String route = (String) create.invoke(null, "fixture-subject", "fixture-episode",
                    "http://127.0.0.1:" + origin.getLocalPort() + "/fixture.mp4", "", "", "", "mp4");
            HttpURLConnection player = (HttpURLConnection) new URL(route).openConnection();
            try {
                if (useProbe) assertEquals(total, AuthorizedMediaProxy.probeMp4OpeningRange(route));
                player.setReadTimeout(10_000);
                player.setRequestProperty("Range", "bytes=" + start + "-");
                assertEquals(206, player.getResponseCode());
                assertEquals("bytes " + start + "-" + (total - 1) + "/" + total,
                        player.getHeaderField("Content-Range"));
                try (InputStream input = player.getInputStream();
                        ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192];
                    for (int count; (count = input.read(buffer)) != -1;) output.write(buffer, 0, count);
                    assertArrayEquals(expected, output.toByteArray());
                }
                originResult.get(10, TimeUnit.SECONDS);
            } finally {
                player.disconnect();
                AuthorizedMediaProxy.releaseRoute(route);
            }
        } finally {
            server.shutdownNow();
        }
    }
}
