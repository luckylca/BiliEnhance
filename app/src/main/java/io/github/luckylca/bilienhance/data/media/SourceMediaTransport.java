package io.github.luckylca.bilienhance.data.media;

import android.os.CancellationSignal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/** Catalog-only boundary: upstream matchers may return signed media URLs without file suffixes.
 * The host proxy needs a playlist/progressive transport kind; Media3 still sniffs the container.
 */
final class SourceMediaTransport {
    static String detect(String address, String agent, String referer, String cookie,
            CancellationSignal signal) throws IOException {
        String known = AnimekoWebSelectorAdapter.mediaFormat(address);
        if (known != null) return known;
        URI current = URI.create(address);
        for (int redirects = 0; redirects < 5; redirects++) {
            if (signal != null) signal.throwIfCanceled();
            if (!("http".equalsIgnoreCase(current.getScheme()) || "https".equalsIgnoreCase(current.getScheme()))
                    || current.getHost() == null || current.getUserInfo() != null)
                throw new IOException("unsupported source transport URI");
            HttpURLConnection connection = (HttpURLConnection) current.toURL().openConnection();
            connection.setConnectTimeout(6000); connection.setReadTimeout(6000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Range", "bytes=0-1023");
            if (agent != null && !agent.isEmpty()) connection.setRequestProperty("User-Agent", agent);
            if (referer != null && !referer.isEmpty()) connection.setRequestProperty("Referer", referer);
            if (cookie != null && !cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
            if (signal != null) signal.setOnCancelListener(connection::disconnect);
            try {
                int code = connection.getResponseCode();
                if (code >= 300 && code <= 399) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) throw new IOException("source transport redirect missing");
                    current = current.resolve(location);
                    continue;
                }
                if (code != 200 && code != 206) throw new IOException("source transport HTTP " + code);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (InputStream input = connection.getInputStream()) {
                    byte[] buffer = new byte[1024];
                    while (bytes.size() < 1024) {
                        if (signal != null) signal.throwIfCanceled();
                        int count = input.read(buffer, 0, 1024 - bytes.size());
                        if (count < 0) break;
                        bytes.write(buffer, 0, count);
                    }
                }
                byte[] prefix = bytes.toByteArray();
                if (new String(prefix, StandardCharsets.UTF_8).trim().startsWith("#EXTM3U")) return "m3u8";
                String container = MediaContainerPolicy.containerOf(prefix);
                if ("mp4".equals(container) || "webm".equals(container)
                        || "mpegts".equals(container) || "mpegps".equals(container)) return "mp4";
                throw new IOException("source transport is not media");
            } finally {
                if (signal != null) signal.setOnCancelListener(null);
                connection.disconnect();
            }
        }
        throw new IOException("source transport redirect limit");
    }
}
