package io.github.luckylca.bilienhance.data.media;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.*;

/** Bounded transport for normalized metadata, never for origin URLs or source headers. */
public final class OfflinePlanCodec {
    private static final String PREFIX = "bcf-gzip-v1:";
    private static final int LIMIT = 3 * 1024 * 1024;
    public static String pack(String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > LIMIT) throw new IOException("offline plan size limit");
        if (bytes.length < 32768) return json;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(buffer)) { out.write(bytes); }
        return PREFIX + Base64.getEncoder().encodeToString(buffer.toByteArray());
    }
    public static String unpack(String stored) throws IOException {
        if (stored == null || stored.length() > LIMIT) throw new IOException("offline plan size limit");
        if (!stored.startsWith(PREFIX)) return stored;
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(
                Base64.getDecoder().decode(stored.substring(PREFIX.length()))));
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int count;
            while ((count = in.read(buffer)) >= 0) {
                if (out.size() + count > LIMIT) throw new IOException("offline plan expansion limit");
                out.write(buffer, 0, count);
            }
            return out.toString("UTF-8");
        } catch (IllegalArgumentException e) { throw new IOException("invalid offline plan encoding", e); }
    }
    private OfflinePlanCodec() { }
}
