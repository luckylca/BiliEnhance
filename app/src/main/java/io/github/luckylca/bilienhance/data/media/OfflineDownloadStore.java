package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.os.Bundle;
import android.util.AtomicFile;
import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import org.json.*;

/** Persistent, pinned source descriptions live only in :catalog's private storage. */
public final class OfflineDownloadStore {
    private static final int LIMIT = 1024 * 1024;
    private final File directory;
    public OfflineDownloadStore(Context context) {
        directory = new File(context.getFilesDir(), "offline-source-plans");
    }
    private AtomicFile file(String key) throws IOException {
        if (!OfflineCacheIdentity.validKey(key)) throw new IOException("offline key");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("offline storage");
        return new AtomicFile(new File(directory, key + ".json"));
    }
    public synchronized Bundle existing(String key) throws Exception {
        AtomicFile file = file(key);
        if (!file.getBaseFile().isFile()) return null;
        return normalized(new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8)));
    }
    public synchronized void forget(String key) throws IOException { file(key).delete(); }
    public synchronized Bundle create(CatalogIdentity subject, CatalogIdentity episode,
            String playback, String format, long duration, long bytes) throws Exception {
        String key = OfflineCacheIdentity.key(subject, episode);
        Bundle old = existing(key); if (old != null) return old;
        JSONObject record = new JSONObject().put("bcfVersion", 1).put("key", key)
                .put("subject", subject.key).put("episode", episode.key)
                .put("format", format).put("duration", duration);
        JSONArray assets = new JSONArray();
        if ("mp4".equals(format)) {
            if (bytes <= 0) bytes = AuthorizedMediaProxy.probeOfflineMp4Length(playback);
            if (duration <= 0) {
                AuthorizedMediaProxy.Mp4ProbeResult probe = AuthorizedMediaProxy.probeMp4Metadata(playback);
                record.put("duration", probe.durationMs);
            }
            if (bytes <= 0) throw new IOException("offline MP4 length unavailable");
            assets.put(new JSONObject().put("path", "media.mp4").put("bytes", bytes));
            record.put("manifest", "");
        } else if ("m3u8".equals(format)) {
            String root = playback.substring(0, playback.lastIndexOf('/') + 1);
            String playlist = load(playback);
            for (int depth = 0; playlist.contains("#EXT-X-STREAM-INF:"); depth++) {
                if (depth >= 4 || playlist.contains("#EXT-X-MEDIA:"))
                    throw new IOException("offline separate-track master unsupported");
                String chosen = null; long best = -1, bandwidth = 0;
                for (String line : playlist.split("\n")) {
                    if (line.startsWith("#EXT-X-STREAM-INF:")) {
                        Matcher b = Pattern.compile("(?:^|,)BANDWIDTH=([0-9]+)").matcher(line.substring(18));
                        bandwidth = b.find() ? Long.parseLong(b.group(1)) : 0;
                    } else if (!line.isEmpty() && !line.startsWith("#") && bandwidth >= best) {
                        chosen = line.trim(); best = bandwidth;
                    }
                }
                if (chosen == null || !chosen.startsWith(root)) throw new IOException("offline master shape");
                playlist = load(chosen);
            }
            if (!playlist.startsWith("#EXTM3U") || !playlist.contains("#EXT-X-ENDLIST"))
                throw new IOException("offline requires a finite HLS playlist");
            double seconds = 0;
            Matcher durations = Pattern.compile("(?m)^#EXTINF:([0-9.]+)").matcher(playlist);
            while (durations.find()) seconds += Double.parseDouble(durations.group(1));
            if (seconds > 0 && Double.isFinite(seconds)) record.put("duration", Math.round(seconds * 1000));
            // The proxy already decrypts AES-128. Byte ranges on encrypted shared objects need
            // a distinct IV per range; fail closed rather than persist ambiguous ciphertext.
            JSONObject snapshot = AuthorizedMediaProxy.snapshotForOffline(playback, format);
            boolean encrypted = false;
            JSONArray entries = snapshot.getJSONArray("assets");
            for (int i = 0; i < entries.length(); i++) encrypted |= entries.getJSONObject(i).has("key");
            if (encrypted && playlist.contains("#EXT-X-BYTERANGE"))
                throw new IOException("offline encrypted byte ranges unsupported");
            LinkedHashMap<String, Integer> names = new LinkedHashMap<>();
            Matcher uris = Pattern.compile(Pattern.quote(root) + "r/[0-9]+(?:\\.[a-zA-Z0-9]+)?").matcher(playlist);
            StringBuffer local = new StringBuffer();
            while (uris.find()) {
                String url = uris.group(); String path = url.substring(root.length());
                Integer index = names.get(path);
                if (index == null) {
                    index = names.size(); if (index >= 4096) throw new IOException("offline asset count");
                    names.put(path, index);
                    assets.put(new JSONObject().put("path", path).put("bytes", 0));
                }
                uris.appendReplacement(local, Matcher.quoteReplacement("original/" + index + ".blv"));
            }
            uris.appendTail(local);
            if (names.isEmpty() || local.toString().contains("http://") || local.toString().contains("https://"))
                throw new IOException("offline manifest contains a remote dependency");
            record.put("manifest", local.toString());
        } else throw new IOException("offline media format");
        if (record.optLong("duration") <= 0) throw new IOException("offline duration unavailable");
        // Download routes have their own lifetime; closing a source scan must not revoke one.
        JSONObject pinned = AuthorizedMediaProxy.snapshotForOffline(playback, format);
        pinned.put("token", UUID.randomUUID().toString().replace("-", ""));
        record.put("assets", assets).put("snapshot", pinned);
        AtomicFile target = file(key); FileOutputStream out = target.startWrite();
        try { out.write(record.toString().getBytes(StandardCharsets.UTF_8)); target.finishWrite(out); }
        catch (Exception e) { target.failWrite(out); throw e; }
        return normalized(record);
    }
    private Bundle normalized(JSONObject stored) throws Exception {
        String playback = AuthorizedMediaProxy.restoreOfflineSnapshot(stored.getJSONObject("snapshot"));
        String root = playback.substring(0, playback.lastIndexOf('/') + 1);
        JSONObject result = new JSONObject(stored.toString()); result.remove("snapshot");
        JSONArray assets = result.getJSONArray("assets");
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i); String path = asset.getString("path");
            if (!path.matches("media\\.mp4|r/[0-9]+(?:\\.[a-zA-Z0-9]+)?")) throw new IOException("offline asset path");
            asset.put("url", root + path); asset.remove("path");
        }
        Bundle response = new Bundle(); response.putBoolean("ok", true);
        response.putString("offline_plan", OfflinePlanCodec.pack(result.toString())); return response;
    }
    private static String load(String url) throws IOException {
        if (!url.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/[a-f0-9]{32}/(?:index\\.m3u8|r/[0-9]+(?:\\.[a-zA-Z0-9]+)?)"))
            throw new IOException("offline playlist capability");
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(15000); connection.setReadTimeout(25000); connection.setInstanceFollowRedirects(false);
        try {
            if (connection.getResponseCode() != 200) throw new IOException("offline playlist unavailable");
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = in.read(buffer)) != -1) {
                    if (out.size() + count > LIMIT) throw new IOException("offline playlist limit");
                    out.write(buffer, 0, count);
                }
                return out.toString("UTF-8");
            }
        } finally { connection.disconnect(); }
    }
}
