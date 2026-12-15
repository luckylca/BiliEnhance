package io.github.luckylca.bilienhance.data.media;

import android.os.CancellationSignal;
import android.os.SystemClock;

import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.AnnounceEntry;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Semaphore;

/** Owns the selected release's peer session and its temporary download directory. */
public final class AnimekoTorrentPlayback {
    private static final int MAX_METADATA = 2 * 1024 * 1024;
    private static final long MAX_FILE_BYTES = 4L * 1024 * 1024 * 1024;
    private static final Semaphore SESSIONS = new Semaphore(2);

    private AnimekoTorrentPlayback() {}

    public static Route open(File cache, AnimekoBtSource.Release release, int episode,
            CancellationSignal signal) throws IOException {
        if (!SESSIONS.tryAcquire()) throw new IOException("BT playback busy");
        File directory = null;
        SessionManager session = null;
        TorrentFileMedia media = null;
        boolean transferred = false;
        try {
            signal.throwIfCanceled();
            directory = Files.createTempDirectory(cache.toPath(), "animeko-bt-").toFile();
            SettingsPack settings = new SettingsPack().listenInterfaces("0.0.0.0:0")
                    .connectionsLimit(32).uploadRateLimit(256 * 1024);
            settings.setEnableLsd(false);
            session = new SessionManager();
            session.start(new SessionParams(settings));
            AddTorrentParams magnet = release.resource.startsWith("magnet:")
                    ? AddTorrentParams.parseMagnetUri(release.resource) : null;
            byte[] metadata = magnet == null
                    ? AnimekoBtSource.fetch(URI.create(release.resource), MAX_METADATA, signal)
                    : session.fetchMagnet(release.resource, 24, directory);
            signal.throwIfCanceled();
            if (metadata == null || metadata.length == 0 || metadata.length > MAX_METADATA)
                throw new IOException("BT metadata unavailable");
            android.util.Log.i("BiliCacheFixTorrent", "btMetadataReady source=" + release.sourceId);
            TorrentInfo info = new TorrentInfo(metadata);
            if (!info.isValid() || info.numFiles() < 1 || info.numFiles() > 256)
                throw new IOException("BT metadata invalid");
            int selected = selectFile(info.files(), episode, directory, release);
            long fileBytes = info.files().fileSize(selected);
            if (fileBytes <= 0 || fileBytes > MAX_FILE_BYTES
                    || fileBytes + 128L * 1024 * 1024 > directory.getUsableSpace())
                throw new IOException("BT video exceeds available storage limit");
            Priority[] priorities = new Priority[info.numFiles()];
            Arrays.fill(priorities, Priority.IGNORE);
            priorities[selected] = Priority.DEFAULT;
            session.download(info, directory, null, priorities,
                    magnet == null ? null : magnet.peers(), TorrentFlags.SEQUENTIAL_DOWNLOAD);
            TorrentHandle handle = awaitHandle(session, info, signal);
            if (magnet != null) {
                for (String tracker : magnet.getTrackers())
                    handle.addTracker(new AnnounceEntry(tracker));
            }
            handle.resume();
            File sessionDirectory = directory;
            SessionManager startedSession = session;
            media = new TorrentFileMedia(session, handle, info, directory, selected,
                    () -> stop(startedSession, sessionDirectory));
            // Fail in the source picker if peers never supply the opening piece.
            try {
                media.await(0, signal);
            } catch (IOException unavailable) {
                throw new IOException("BT opening piece unavailable", unavailable);
            }
            signal.throwIfCanceled();
            String url = AuthorizedMediaProxy.createTorrentRoute(media);
            transferred = true;
            return new Route(url, media.size);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("BT release metadata invalid", invalid);
        } finally {
            if (!transferred) {
                if (media != null) media.close();
                else stop(session, directory);
            }
        }
    }

    private static TorrentHandle awaitHandle(SessionManager session, TorrentInfo info,
            CancellationSignal signal) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + 3000L;
        do {
            signal.throwIfCanceled();
            TorrentHandle handle = session.find(info.infoHash());
            if (handle != null && handle.isValid()) return handle;
            try {
                Thread.sleep(30L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("BT session interrupted", interrupted);
            }
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IOException("BT download did not start");
    }

    private static int selectFile(FileStorage files, int episode, File directory,
            AnimekoBtSource.Release release)
            throws IOException {
        java.util.Map<Integer, String> videos = new java.util.LinkedHashMap<>();
        File root = directory.getCanonicalFile();
        for (int index = 0; index < files.numFiles(); index++) {
            File file = new File(root, files.filePath(index)).getCanonicalFile();
            if (!file.toPath().startsWith(root.toPath()) || file.equals(root)
                    || files.fileFlags(index).and_(FileStorage.FLAG_SYMLINK).non_zero())
                throw new IOException("BT file path invalid");
            String name = file.getName().toLowerCase(Locale.ROOT);
            if (!(name.endsWith(".mp4") || name.endsWith(".mkv")) || files.fileSize(index) <= 0)
                continue;
            videos.put(index, name);
        }
        if (videos.size() == 1 && !release.batch) return videos.keySet().iterator().next();
        for (String title : new String[]{release.episodeTitle, release.originalEpisodeTitle}) {
            String normalized = AnimekoJsonApiAdapter.normalizeName(title);
            if (normalized.length() < 2) continue;
            int match = uniqueVideo(videos,
                    name -> AnimekoJsonApiAdapter.normalizeName(name).contains(normalized));
            if (match >= 0) return match;
        }
        for (int number : new int[]{release.seriesNumber, release.localNumber, episode}) {
            if (number <= 0) continue;
            int match = uniqueVideo(videos, name -> AnimekoBtSource.matchesFileEpisode(name, number));
            if (match >= 0) return match;
        }
        throw new IOException("BT release has no unique video for this episode");
    }

    private static int uniqueVideo(java.util.Map<Integer, String> videos,
            java.util.function.Predicate<String> matches) {
        int result = -1;
        for (java.util.Map.Entry<Integer, String> video : videos.entrySet()) {
            if (!matches.test(video.getValue())) continue;
            if (result >= 0) return -1;
            result = video.getKey();
        }
        return result;
    }

    private static void stop(SessionManager session, File directory) {
        try {
            if (session != null) session.stop();
        } finally {
            try {
                if (directory != null) {
                    try (java.util.stream.Stream<java.nio.file.Path> paths = Files.walk(directory.toPath())) {
                        paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                            try { Files.deleteIfExists(path); } catch (IOException ignored) { }
                        });
                    }
                }
            } catch (IOException ignored) {
            } finally {
                SESSIONS.release();
            }
        }
    }

    public static final class Route {
        public final String url;
        public final long bytes;

        Route(String url, long bytes) {
            this.url = url;
            this.bytes = bytes;
        }
    }
}
