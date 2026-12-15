package io.github.luckylca.bilienhance.data.media;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;

import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.CatalogProvider;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static io.github.luckylca.bilienhance.data.media.CatalogEngineProtocol.*;

/** The real isolated Media3 process, Binder commands and an entirely local PCM fixture. */
public final class CatalogEngineDeviceTest {
    @Test public void rejectsOriginUrlInsteadOfOpaqueCatalogCapability() throws Exception {
        try (Client client = new Client()) {
            Bundle data = new Bundle(); data.putString("route", "https://example.invalid/media.mp4");
            data.putString("format", "mp4"); client.send(OPEN, data);
            assertNotNull(client.await(ERROR, 3_000));
        }
    }

    @Test public void remoteClockPauseSeekSpeedAndCallbackOwnership() throws Exception {
        try (Origin origin = new Origin(); Client client = new Client(); Client intruder = new Client()) {
            Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
            Bundle args = new Bundle();
            args.putString("provider", "animeko"); args.putString("kind", "episode");
            args.putString("remote_key", "engine-fixture"); args.putString("subject_remote_key", "engine-fixture");
            args.putString("source_key", "animeko-source:css1:2k-dongman");
            args.putString("format", "mp4"); args.putString("url", origin.url());
            args.putString("request_id", UUID.randomUUID().toString());
            Bundle begun = context.getContentResolver().call(CatalogProvider.CONTENT_URI,
                    CatalogProvider.METHOD_BEGIN, "animeko", args);
            assertTrue(begun.getBoolean("ok"));
            Bundle route = context.getContentResolver().call(CatalogProvider.CONTENT_URI,
                    CatalogProvider.METHOD_CREATE_MEDIA_PROXY, "animeko", args);
            assertTrue(route.getBoolean("ok"));
            Bundle open = new Bundle(); open.putString("route", route.getString("playback_url"));
            open.putString("format", "mp4"); client.send(OPEN, open);
            Bundle ready = client.await(PREPARED, 8_000);
            assertNotNull("real Media3 must prepare local media", ready);
            assertTrue("readiness must survive in periodic snapshots", ready.getBoolean("prepared"));
            client.send(PLAY, null);
            Bundle advancing = client.awaitPosition(700, 5_000);
            assertNotNull("remote engine must advance", advancing);
            // A second reply Binder, even under the same allowed UID, cannot seek this session.
            intruder.id = client.id;
            Bundle badSeek = new Bundle(); badSeek.putLong("position", 20_000);
            intruder.send(SEEK, badSeek);
            client.send(PAUSE, null);
            Bundle paused = client.awaitStopped(3_000);
            assertNotNull(paused);
            long position = paused.getLong("position");
            long until = android.os.SystemClock.elapsedRealtime() + 1_000;
            while (android.os.SystemClock.elapsedRealtime() < until) {
                Bundle sample = client.await(SNAPSHOT, 1_000);
                if (sample != null) assertTrue(Math.abs(sample.getLong("position") - position) < 120);
            }
            assertTrue("unowned seek must be ignored", position < 10_000);
            Bundle seek = new Bundle(); seek.putLong("position", 5_000);
            seek.putLong("seek_serial", 1); client.send(SEEK, seek);
            Bundle settled = client.await(SEEK_COMPLETE, 3_000);
            assertNotNull(settled);
            assertEquals(1, settled.getLong("seek_applied"));
            assertEquals(1, settled.getLong("seek_completed"));
            assertEquals(5_000, settled.getLong("position"), 120);
            assertFalse("a paused seek must not resume playback", settled.getBoolean("playing"));
            long pausedSeekUntil = android.os.SystemClock.elapsedRealtime() + 750;
            while (android.os.SystemClock.elapsedRealtime() < pausedSeekUntil) {
                Bundle sample = client.await(SNAPSHOT, 1_000);
                if (sample != null && sample.getLong("seek_applied") == 1) {
                    assertTrue(sample.getBoolean("prepared"));
                    assertEquals(1, sample.getLong("seek_completed"));
                    assertEquals(5_000, sample.getLong("position"), 120);
                    assertFalse(sample.getBoolean("playing"));
                }
            }
            seek.putLong("seek_serial", 2); client.send(SEEK, seek);
            Bundle unchangedSeek = client.await(SEEK_COMPLETE, 3_000);
            assertNotNull("seeking to the same paused position must still finish", unchangedSeek);
            assertEquals(2, unchangedSeek.getLong("seek_completed"));
            assertFalse(unchangedSeek.getBoolean("playing"));
            Bundle speed = new Bundle(); speed.putFloat("speed", 2f); client.send(SPEED, speed);
            client.send(PLAY, null);
            Bundle fast = client.awaitPosition(6_500, 4_000);
            assertNotNull(fast); assertEquals(2f, fast.getFloat("speed"), .01f);
            assertTrue("Media3 must read origin itself", origin.bytes > 44);
            Bundle end = new Bundle(); end.putLong("position", 29_800); client.send(SEEK, end);
            assertNotNull("seek near end must reach completion", client.await(ENDED, 3_000));
            client.events.clear(); client.send(PLAY, null);
            long replayDeadline = android.os.SystemClock.elapsedRealtime() + 3_000;
            Bundle replay = null;
            while (android.os.SystemClock.elapsedRealtime() < replayDeadline) {
                Bundle sample = client.await(SNAPSHOT, 1_000);
                if (sample != null && sample.getBoolean("playing")
                        && sample.getLong("position") > 0 && sample.getLong("position") < 5_000) {
                    replay = sample; break;
                }
            }
            assertNotNull("official start after completion must replay the same item", replay);
        }
    }

    private static final class Client implements AutoCloseable, ServiceConnection {
        final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final CountDownLatch connected = new CountDownLatch(1);
        final LinkedBlockingQueue<Message> events = new LinkedBlockingQueue<>();
        final Messenger callback = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            Message copy = Message.obtain(); copy.copyFrom(message); events.offer(copy); return true;
        }));
        Messenger service;
        String id = UUID.randomUUID().toString().replace("-", "");
        Client() throws Exception {
            assertTrue(context.bindService(new Intent(context, CatalogEngineService.class), this, Context.BIND_AUTO_CREATE));
            assertTrue(connected.await(3, TimeUnit.SECONDS));
        }
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = new Messenger(binder); connected.countDown();
        }
        @Override public void onServiceDisconnected(ComponentName name) {}
        void send(int command, Bundle data) throws Exception {
            Bundle payload = data == null ? new Bundle() : new Bundle(data);
            payload.putString("session", id); payload.putInt("version", VERSION);
            Message message = Message.obtain(null, command); message.replyTo = callback;
            message.setData(payload); service.send(message);
        }
        Bundle await(int event, long timeout) throws Exception {
            long end = android.os.SystemClock.elapsedRealtime() + timeout;
            while (android.os.SystemClock.elapsedRealtime() < end) {
                Message message = events.poll(Math.max(1, end - android.os.SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
                if (message == null) return null;
                if (message.what == event) return message.getData();
            }
            return null;
        }
        Bundle awaitPosition(long target, long timeout) throws Exception {
            long end = android.os.SystemClock.elapsedRealtime() + timeout;
            while (android.os.SystemClock.elapsedRealtime() < end) {
                Bundle sample = await(SNAPSHOT, end - android.os.SystemClock.elapsedRealtime());
                if (sample != null && sample.getLong("position") >= target) return sample;
            }
            return null;
        }
        Bundle awaitStopped(long timeout) throws Exception {
            events.clear();
            long end = android.os.SystemClock.elapsedRealtime() + timeout;
            while (android.os.SystemClock.elapsedRealtime() < end) {
                Bundle sample = await(SNAPSHOT, end - android.os.SystemClock.elapsedRealtime());
                if (sample != null && !sample.getBoolean("playing")) return sample;
            }
            return null;
        }
        @Override public void close() throws Exception {
            if (service != null) send(RELEASE, null);
            context.unbindService(this);
        }
    }

    private static final class Origin implements AutoCloseable {
        final ServerSocket socket = new ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
        final byte[] wave = new byte[44 + 8_000 * 2 * 30];
        volatile boolean closed;
        volatile long bytes;
        Origin() throws Exception {
            ByteBuffer header = ByteBuffer.wrap(wave).order(ByteOrder.LITTLE_ENDIAN);
            header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(wave.length - 8)
                    .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                    .putShort((short) 1).putShort((short) 1).putInt(8_000).putInt(16_000)
                    .putShort((short) 2).putShort((short) 16)
                    .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(wave.length - 44);
            Thread thread = new Thread(() -> {
                while (!closed) try { serve(socket.accept()); } catch (Exception ignored) {}
            }, "engine-local-fixture"); thread.setDaemon(true); thread.start();
        }
        String url() { return "http://127.0.0.1:" + socket.getLocalPort() + "/tone.wav"; }
        void serve(Socket client) throws Exception {
            try (Socket active = client) {
                active.setSoTimeout(3_000);
                InputStream input = active.getInputStream(); ByteArrayOutputStream request = new ByteArrayOutputStream();
                int value; while ((value = input.read()) >= 0) {
                    request.write(value);
                    if (request.toString("US-ASCII").endsWith("\r\n\r\n")) break;
                    if (request.size() > 8192) return;
                }
                String text = request.toString("US-ASCII");
                java.util.regex.Matcher range = java.util.regex.Pattern.compile("(?i)Range: bytes=(\\d+)-").matcher(text);
                int start = range.find() ? Math.min(wave.length - 1, Integer.parseInt(range.group(1))) : 0;
                String head = "HTTP/1.1 " + (start > 0 ? "206 Partial Content" : "200 OK")
                        + "\r\nContent-Type: audio/wav\r\nContent-Length: " + (wave.length - start)
                        + "\r\nAccept-Ranges: bytes\r\nConnection: close\r\n"
                        + (start > 0 ? "Content-Range: bytes " + start + "-" + (wave.length - 1) + "/" + wave.length + "\r\n" : "") + "\r\n";
                active.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
                active.getOutputStream().write(wave, start, wave.length - start);
                bytes += wave.length - start;
            }
        }
        @Override public void close() throws Exception { closed = true; socket.close(); }
    }
}
