package io.github.luckylca.bilienhance.data.media;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import java.util.HashMap;
import java.util.Map;

import static io.github.luckylca.bilienhance.data.media.CatalogEngineProtocol.*;

/** Media3 lives exclusively in :catalog. The host retains its own controls and renderer surface. */
@OptIn(markerClass = UnstableApi.class)
public final class CatalogEngineService extends Service {
    private static final String TAG = "BiliCacheFixEngine";
    private final Handler main = new Handler(Looper.getMainLooper(), this::receive);
    private final Messenger endpoint = new Messenger(main);
    private final Map<String, Session> sessions = new HashMap<>();

    /** Shared by the real engine and the opt-in transport comparison. */
    static DefaultHttpDataSource.Factory httpFactory(AuthorizedMediaProxy.RouteMedia media,
                                                      TransferListener transferListener) {
        return new DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(media.headers).setTransferListener(transferListener);
    }

    @Override public IBinder onBind(Intent intent) { return endpoint.getBinder(); }

    private boolean allowed(int uid) {
        if (uid == Process.myUid()) return true;
        String[] packages = getPackageManager().getPackagesForUid(uid);
        if (packages != null) for (String name : packages)
            if ("tv.danmaku.bili".equals(name)) return true;
        return false;
    }

    private boolean receive(Message message) {
        if (!allowed(message.sendingUid)) return true;
        Bundle data = message.getData();
        data.setClassLoader(Surface.class.getClassLoader());
        String id = data.getString("session", "");
        if (!id.matches("[0-9a-f]{32}") || data.getInt("version") != VERSION) return true;
        Session session = sessions.get(id);
        try {
            if (message.what == OPEN) {
                if (message.replyTo == null || session != null || sessions.size() >= 4) return true;
                // An existing unguessable route is the capability. Arbitrary origin URLs and
                // caller-supplied headers are never accepted by this service.
                AuthorizedMediaProxy.RouteMedia media = AuthorizedMediaProxy.playerMedia(
                        data.getString("route", ""), data.getString("format", ""));
                session = new Session(id, message.sendingUid, message.replyTo);
                sessions.put(id, session);
                session.open(media, data);
            } else if (session != null && session.uid == message.sendingUid
                    && message.replyTo != null
                    && session.callback.getBinder().equals(message.replyTo.getBinder())) {
                switch (message.what) {
                    case PLAY:
                        if (session.player.getPlaybackState() == Player.STATE_ENDED) session.player.seekTo(0);
                        session.player.play(); break;
                    case PAUSE: session.player.pause(); break;
                    case SEEK:
                        session.seekApplied = Math.max(session.seekApplied + 1, data.getLong("seek_serial"));
                        session.player.seekTo(Math.max(0, data.getLong("position")));
                        session.completeSeekWhenReady();
                        break;
                    case SPEED: session.player.setPlaybackSpeed(
                            Math.max(.25f, Math.min(5f, data.getFloat("speed", 1f)))); break;
                    case SURFACE: session.surface(data.getParcelable("surface")); break;
                    case VOLUME: session.player.setVolume(Math.max(0f,
                            Math.min(1f, data.getFloat("volume", 1f)))); break;
                    case RELEASE: session.close(); break;
                    default: break;
                }
                if (sessions.get(id) == session) session.send(SNAPSHOT);
            }
        } catch (Exception failure) {
            Log.i(TAG, "commandFailed operation=" + message.what + " type="
                    + failure.getClass().getSimpleName());
            if (session != null) { session.send(ERROR); session.close(); }
            else if (message.replyTo != null) {
                Message error = Message.obtain(null, ERROR);
                Bundle result = new Bundle(); result.putString("session", id);
                error.setData(result);
                try { message.replyTo.send(error); } catch (RemoteException ignored) {}
            }
        }
        return true;
    }

    private final class Session implements Player.Listener {
        final String id;
        final int uid;
        final Messenger callback;
        final IBinder.DeathRecipient death = () -> main.post(this::close);
        ExoPlayer player;
        Surface output;
        boolean prepared;
        boolean closed;
        boolean buffering;
        boolean frameRendered, frameSent;
        long frameRevision, seekApplied, seekCompleted;
        int errorCode, httpStatus;
        final MediaTransferRate transfer = new MediaTransferRate();
        long created = SystemClock.elapsedRealtime();
        final Runnable tick = new Runnable() {
            int count;
            @Override public void run() {
                if (closed) return;
                send(SNAPSHOT);
                if (++count % 40 == 0) Log.i(TAG, "engineClock positionMs="
                        + player.getCurrentPosition() + " bufferedMs=" + player.getBufferedPosition()
                        + " playing=" + player.isPlaying() + " state=" + player.getPlaybackState()
                        + " bytesPerSecond=" + transfer.bytesPerSecond(SystemClock.elapsedRealtime()));
                main.postDelayed(this, 250);
            }
        };

        Session(String id, int uid, Messenger callback) throws RemoteException {
            this.id = id; this.uid = uid; this.callback = callback;
            callback.getBinder().linkToDeath(death, 0);
        }

        void open(AuthorizedMediaProxy.RouteMedia media, Bundle data) {
            DefaultHttpDataSource.Factory http = httpFactory(media, new TransferListener() {
                        @Override public void onTransferInitializing(DataSource source, DataSpec spec, boolean network) {}
                        @Override public void onTransferStart(DataSource source, DataSpec spec, boolean network) {}
                        @Override public void onTransferEnd(DataSource source, DataSpec spec, boolean network) {}
                        @Override public void onBytesTransferred(DataSource source, DataSpec spec, boolean network, int count) {
                            if (network) transfer.record(SystemClock.elapsedRealtime(), count);
                        }
                    });
            player = new ExoPlayer.Builder(CatalogEngineService.this)
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(http))
                    .setLoadControl(new DefaultLoadControl.Builder()
                            .setBufferDurationsMs(30_000, 50_000, 1_000, 2_000)
                            .setBackBuffer(30_000, true).build())
                    .build();
            player.addListener(this);
            player.setAudioAttributes(new androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), false);
            // The official host owns audio focus and headset/noisy policy. Requesting focus
            // again under the module UID can make the host pause its own controls.
            surface(data.getParcelable("surface"));
            player.setPlaybackSpeed(Math.max(.25f, Math.min(5f, data.getFloat("speed", 1f))));
            player.setVolume(Math.max(0f, Math.min(1f, data.getFloat("volume", 1f))));
            MediaItem item = new MediaItem.Builder().setUri(media.url)
                    .setMimeType("m3u8".equals(data.getString("format"))
                            ? MimeTypes.APPLICATION_M3U8 : MimeTypes.VIDEO_MP4).build();
            player.setMediaItem(item, Math.max(0, data.getLong("position")));
            player.setPlayWhenReady(data.getBoolean("play"));
            player.prepare();
            main.post(tick);
            Log.i(TAG, "engineOpened format=" + data.getString("format")
                    + " surface=" + (output != null) + " positionMs=" + data.getLong("position"));
        }

        void surface(Surface next) {
            frameRendered = false; frameSent = false;
            if (player != null) player.setVideoSurface(next);
            if (output != null && output != next) output.release();
            output = next;
        }

        void send(int event) {
            if (closed) return;
            if (event != SNAPSHOT) Log.i(TAG, "engineEvent what=" + event);
            Message message = Message.obtain(null, event);
            Bundle data = new Bundle();
            data.putString("session", id);
            data.putInt("error_code", errorCode);
            data.putInt("http_status", httpStatus);
            if (player != null) {
                data.putBoolean("prepared", prepared);
                data.putLong("frame_revision", frameRevision);
                data.putLong("seek_applied", seekApplied);
                data.putLong("seek_completed", seekCompleted);
                data.putLong("position", Math.max(0, player.getCurrentPosition()));
                data.putLong("duration", Math.max(0, player.getDuration()));
                data.putLong("buffered", Math.max(0, player.getBufferedPosition()));
                data.putInt("state", player.getPlaybackState());
                data.putBoolean("playing", player.isPlaying());
                data.putFloat("speed", player.getPlaybackParameters().speed);
                data.putInt("width", player.getVideoSize().width);
                data.putInt("height", player.getVideoSize().height);
                data.putLong("at", SystemClock.elapsedRealtime());
                data.putLong("bytes_per_second", transfer.bytesPerSecond(SystemClock.elapsedRealtime()));
            }
            message.setData(data);
            try { callback.send(message); }
            catch (RemoteException gone) { close(); }
        }

        @Override public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY && !prepared) { prepared = true; send(PREPARED); }
            boolean nowBuffering = state == Player.STATE_BUFFERING;
            if (nowBuffering != buffering) { buffering = nowBuffering; send(BUFFERING); }
            sendFrameWhenPrepared();
            if (state == Player.STATE_ENDED) send(ENDED);
            send(SNAPSHOT);
        }
        @Override public void onRenderedFirstFrame() {
            frameRendered = true;
            // ExoPlayer also reports this after a seek. The official first-frame
            // listener initializes controls, so notify it once per output surface.
            sendFrameWhenPrepared();
            Log.i(TAG, "engineFirstFrame elapsedMs=" + (SystemClock.elapsedRealtime() - created));
        }
        void sendFrameWhenPrepared() {
            if (prepared && frameRendered && !frameSent) {
                frameSent = true; frameRevision++; send(FIRST_FRAME);
            }
        }
        @Override public void onEvents(Player player, Player.Events events) {
            completeSeekWhenReady();
        }
        void completeSeekWhenReady() {
            if (seekApplied > seekCompleted && player.getPlaybackState() == Player.STATE_READY) {
                seekCompleted = seekApplied; send(SEEK_COMPLETE);
            }
        }
        @Override public void onVideoSizeChanged(VideoSize size) { send(SIZE); }
        @Override public void onPlayerError(PlaybackException error) {
            Throwable cause = error;
            errorCode = error.errorCode;
            for (int i = 0; i < 12; i++) {
                if (cause instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                    httpStatus = ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) cause).responseCode;
                if (cause.getCause() == null || cause.getCause() == cause) break;
                cause = cause.getCause();
            }
            Log.i(TAG, "engineError code=" + error.errorCode + " http=" + httpStatus
                    + " type=" + cause.getClass().getSimpleName());
            send(ERROR);
        }
        void close() {
            if (closed) return;
            closed = true;
            sessions.remove(id, this);
            main.removeCallbacks(tick);
            callback.getBinder().unlinkToDeath(death, 0);
            if (player != null) { player.removeListener(this); player.release(); }
            if (output != null) { output.release(); output = null; }
            Log.i(TAG, "engineReleased");
        }
    }

    @Override public void onDestroy() {
        for (Session session : new java.util.ArrayList<>(sessions.values())) session.close();
        super.onDestroy();
    }
}
