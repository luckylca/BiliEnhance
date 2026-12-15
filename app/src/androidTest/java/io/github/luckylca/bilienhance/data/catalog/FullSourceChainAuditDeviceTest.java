package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.media.MediaContainerPolicy;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Opt-in live production IPC audit. Media bytes prove transport, never decoder playback or parity. */
public final class FullSourceChainAuditDeviceTest {
    @Test public void searchThroughAutomaticResolutionAndMediaRead() throws Exception {
        assumeTrue("Live network audit requires opt-in", "true".equals(
                InstrumentationRegistry.getArguments().getString("enableFullChainAudit")));
        String[][] cases = {
                {"凡人修仙传 星海飞驰篇 序章", "445681", "1233186"},
                {"凡人修仙传 新年番", "406306", "1202370"},
                {"葬送的芙莉莲", "400602", "1227087"}
        };
        ArrayList<String> failures = new ArrayList<>();
        String only = InstrumentationRegistry.getArguments().getString("auditSubject", "");
        int checked = 0;
        for (String[] item : cases) {
            if (!only.isEmpty() && !only.equals(item[1])) continue;
            checked++;
            try { audit(item); }
            catch (Exception | AssertionError failed) {
                report(new JSONObject().put("stage", "case_failed").put("subject", item[1])
                        .put("error", failed.getClass().getSimpleName()));
                failures.add(item[1] + ":" + failed.getClass().getSimpleName());
            }
        }
        assertTrue("Unknown audit subject", checked > 0);
        assertTrue("Live failures (not a parity verdict): " + failures, failures.isEmpty());
    }

    private void audit(String[] item) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        long started = SystemClock.elapsedRealtime();
        CatalogModels.Subject subject = null;
        for (int offset = 0, pages = 0; offset >= 0 && pages < 3; pages++) {
            CatalogModels.Page<CatalogModels.Subject> page = CatalogProviderClient.search(
                    context, "animeko", item[0], offset, null);
            for (CatalogModels.Subject row : page.items)
                if (item[1].equals(row.identity.remoteKey)) subject = row;
            if (subject != null) break;
            offset = page.nextOffset();
        }
        assertNotNull("Exact subject must originate from keyword search", subject);
        report(new JSONObject().put("stage", "search").put("subject", item[1])
                .put("title", subject.title).put("elapsed_ms", SystemClock.elapsedRealtime() - started));
        CatalogModels.Episode episode = null;
        for (int offset = 0, pages = 0; offset >= 0 && pages < 30; pages++) {
            CatalogModels.Page<CatalogModels.Episode> page = CatalogProviderClient.episodes(
                    context, subject.identity, offset, null);
            for (CatalogModels.Episode row : page.items)
                if (item[2].equals(row.identity.remoteKey)) episode = row;
            if (episode != null) break;
            offset = page.nextOffset();
        }
        assertNotNull("Exact episode must originate from subject pagination", episode);
        assertEquals(subject.identity, episode.subjectIdentity);
        report(new JSONObject().put("stage", "episode").put("subject", item[1])
                .put("episode", item[2]).put("sort", episode.sort).put("type", episode.type)
                .put("title", episode.title));
        String route = UUID.randomUUID().toString().replace("-", "");
        try {
            CatalogProviderClient.animekoSourceScan(context, subject.identity, episode.identity,
                    route, "snapshot", "", false);
            long resolving = SystemClock.elapsedRealtime();
            long resolveElapsed = 0;
            Bundle selected = null;
            try {
                // Same automatic resolver used by the native route; no choose/preference mutation.
                Bundle arguments = InstrumentationRegistry.getArguments();
                if (arguments.containsKey("auditNativeIndex")) {
                    int index = Integer.parseInt(arguments.getString("auditNativeIndex"));
                    CatalogProviderClient.ResolvedPlayback playback = CatalogProviderClient.resolveAnimekoNativePlayback(
                            context, subject.identity, episode.identity, index, route, null);
                    selected = new Bundle();
                    selected.putString("playback_url", playback.playbackUrl);
                    selected.putString("format", playback.format);
                } else selected = CatalogProviderClient.animekoSourceScan(context, subject.identity,
                        episode.identity, route, "next", "", false);
                resolveElapsed = SystemClock.elapsedRealtime() - resolving;
            } finally {
                Bundle snapshot = CatalogProviderClient.animekoSourceScan(context, subject.identity,
                        episode.identity, route, "snapshot", "", false);
                while (snapshot.getInt("completed") < snapshot.getInt("total")
                        && SystemClock.elapsedRealtime() - resolving < 75000) {
                    Thread.sleep(500);
                    snapshot = CatalogProviderClient.animekoSourceScan(context, subject.identity,
                            episode.identity, route, "snapshot", "", false);
                }
                ArrayList<Bundle> sources = snapshot.getParcelableArrayList("sources");
                if (sources != null) for (Bundle source : sources) {
                    ArrayList<Bundle> variants = source.getParcelableArrayList("variants");
                    report(new JSONObject().put("stage", "source").put("subject", item[1])
                            .put("key", source.getString("source_key"))
                            .put("state", source.getString("state"))
                            .put("detail", source.getString("detail"))
                            .put("count", variants == null ? 0 : variants.size()));
                    if (variants != null) for (Bundle variant : variants) {
                        report(variant("candidate", item[1], variant));
                        if (selected != null && selected.getString("playback_url", "").equals(
                                variant.getString("resolved_playback_url", ""))) {
                            String media = selected.getString("playback_url"), format = selected.getString("format");
                            selected.putAll(variant);
                            selected.putString("playback_url", media); selected.putString("format", format);
                        }
                    }
                }
                report(new JSONObject().put("stage", "snapshot").put("subject", item[1])
                        .put("completed", snapshot.getInt("completed"))
                        .put("total", snapshot.getInt("total")));
            }
            assertNotNull(selected);
            report(variant("resolved", item[1], selected)
                    .put("elapsed_ms", resolveElapsed)
                    .put("format", selected.getString("format")));
            String url = selected.getString("playback_url", "");
            assertFalse("Automatic resolver returned no route", url.isEmpty());
            byte[] bytes = readMediaPrefix(url, 0);
            String container = MediaContainerPolicy.containerOf(bytes);
            report(new JSONObject().put("stage", "media_read").put("subject", item[1])
                    .put("bytes", bytes.length).put("container", container)
                    .put("total_elapsed_ms", SystemClock.elapsedRealtime() - started));
            assertTrue("Must read a recognized media container", "mp4".equals(container)
                    || "mpegts".equals(container) || "webm".equals(container));
        } finally {
            CatalogProviderClient.animekoSourceScan(context, subject.identity, episode.identity,
                    route, "close", "", false);
        }
    }

    private static JSONObject variant(String stage, String subject, Bundle row) throws Exception {
        JSONObject result = new JSONObject().put("stage", stage).put("subject", subject);
        for (String key : new String[]{"source_key", "channel_name", "source_subject_name",
                "source_episode_name", "resolution_state", "resolution_stage", "resolution_detail"})
            result.put(key, row.getString(key, ""));
        for (String key : new String[]{"source_episode_sort", "catalog_episode_sort"})
            if (row.containsKey(key)) result.put(key, row.getDouble(key));
        return result;
    }

    private static byte[] readMediaPrefix(String url, int depth) throws Exception {
        URI uri = URI.create(url);
        assertEquals("Only production loopback routes may be read", "127.0.0.1", uri.getHost());
        assertTrue("Playlist nesting bound", depth <= 3);
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(20000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Range", "bytes=0-65535");
        byte[] bytes;
        try {
            int code = connection.getResponseCode();
            assertTrue("Media HTTP status", code == 200 || code == 206);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            try (InputStream input = connection.getInputStream()) {
                byte[] buffer = new byte[4096];
                while (data.size() < 65536) {
                    int count = input.read(buffer, 0, Math.min(buffer.length, 65536 - data.size()));
                    if (count < 0) break;
                    data.write(buffer, 0, count);
                }
            }
            bytes = data.toByteArray();
        } finally { connection.disconnect(); }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.startsWith("#EXTM3U")) {
            for (String line : text.split("\\r?\\n"))
                if (!line.trim().isEmpty() && !line.startsWith("#"))
                    return readMediaPrefix(uri.resolve(line.trim()).toString(), depth + 1);
            throw new AssertionError("Playlist has no media URI");
        }
        return bytes;
    }

    private static void report(JSONObject value) {
        Bundle status = new Bundle(); status.putString("stream", "\nfullChain " + value + "\n");
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status);
    }
}
