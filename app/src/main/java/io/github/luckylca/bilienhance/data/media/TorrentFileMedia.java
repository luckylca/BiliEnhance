package io.github.luckylca.bilienhance.data.media;

import android.os.CancellationSignal;

import org.libtorrent4j.FileStorage;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.concurrent.TimeUnit;

/** Serves the selected torrent file only after libtorrent verifies the corresponding pieces. */
final class TorrentFileMedia implements AutoCloseable {
    private static final long PIECE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(12);
    private final SessionManager session;
    private final TorrentHandle handle;
    private final File file;
    private final long fileOffset;
    private final int pieceLength;
    private final Runnable cleanup;
    final long size;
    final String mimeType;
    private volatile boolean closed;

    TorrentFileMedia(SessionManager session, TorrentHandle handle, TorrentInfo info,
            File directory, int fileIndex) throws IOException {
        this(session, handle, info, directory, fileIndex, null);
    }

    TorrentFileMedia(SessionManager session, TorrentHandle handle, TorrentInfo info,
            File directory, int fileIndex, Runnable cleanup) throws IOException {
        FileStorage files = info.files();
        if (fileIndex < 0 || fileIndex >= files.numFiles() || info.pieceLength() <= 0)
            throw new IOException("invalid torrent video file");
        File root = directory.getCanonicalFile();
        File selected = new File(root, files.filePath(fileIndex)).getCanonicalFile();
        String name = selected.getName().toLowerCase(java.util.Locale.ROOT);
        if (!selected.getPath().startsWith(root.getPath() + File.separator)
                || !(name.endsWith(".mp4") || name.endsWith(".mkv"))
                || files.fileSize(fileIndex) <= 0)
            throw new IOException("unsupported torrent video file");
        this.session = session;
        this.handle = handle;
        file = selected;
        fileOffset = files.fileOffset(fileIndex);
        pieceLength = info.pieceLength();
        this.cleanup = cleanup;
        size = files.fileSize(fileIndex);
        mimeType = name.endsWith(".mkv") ? "video/x-matroska" : "video/mp4";
    }

    void await(long filePosition) throws IOException {
        await(filePosition, null);
    }

    void await(long filePosition, CancellationSignal signal) throws IOException {
        int piece = (int) ((fileOffset + filePosition) / pieceLength);
        long timeout = System.nanoTime() + PIECE_TIMEOUT_NANOS;
        boolean requested = false;
        while (true) {
            if (signal != null) signal.throwIfCanceled();
            synchronized (this) {
                if (closed) throw new IOException("torrent route released");
                if (handle.havePiece(piece) && file.isFile()) return;
                if (!requested) {
                    handle.setPieceDeadline(piece, 0);
                    requested = true;
                }
            }
            if (System.nanoTime() - timeout >= 0) throw new IOException("torrent piece unavailable");
            try {
                Thread.sleep(30);
            } catch (InterruptedException aborted) {
                Thread.currentThread().interrupt();
                throw new IOException("torrent read interrupted", aborted);
            }
        }
    }

    void copy(long start, long length, OutputStream output, Runnable onProgress) throws IOException {
        if (start < 0 || length <= 0 || start > size - length)
            throw new IOException("torrent range outside file");
        await(start);
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            input.seek(start);
            byte[] buffer = new byte[32768];
            long position = start;
            long end = start + length;
            while (position < end) {
                await(position);
                long pieceRemaining = pieceLength - (fileOffset + position) % pieceLength;
                int count = (int) Math.min(buffer.length, Math.min(end - position, pieceRemaining));
                input.readFully(buffer, 0, count);
                output.write(buffer, 0, count);
                onProgress.run();
                position += count;
            }
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            session.remove(handle);
        } finally {
            if (cleanup != null) cleanup.run();
        }
    }
}
