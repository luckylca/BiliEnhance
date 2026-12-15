package io.github.luckylca.bilienhance;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Bili-UID local files served by an ephemeral capability; no source or account networking. */
final class OfflinePlaybackServer {
    private static ServerSocket server;
    private static final Map<String, File> ROOTS = new ConcurrentHashMap<>();
    private static final ThreadPoolExecutor WORK = new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), new ThreadPoolExecutor.AbortPolicy());
    static synchronized String open(File home, String format) throws IOException {
        if (server == null) {
            server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            Thread listener = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket client = server.accept(); client.setSoTimeout(15000);
                        try { WORK.execute(() -> serve(client)); }
                        catch (RejectedExecutionException e) { client.close(); }
                    } catch (IOException ignored) { }
                }
            }, "bcf-offline-files"); listener.setDaemon(true); listener.start();
        }
        if (ROOTS.size() >= 8) ROOTS.clear();
        String token = UUID.randomUUID().toString().replace("-", ""); ROOTS.put(token, home.getCanonicalFile());
        return "http://127.0.0.1:" + server.getLocalPort() + "/" + token + "/" +
                ("m3u8".equals(format) ? "index.m3u8" : "media.mp4");
    }
    private static void serve(Socket client) {
        try (Socket ignored = client) {
            BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
            String first = in.readLine();
            if (first == null || first.length() > 2048) return;
            String[] request = first.split(" "); if (request.length != 3) return;
            boolean head = "HEAD".equals(request[0]); if (!head && !"GET".equals(request[0])) return;
            String[] parts = request[1].split("/", 3);
            if (parts.length != 3) return;
            File root = ROOTS.get(parts[1]); if (root == null) return;
            String relative = parts[2];
            if ("media.mp4".equals(relative)) relative = "original/0.blv";
            if (!relative.matches("index\\.m3u8|original/[0-9]{1,4}\\.blv")) return;
            File file = new File(root, relative).getCanonicalFile();
            if (!file.getPath().startsWith(root.getPath() + File.separator) || !file.isFile()) return;
            String range = null; int totalHeaders = 0; String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                if ((totalHeaders += line.length()) > 16384) return;
                if (line.toLowerCase(Locale.ROOT).startsWith("range:")) range = line.substring(6).trim();
            }
            long length = file.length(), start = 0, end = length - 1;
            if (range != null) {
                if (!range.matches("bytes=[0-9]+-[0-9]*")) return;
                String[] values = range.substring(6).split("-", -1);
                start = Long.parseLong(values[0]); if (!values[1].isEmpty()) end = Math.min(end, Long.parseLong(values[1]));
                if (start > end || start >= length) {
                    client.getOutputStream().write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + length + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII)); return;
                }
            }
            long count = end - start + 1;
            String type = relative.endsWith("m3u8") ? "application/vnd.apple.mpegurl" : "application/octet-stream";
            String headers = "HTTP/1.1 " + (range == null ? "200 OK" : "206 Partial Content") + "\r\nContent-Type: " + type
                    + "\r\nContent-Length: " + count + "\r\nAccept-Ranges: bytes\r\nConnection: close\r\n"
                    + (range == null ? "" : "Content-Range: bytes " + start + "-" + end + "/" + length + "\r\n") + "\r\n";
            OutputStream out = client.getOutputStream(); out.write(headers.getBytes(StandardCharsets.US_ASCII));
            if (!head) try (RandomAccessFile media = new RandomAccessFile(file, "r")) {
                media.seek(start); byte[] buffer = new byte[65536];
                while (count > 0) { int n = media.read(buffer, 0, (int) Math.min(count, buffer.length)); if (n < 0) throw new EOFException(); out.write(buffer, 0, n); count -= n; }
            }
            out.flush();
        } catch (IOException | RuntimeException ignored) { }
    }
    private OfflinePlaybackServer() { }
}
