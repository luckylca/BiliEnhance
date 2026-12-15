package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.CancellationSignal;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TcpEndpoint;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class TorrentRangeDeviceTest {
    private static final String FIXTURE = "big-buck-bunny.mp4";
    private static final int PIECE_LENGTH = 32 * 1024;
    private static final String SOURCE = "https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/"
            + "Big_Buck_Bunny_720_10s_1MB.mp4";
    private static final String SHA256 = "18b99ec25f32f6bd2223aa54e4b5632533328bf5cc81c283eba7604c42649f75";

    @Test public void productionMagnetRouteUsesSelectedPeerAndCleansUp() throws Exception {
        File cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        File seed = Files.createTempDirectory(cache.toPath(), "torrent-magnet-seed-").toFile();
        SessionManager seeder = new SessionManager();
        String route = null;
        try {
            byte[] media = licensedFixture(cache);
            Files.write(new File(seed, FIXTURE).toPath(), media);
            TorrentInfo info = new TorrentInfo(torrentFor(media));
            seeder.start(loopbackConfig());
            seeder.download(info, seed);
            TorrentHandle handle = find(seeder, info);
            long deadline = SystemClock.elapsedRealtime() + 10000;
            while (!handle.status().isSeeding() && SystemClock.elapsedRealtime() < deadline)
                Thread.sleep(50);
            assertTrue(handle.status().isSeeding());
            String magnet = "magnet:?xt=urn:btih:" + info.infoHash().toHex()
                    + "&x.pe=127.0.0.1:" + seeder.swig().listen_port();
            AnimekoTorrentPlayback.Route opened = AnimekoTorrentPlayback.open(cache,
                    new AnimekoBtSource.Release("fixture", "Fixture", FIXTURE, magnet, 1),
                    1, new CancellationSignal());
            route = opened.url;
            assertEquals(media.length, opened.bytes);
            assertArrayEquals(Arrays.copyOfRange(media, 600000, 632001),
                    range(route, "bytes=600000-632000", 206));
            assertTrue(AuthorizedMediaProxy.releaseTorrentRoute(route));
            assertEquals(0, range(route, "bytes=0-9", 404).length);
            route = null;
        } finally {
            if (route != null) AuthorizedMediaProxy.releaseTorrentRoute(route);
            seeder.stop();
            Files.deleteIfExists(new File(seed, FIXTURE).toPath());
            Files.deleteIfExists(seed.toPath());
        }
    }

    @Test public void loopbackPeerServesVerifiedPiecesAndPlayerSeeks() throws Exception {
        File cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        File root = Files.createTempDirectory(cache.toPath(), "torrent-fixture-").toFile();
        File seed = new File(root, "seed");
        File download = new File(root, "download");
        assertTrue(seed.mkdir());
        assertTrue(download.mkdir());
        SessionManager seeder = new SessionManager();
        SessionManager leecher = new SessionManager();
        String route = null;
        MediaPlayer player = null;
        ImageReader output = null;
        HandlerThread outputThread = null;
        try {
            byte[] media = licensedFixture(cache);
            Files.write(new File(seed, FIXTURE).toPath(), media);
            TorrentInfo info = new TorrentInfo(torrentFor(media));
            assertTrue(info.isValid());
            seeder.start(loopbackConfig());
            leecher.start(loopbackConfig());
            seeder.download(info, seed);
            leecher.download(info, download);
            TorrentHandle seedHandle = find(seeder, info);
            TorrentHandle receiver = find(leecher, info);
            long deadline = SystemClock.elapsedRealtime() + 10000;
            while (!seedHandle.status().isSeeding() && SystemClock.elapsedRealtime() < deadline)
                Thread.sleep(50);
            assertTrue("fixture seeder must finish verifying its file", seedHandle.status().isSeeding());
            int seedPort = seeder.swig().listen_port();
            assertTrue(seedPort > 0);
            receiver.swig().connect_peer(new TcpEndpoint("127.0.0.1", seedPort).swig());
            route = AuthorizedMediaProxy.createLicensedTestTorrentRoute(
                    new TorrentFileMedia(leecher, receiver, info, download, 0));

            assertArrayEquals(Arrays.copyOfRange(media, 600000, 632001),
                    range(route, "bytes=600000-632000", 206));
            assertArrayEquals(Arrays.copyOfRange(media, media.length - 256, media.length),
                    range(route, "bytes=-256", 206));
            assertEquals(0, range(route, "bytes=" + media.length + "-", 416).length);

            player = new MediaPlayer();
            CountDownLatch prepared = new CountDownLatch(1);
            CountDownLatch seeked = new CountDownLatch(1);
            CountDownLatch frame = new CountDownLatch(1);
            outputThread = new HandlerThread("torrent-fixture-frames");
            outputThread.start();
            output = ImageReader.newInstance(1280, 720, ImageFormat.PRIVATE, 3);
            output.setOnImageAvailableListener(reader -> {
                try (Image image = reader.acquireLatestImage()) {
                    if (image != null) frame.countDown();
                }
            }, new Handler(outputThread.getLooper()));
            player.setSurface(output.getSurface());
            player.setOnPreparedListener(ignored -> prepared.countDown());
            player.setOnSeekCompleteListener(ignored -> seeked.countDown());
            player.setDataSource(route);
            player.prepareAsync();
            assertTrue("player did not prepare", prepared.await(15, TimeUnit.SECONDS));
            assertTrue(player.getDuration() >= 9000);
            player.start();
            assertTrue("player did not output a video frame", frame.await(5, TimeUnit.SECONDS));
            long playbackDeadline = SystemClock.elapsedRealtime() + 5000;
            while (player.getCurrentPosition() < 300 && SystemClock.elapsedRealtime() < playbackDeadline)
                Thread.sleep(50);
            assertTrue("player clock did not advance", player.getCurrentPosition() >= 300);
            player.seekTo(6500, MediaPlayer.SEEK_CLOSEST);
            assertTrue("player did not complete seek", seeked.await(10, TimeUnit.SECONDS));
            assertTrue("player did not reach seek target", player.getCurrentPosition() >= 6000);

            player.release();
            player = null;
            assertTrue(AuthorizedMediaProxy.releaseRoute(route));
            assertEquals(0, range(route, "bytes=0-9", 404).length);
            route = null;
        } finally {
            if (player != null) player.release();
            if (output != null) output.close();
            if (outputThread != null) outputThread.quitSafely();
            if (route != null) AuthorizedMediaProxy.releaseRoute(route);
            leecher.stop();
            seeder.stop();
            File[] seeded = seed.listFiles();
            if (seeded != null) for (File file : seeded) Files.deleteIfExists(file.toPath());
            File[] received = download.listFiles();
            if (received != null) for (File file : received) Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(seed.toPath());
            Files.deleteIfExists(download.toPath());
            Files.deleteIfExists(root.toPath());
        }
    }

    private static SessionParams loopbackConfig() {
        SettingsPack settings = new SettingsPack().listenInterfaces("127.0.0.1:0");
        settings.setEnableDht(false);
        settings.setEnableLsd(false);
        return new SessionParams(settings);
    }

    private static TorrentHandle find(SessionManager session, TorrentInfo info) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 5000;
        do {
            TorrentHandle handle = session.find(info.infoHash());
            if (handle != null && handle.isValid()) return handle;
            Thread.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IOException("local torrent not registered");
    }

    private static byte[] licensedFixture(File cache) throws Exception {
        File file = new File(cache, FIXTURE);
        byte[] bytes;
        if (file.isFile()) {
            bytes = Files.readAllBytes(file.toPath());
        } else {
            HttpURLConnection connection = (HttpURLConnection) new URL(SOURCE).openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(8000);
            try (InputStream from = connection.getInputStream()) {
                bytes = read(from);
            } finally {
                connection.disconnect();
            }
        }
        StringBuilder hash = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes))
            hash.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        assertEquals(SHA256, hash.toString());
        return bytes;
    }

    private static byte[] torrentFor(byte[] media) throws Exception {
        ByteArrayOutputStream pieces = new ByteArrayOutputStream();
        MessageDigest sha = MessageDigest.getInstance("SHA-1");
        for (int start = 0; start < media.length; start += PIECE_LENGTH) {
            sha.update(media, start, Math.min(PIECE_LENGTH, media.length - start));
            pieces.write(sha.digest());
        }
        ByteArrayOutputStream torrent = new ByteArrayOutputStream();
        String prefix = "d4:infod6:lengthi" + media.length + "e4:name" + FIXTURE.length() + ":"
                + FIXTURE + "12:piece lengthi" + PIECE_LENGTH + "e6:pieces" + pieces.size() + ":";
        torrent.write(prefix.getBytes(StandardCharsets.US_ASCII));
        pieces.writeTo(torrent);
        torrent.write("ee".getBytes(StandardCharsets.US_ASCII));
        return torrent.toByteArray();
    }

    private static byte[] range(String route, String header, int expectedStatus) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(route).openConnection();
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Range", header);
        try {
            assertEquals(header, expectedStatus, connection.getResponseCode());
            if (expectedStatus != 206) return new byte[0];
            try (InputStream from = connection.getInputStream()) {
                return read(from);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] read(InputStream from) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = from.read(buffer)) >= 0) {
            if (out.size() + count > 2 * 1024 * 1024) throw new IOException("fixture too large");
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }
}
