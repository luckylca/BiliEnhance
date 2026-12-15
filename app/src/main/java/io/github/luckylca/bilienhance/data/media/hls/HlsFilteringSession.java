package io.github.luckylca.bilienhance.data.media.hls;

import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory;
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist;
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory;
import androidx.media3.exoplayer.upstream.ParsingLoadable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * A player-owned manifest decorator. Media3 retains its native HLS segment/key transport;
 * only eligible VOD manifests are filtered before its official parser sees them.
 * All requests stay in :catalog and use the same source-specific request headers as playback.
 */
@OptIn(markerClass = UnstableApi.class)
public final class HlsFilteringSession implements HlsPlaylistParserFactory, AutoCloseable {
    private static final String TAG = "BiliCacheFixHlsFilter";
    private static final int PROBE_BYTES = 2048;
    private static final long PROBE_BUDGET_MS = 8_000;
    private final HlsPlaylistParserFactory delegate = new DefaultHlsPlaylistParserFactory();
    private final DataSource.Factory data;
    private final String source;
    private final ExecutorService workers = Executors.newFixedThreadPool(8, job -> {
        Thread thread = new Thread(job, "bcf-hls-pts"); thread.setDaemon(true); return thread;
    });
    private final Map<String, Future<Long>> probes = new HashMap<>();
    private final Map<String, HlsAdFilter.Result> manifests = new LinkedHashMap<>();
    private volatile boolean closed;
    private long probeWaitStarted, completedProbeWait;
    private int probingParsers;

    public HlsFilteringSession(DataSource.Factory data, String sourceKey) {
        this.data = data;
        source = sourceKey.replaceAll("[^a-zA-Z0-9_:\\-]", "_");
    }

    @Override public ParsingLoadable.Parser<HlsPlaylist> createPlaylistParser() {
        return wrap(delegate.createPlaylistParser());
    }

    @Override public ParsingLoadable.Parser<HlsPlaylist> createPlaylistParser(
            HlsMultivariantPlaylist master, HlsMediaPlaylist previous) {
        // Removing time from just video would desynchronize separate audio/subtitle playlists.
        // Preserve all tracks until a shared rendition timeline can be filtered atomically.
        if (!master.audios.isEmpty() || !master.subtitles.isEmpty()) {
            Log.i(TAG, "hlsFilter source=" + source + " reason=separate_renditions removedGroups=0");
            return delegate.createPlaylistParser(master, previous);
        }
        return wrap(delegate.createPlaylistParser(master, previous));
    }

    private ParsingLoadable.Parser<HlsPlaylist> wrap(ParsingLoadable.Parser<HlsPlaylist> parser) {
        return (uri, input) -> {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int count; (count = input.read(buffer)) != -1;) {
                checkOpen();
                bytes.write(buffer, 0, count);
                if (bytes.size() > 1024 * 1024) {
                    Log.i(TAG, "hlsFilter source=" + source + " reason=manifest_limit removedGroups=0");
                    return parser.parse(uri, new SequenceInputStream(
                            new ByteArrayInputStream(bytes.toByteArray()), input));
                }
            }
            String original = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            HlsAdFilter.Result result = prepare(uri.toString(), original);
            checkOpen();
            return parser.parse(uri, new ByteArrayInputStream(result.content.getBytes(StandardCharsets.UTF_8)));
        };
    }

    private HlsAdFilter.Result prepare(String uri, String original) throws IOException {
        // A VOD playlist may be reloaded by the player; do not repeat network probes for it.
        String key = uri + '\u0000' + original;
        synchronized (manifests) {
            HlsAdFilter.Result cached = manifests.get(key);
            if (cached != null) return cached;
        }
        long started = SystemClock.elapsedRealtime();
        HlsAdFilter.Analysis analysis = HlsAdFilter.analyze(original, uri);
        Map<String, Long> timestamps = Collections.emptyMap();
        if (analysis.reason == null) {
            beginProbeWait();
            try { timestamps = probe(analysis); }
            finally { endProbeWait(); }
        }
        checkOpen();
        HlsAdFilter.Result result = HlsAdFilter.filter(analysis, timestamps);
        synchronized (manifests) {
            if (manifests.size() >= 4) manifests.remove(manifests.keySet().iterator().next());
            manifests.put(key, result);
        }
        Log.i(TAG, "hlsFilter source=" + source + " groups=" + analysis.groups.size()
                + " probed=" + timestamps.size() + " removedGroups=" + result.removedGroups
                + " removedMs=" + result.removedMs + " reason=" + result.reason
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
        return result;
    }

    private Map<String, Long> probe(HlsAdFilter.Analysis analysis) throws IOException {
        Map<String, Future<Long>> pending = new LinkedHashMap<>();
        synchronized (probes) {
            checkOpen();
            for (HlsAdFilter.Group group : analysis.groups) {
                if (probes.size() >= 512 && !probes.containsKey(group.firstUri)) continue;
                Future<Long> task = probes.get(group.firstUri);
                if (task == null) {
                    String uri = group.firstUri;
                    task = workers.submit(() -> firstPts(uri));
                    probes.put(uri, task);
                }
                pending.put(group.firstUri, task);
            }
        }
        Map<String, Long> result = new HashMap<>();
        long deadline = SystemClock.elapsedRealtime() + PROBE_BUDGET_MS;
        try {
            while (!pending.isEmpty() && SystemClock.elapsedRealtime() < deadline) {
                checkOpen();
                for (java.util.Iterator<Map.Entry<String, Future<Long>>> it = pending.entrySet().iterator(); it.hasNext();) {
                    Map.Entry<String, Future<Long>> entry = it.next();
                    if (!entry.getValue().isDone()) continue;
                    try {
                        Long value = entry.getValue().get();
                        if (value != null) result.put(entry.getKey(), value);
                    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException ignored) { }
                    it.remove();
                }
                if (!pending.isEmpty()) TimeUnit.MILLISECONDS.sleep(25);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("HLS timestamp probing cancelled");
        } finally {
            // An unavailable group is unknown, never an advertisement. Bound work even on timeout.
            for (Future<Long> task : pending.values()) task.cancel(true);
        }
        return result;
    }

    private Long firstPts(String uri) {
        if (closed || Thread.currentThread().isInterrupted()) return null;
        DataSource upstream = data.createDataSource();
        try {
            upstream.open(new DataSpec.Builder().setUri(Uri.parse(uri)).setLength(PROBE_BYTES).build());
            byte[] prefix = new byte[PROBE_BYTES];
            int length = 0;
            while (length < prefix.length && !closed && !Thread.currentThread().isInterrupted()) {
                int count = upstream.read(prefix, length, prefix.length - length);
                if (count == C.RESULT_END_OF_INPUT) break;
                length += count;
            }
            return closed ? null : TsVideoPts.firstMillis(prefix, length);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        } finally {
            try { upstream.close(); } catch (IOException ignored) { }
        }
    }

    private void checkOpen() throws InterruptedIOException {
        if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("HLS filtering cancelled");
    }

    /** Intentional timestamp inspection must not be counted as a slow CDN by startup recovery. */
    public synchronized long preparationDelayMs() {
        return Math.min(PROBE_BUDGET_MS, completedProbeWait
                + (probingParsers == 0 ? 0 : SystemClock.elapsedRealtime() - probeWaitStarted));
    }

    private synchronized void beginProbeWait() {
        if (probingParsers++ == 0) probeWaitStarted = SystemClock.elapsedRealtime();
    }

    private synchronized void endProbeWait() {
        if (--probingParsers == 0) completedProbeWait += SystemClock.elapsedRealtime() - probeWaitStarted;
    }

    @Override public void close() {
        closed = true;
        synchronized (probes) {
            for (Future<Long> task : probes.values()) task.cancel(true);
        }
        workers.shutdownNow();
        synchronized (manifests) { manifests.clear(); }
    }
}
