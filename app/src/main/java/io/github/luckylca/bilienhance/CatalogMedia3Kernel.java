package io.github.luckylca.bilienhance;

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
import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceHolder;
import io.github.luckylca.bilienhance.data.media.RemotePlaybackEvents;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import static io.github.luckylca.bilienhance.data.media.CatalogEngineProtocol.*;

/** Exact-item adapter: retain the official PlayerCore/controls, render with remote Media3. */
final class CatalogMedia3Kernel {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<Object, RemoteSession> PLAYERS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, RemoteSession> ITEMS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final String RESUME = "bcf.media3.start";
    private static final String VIEWPORT = "bcf.media3.viewport";
    private static final String ADAPTER = "bcf.media3.adapter";

    static void rememberStart(Object officialItem, long position) {
        if (officialItem == null) return;
        try {
            Object item = XposedHelpers.callMethod(officialItem, "realMediaItem");
            XposedHelpers.setAdditionalInstanceField(item, RESUME, Math.max(0, position));
        } catch (Throwable ignored) {}
    }

    static void install(ClassLoader loader) {
        if (!INSTALLED.compareAndSet(false, true)) return;
        java.util.List<XC_MethodHook.Unhook> hooks = new java.util.ArrayList<>();
        try {
            Class<?> item = XposedHelpers.findClass("tv.danmaku.ijk.media.player.IjkMediaPlayerItem", loader);
            Class<?> player = XposedHelpers.findClass("tv.danmaku.ijk.media.player.IjkMediaPlayer", loader);
            for (String method : new String[]{"setIjkMediaPlayerItem", "replaceCurrentItem"})
                hooks.add(XposedHelpers.findAndHookMethod(player, method, item, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        Bundle media = NativeCatalogPlaybackBridge.media3Item(param.args[0]);
                        RemoteSession old = PLAYERS.get(param.thisObject);
                        if (media == null) {
                            if (old != null) { old.close(); PLAYERS.remove(param.thisObject); }
                            return;
                        }
                        if (old != null) old.close();
                        RemoteSession next = new RemoteSession(param.thisObject, param.args[0], media);
                        if (old != null) {
                            next.speed = old.speed; next.volume = old.volume;
                            next.pauseRequested = old.pauseRequested; next.wantsPlay = old.wantsPlay;
                        }
                        PLAYERS.put(param.thisObject, next);
                        ITEMS.put(param.args[0], next);
                        XposedHelpers.setObjectField(param.thisObject, "mItem", param.args[0]);
                        XposedHelpers.setBooleanField(param.thisObject, "isPrepared", false);
                        param.setResult(null);
                        if ("replaceCurrentItem".equals(param.method.getName())) {
                            next.wantsPlay = old == null || old.wantsPlay; next.prepare();
                        }
                        log("kernelItemBound format=" + media.getString("format"));
                    }
                }));
            hooks.add(XposedHelpers.findAndHookMethod(item, "start", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (NativeCatalogPlaybackBridge.media3Item(param.thisObject) != null)
                        param.setResult(null); // Do not start the old demuxer in parallel.
                }
            }));
            for (String getter : new String[]{"getItemError", "getPlayerError", "getPlayPosition", "getPlayableDuration"})
                hooks.add(XposedHelpers.findAndHookMethod(item, getter, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        RemoteSession session = ITEMS.get(param.thisObject);
                        if (session == null || session.closed) return;
                        if (getter.equals("getPlayPosition")) param.setResult(session.currentPosition());
                        else if (getter.equals("getPlayableDuration")) param.setResult(session.buffered);
                        else param.setResult(session.failed ? -1004L : 0L);
                    }
                }));
            for (Method method : player.getDeclaredMethods()) {
                String name = method.getName();
                if (!handled(name)) continue;
                hooks.add(XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        RemoteSession session = PLAYERS.get(param.thisObject);
                        if (session == null || session.closed) return;
                        if (name.equals("release") || name.equals("syncRelease")
                                || name.equals("reset") || name.equals("syncReset")
                                || name.equals("removeIjkMediaPlayerItem")) {
                            session.close(); PLAYERS.remove(param.thisObject);
                            // The unused official binder/thread still needs normal teardown.
                            return;
                        }
                        if (session.handle(name, param)) return;
                    }
                }));
            }
            hooks.add(XposedHelpers.findAndHookMethod(
                    "tv.danmaku.videoplayer.coreV2.adapter.ijk.IjkMediaPlayAdapter", loader,
                    "setMediaItem", XposedHelpers.findClass("tv.danmaku.videoplayer.coreV2.MediaItem", loader),
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object player = XposedHelpers.getObjectField(param.thisObject, "a");
                                if (player != null) XposedHelpers.setAdditionalInstanceField(player,
                                        ADAPTER, new WeakReference<>(param.thisObject));
                            } catch (Throwable ignored) {}
                        }
                    }));
            hooks.add(XposedHelpers.findAndHookMethod(
                    "tv.danmaku.videoplayer.coreV2.adapter.ijk.IjkMediaPlayAdapter", loader,
                    "setDisplayViewPort", android.graphics.Rect.class, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object player = XposedHelpers.getObjectField(param.thisObject, "a");
                                if (player == null || !(param.args[0] instanceof android.graphics.Rect)) return;
                                android.graphics.Rect rect = new android.graphics.Rect((android.graphics.Rect) param.args[0]);
                                XposedHelpers.setAdditionalInstanceField(player, VIEWPORT, rect);
                                RemoteSession session = PLAYERS.get(player);
                                if (session != null && !session.closed) {
                                    session.displayRect = rect;
                                    if (session.viewport != null) session.viewport.update(session.surface,
                                            session.width, session.height, rect);
                                    log("kernelDisplayRect left=" + rect.left + " top=" + rect.top
                                            + " width=" + rect.width() + " height=" + rect.height());
                                }
                            } catch (Throwable ignored) {}
                        }
                    }));
            log("kernelHooksInstalled backend=isolatedMedia3");
        } catch (Throwable error) {
            for (XC_MethodHook.Unhook hook : hooks) hook.unhook();
            INSTALLED.set(false);
            log("kernelHooksFailed type=" + error.getClass().getSimpleName());
        }
    }

    private static boolean handled(String name) {
        return java.util.Arrays.asList("prepareAsync", "start", "pause", "stop", "seekTo",
                "setSurface", "setDisplay", "setSpeed", "setVolume", "getCurrentPosition",
                "getRealCurrentPosition", "getDuration", "isPlaying", "isPlayable", "isRunning",
                "getVideoWidth", "getVideoHeight", "getVideoSarNum", "getVideoSarDen",
                "getVideoCachedDuration", "getAudioCachedDuration", "getSpeed", "getPlayerErrorCode",
                "getJavaErrorCode", "getNativeErrorCode", "getPlayerPropertyLong", "release",
                "syncRelease", "reset", "syncReset", "removeIjkMediaPlayerItem").contains(name);
    }

    static void closeRoute(String route) {
        synchronized (PLAYERS) {
            for (RemoteSession session : PLAYERS.values())
                if (route.equals(session.media.getString("detail_route"))) session.close();
        }
    }

    static boolean supportsProvider(String provider) { return INSTALLED.get() && "animeko".equals(provider); }
    static boolean ownsActiveItem(Object item) {
        RemoteSession session = ITEMS.get(item);
        Object player = session == null ? null : session.official.get();
        return session != null && !session.closed && player != null && PLAYERS.get(player) == session;
    }
    static boolean hasAdvanced(Object item) {
        RemoteSession session = ITEMS.get(item);
        return session != null && !session.closed && session.advanced;
    }
    static boolean isPaused(Object item) {
        RemoteSession session = ITEMS.get(item);
        return session != null && !session.closed && session.pauseRequested;
    }

    static String playbackStatus(String route, String url) {
        synchronized (PLAYERS) {
            for (RemoteSession session : PLAYERS.values())
                if (!session.closed && route.equals(session.media.getString("detail_route"))
                        && url.equals(session.media.getString("route"))) {
                    if (session.failed) return "播放失败" + (session.httpStatus > 0
                            ? "（HTTP " + session.httpStatus + "）" : "");
                    if (session.pauseRequested) return "已暂停";
                    if (!session.prepared) return "正在准备播放";
                    if (session.state == 2) return "正在缓冲";
                    if (session.state == 4) return "本集播放结束";
                    return session.playing ? "正在播放" : "等待播放";
                }
        }
        return "";
    }
    static boolean isPausedRoute(String route, String mediaUrl) {
        synchronized (PLAYERS) {
            for (RemoteSession session : PLAYERS.values())
                if (!session.closed && route.equals(session.media.getString("detail_route"))
                        && mediaUrl.equals(session.media.getString("route"))) return session.pauseRequested;
        }
        return false;
    }

    static long[] transferStats(String route) {
        synchronized (PLAYERS) {
            for (RemoteSession session : PLAYERS.values())
                if (!session.closed && route.equals(session.media.getString("route")))
                    return new long[]{session.buffered, session.bytesPerSecond};
        }
        return null;
    }

    static void onRecoveryExhausted(Object item) {
        RemoteSession session = ITEMS.get(item);
        if (session != null && session.failed && !session.closed) {
            Object player = session.official.get();
            if (player != null) XposedHelpers.callMethod(player, "notifyOnError", 1, -1004);
        }
    }

    private static final class RemoteSession implements ServiceConnection {
        final WeakReference<Object> official;
        final Bundle media;
        final String id = UUID.randomUUID().toString().replace("-", "");
        final Context context;
        final Messenger callback = new Messenger(new Handler(Looper.getMainLooper()) {
            @Override public void handleMessage(Message message) { event(message); }
        });
        Messenger remote;
        boolean bound, opened;
        volatile boolean closed, running, prepared, wantsPlay, failed, playing, advanced, pauseRequested;
        Surface surface;
        volatile long position, duration, buffered, sampleAt, bytesPerSecond;
        int width, height, state;
        volatile float speed = 1f, volume = 1f;
        NativeVideoViewport viewport;
        final RemotePlaybackEvents events = new RemotePlaybackEvents();
        boolean preservingPause;
        int officialState = -1;
        int httpStatus;
        android.graphics.Rect displayRect;

        RemoteSession(Object player, Object item, Bundle media) {
            this.official = new WeakReference<>(player); this.media = media;
            context = ((Context) XposedHelpers.getObjectField(player, "mContext")).getApplicationContext();
            duration = media.getLong("duration");
            Object start = XposedHelpers.getAdditionalInstanceField(item, RESUME);
            position = start instanceof Number ? ((Number) start).longValue() : media.getLong("position");
            surface = (Surface) XposedHelpers.getObjectField(player, "mDisplaySurface");
            Object rect = XposedHelpers.getAdditionalInstanceField(player, VIEWPORT);
            if (rect instanceof android.graphics.Rect) displayRect = new android.graphics.Rect((android.graphics.Rect) rect);
        }

        void prepare() {
            running = true;
            Object player = official.get();
            if (player != null) {
                Object item = XposedHelpers.getObjectField(player, "mItem");
                NativeCatalogPlaybackBridge.onMedia3ItemStarted(item);
            }
            MAIN.post(() -> {
                if (closed || bound) return;
                Intent intent = new Intent().setComponent(new ComponentName("io.github.luckylca.bilienhance",
                        "io.github.luckylca.bilienhance.data.media.CatalogEngineService"));
                try {
                    bound = context.bindService(intent, this, Context.BIND_AUTO_CREATE);
                    if (!bound) fail();
                } catch (Throwable unavailable) { fail(); }
            });
        }

        Bundle payload() {
            Bundle data = new Bundle();
            data.putInt("version", VERSION); data.putString("session", id);
            return data;
        }

        void send(int command, Bundle extra) {
            MAIN.post(() -> {
                if (closed || remote == null || !opened) return;
                Message message = Message.obtain(null, command);
                Bundle data = payload(); if (extra != null) data.putAll(extra);
                message.setData(data); message.replyTo = callback;
                try { remote.send(message); } catch (Exception disconnected) { fail(); }
                if (command != SURFACE && command != VOLUME)
                    log("kernelCommand op=" + command + " positionMs=" + position + " speed=" + speed);
            });
        }

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (closed) return;
            remote = new Messenger(binder);
            Message message = Message.obtain(null, OPEN);
            Bundle data = payload(); data.putAll(media);
            data.putParcelable("surface", surface);
            data.putLong("position", position); data.putBoolean("play", wantsPlay);
            data.putFloat("speed", speed); data.putFloat("volume", volume);
            message.setData(data); message.replyTo = callback;
            try { remote.send(message); opened = true; }
            catch (Exception disconnected) { fail(); }
        }
        @Override public void onServiceDisconnected(ComponentName name) { remote = null; fail(); }
        @Override public void onBindingDied(ComponentName name) { remote = null; fail(); }
        @Override public void onNullBinding(ComponentName name) { fail(); }

        long currentPosition() {
            long delta = playing && wantsPlay && !pauseRequested
                    ? Math.min(750, Math.max(0, SystemClock.elapsedRealtime() - sampleAt)) : 0;
            long value = position + (long) (delta * speed);
            return duration > 0 ? Math.min(duration, value) : value;
        }

        boolean handle(String name, XC_MethodHook.MethodHookParam param) {
            Bundle extra = new Bundle(); Object result = null;
            switch (name) {
                case "prepareAsync": prepare(); break;
                case "start":
                    if (preservingPause) break;
                    running = true; pauseRequested = false; wantsPlay = true; send(PLAY, null);
                    break;
                case "pause":
                    position = currentPosition();
                    pauseRequested = true;
                    playing = false; wantsPlay = false;
                    send(PAUSE, null); break;
                case "stop": running = false; wantsPlay = false; playing = false; send(PAUSE, null); break;
                case "seekTo":
                    position = Math.max(0, ((Number) param.args[0]).longValue());
                    sampleAt = SystemClock.elapsedRealtime();
                    extra.putLong("position", position);
                    extra.putLong("seek_serial", events.requestSeek()); send(SEEK, extra); break;
                case "setSpeed":
                    position = currentPosition(); sampleAt = SystemClock.elapsedRealtime();
                    speed = ((Number) param.args[0]).floatValue();
                    extra.putFloat("speed", speed); send(SPEED, extra); break;
                case "setVolume":
                    volume = ((Number) param.args[0]).floatValue();
                    if (param.args.length == 2) volume = (volume + ((Number) param.args[1]).floatValue()) / 2;
                    extra.putFloat("volume", volume); send(VOLUME, extra); break;
                case "setSurface": case "setDisplay":
                    surface = name.equals("setSurface") ? (Surface) param.args[0]
                            : param.args[0] == null ? null : ((SurfaceHolder) param.args[0]).getSurface();
                    XposedHelpers.setObjectField(param.thisObject, "mDisplaySurface", surface);
                    extra.putParcelable("surface", surface); send(SURFACE, extra); break;
                case "getCurrentPosition": case "getRealCurrentPosition": result = currentPosition(); break;
                case "getDuration": result = duration; break;
                case "getSpeed": result = speed; break;
                case "isPlaying": result = wantsPlay && prepared && state != 4; break;
                case "isPlayable": result = prepared; break;
                case "isRunning": result = running; break;
                case "getVideoWidth": result = width; break;
                case "getVideoHeight": result = height; break;
                case "getVideoSarNum": case "getVideoSarDen": result = 1; break;
                case "getVideoCachedDuration": case "getAudioCachedDuration":
                    result = Math.max(0, buffered - currentPosition()); break;
                case "getPlayerErrorCode": case "getJavaErrorCode": case "getNativeErrorCode": result = 0L; break;
                case "getPlayerPropertyLong": return false;
                default: return false;
            }
            param.setResult(result); return true;
        }

        boolean event(Message message) {
            Bundle data = message.getData();
            if (closed || !id.equals(data.getString("session"))) return true;
            Object player = official.get();
            if (player == null || PLAYERS.get(player) != this) { close(); return true; }
            if (message.what == ERROR) {
                httpStatus = data.getInt("http_status");
                fail(); return true;
            }
            if (!events.accepts(data.getLong("seek_applied"))) return true;
            long updated = data.getLong("position", position);
            // A seek/start-position jump and a rendered paused frame are not progress.
            if (prepared && playing && data.getBoolean("playing") && updated > position
                    && updated - position <= Math.max(1000, (long) (speed * 1500))) advanced = true;
            position = updated;
            if (data.getLong("duration") > 0) duration = data.getLong("duration");
            buffered = data.getLong("buffered"); playing = data.getBoolean("playing");
            bytesPerSecond = data.getLong("bytes_per_second");
            sampleAt = SystemClock.elapsedRealtime(); state = data.getInt("state");
            speed = data.getFloat("speed", speed);
            width = data.getInt("width", width); height = data.getInt("height", height);
            int notifications = events.observe(data.getBoolean("prepared"),
                    data.getLong("frame_revision"), state, data.getLong("seek_completed"));
            preservingPause = pauseRequested;
            try {
                // Layout is optional. A failed view adjustment must not drop playback events.
                try {
                    if (viewport == null) {
                        android.view.View root = NativeCatalogPlaybackBridge.media3Root(media.getString("detail_route"));
                        if (root != null) viewport = new NativeVideoViewport(root);
                    }
                    if (viewport != null) viewport.update(surface, width, height, displayRect);
                } catch (Throwable unavailable) { log("kernelViewportUpdateFailed"); }
                if ((notifications & RemotePlaybackEvents.PREPARED) != 0) {
                        prepared = true;
                        XposedHelpers.setBooleanField(player, "isPrepared", true);
                        XposedHelpers.callMethod(player, "notifyOnPrepared");
                        if (closed || PLAYERS.get(player) != this) return true;
                        log("kernelPrepared durationMs=" + duration);
                }
                int nextOfficialState = RemotePlaybackEvents.officialState(running, prepared, state,
                        wantsPlay && !pauseRequested);
                if (nextOfficialState != officialState) {
                    XposedHelpers.callMethod(player, "notifyOnInfo", 10105, nextOfficialState, new Bundle());
                    officialState = nextOfficialState;
                    log("kernelOfficialState state=" + nextOfficialState);
                }
                if ((notifications & (RemotePlaybackEvents.BUFFER_START | RemotePlaybackEvents.BUFFER_END)) != 0) {
                    boolean buffering = (notifications & RemotePlaybackEvents.BUFFER_START) != 0;
                    XposedHelpers.callMethod(player, "notifyOnInfo", buffering ? 701 : 702, 0, new Bundle());
                    log("kernelBufferingChanged buffering=" + buffering + " paused=" + pauseRequested);
                }
                if ((notifications & RemotePlaybackEvents.FRAME) != 0) {
                        Object reference = XposedHelpers.getAdditionalInstanceField(player, ADAPTER);
                        Object adapter = reference instanceof WeakReference ? ((WeakReference<?>) reference).get() : null;
                        if (adapter != null) {
                            Object listener = XposedHelpers.getObjectField(adapter, "h");
                            if (listener != null) {
                                XposedHelpers.callMethod(listener, "onFirstFrame");
                                log("kernelOfficialFirstFrameNotified");
                            }
                        }
                        XposedHelpers.callMethod(player, "notifyOnInfo", 3, 0, new Bundle());
                        log("kernelFirstFrame");
                }
                if ((notifications & (RemotePlaybackEvents.PREPARED | RemotePlaybackEvents.FRAME)) != 0)
                    NativeCatalogPlaybackBridge.onMedia3Prepared(media.getString("detail_route"));
                if (message.what == SIZE)
                    XposedHelpers.callMethod(player, "notifyOnVideoSizeChanged", width, height, 1, 1);
                if ((notifications & RemotePlaybackEvents.SEEK) != 0) {
                    XposedHelpers.callMethod(player, "notifyOnSeekComplete");
                    log("kernelSeekCompleted positionMs=" + position);
                }
                if (message.what == ENDED) XposedHelpers.callMethod(player, "notifyOnCompletion");
                if (closed || PLAYERS.get(player) != this) return true;
                if (duration > 0) XposedHelpers.callMethod(player, "notifyOnBufferingUpdate",
                        (int) Math.min(100, buffered * 100 / duration));
                XposedHelpers.callMethod(player, "notifyOnPlayerClockChangedListener",
                        playing && wantsPlay ? speed : 0f, currentPosition());
            } catch (Throwable incompatible) {
                log("kernelEventFailed event=" + message.what + " type=" + incompatible.getClass().getSimpleName());
            } finally {
                if (preservingPause && notifications != 0 && !closed && PLAYERS.get(player) == this) {
                    try {
                        Object listener = XposedHelpers.getObjectField(player, "mOnPreparedListener");
                        Object context = XposedHelpers.getObjectField(listener, "a");
                        XposedHelpers.callMethod(context, "pause");
                    } catch (Throwable unavailable) { log("kernelPausedControlsRestoreUnavailable"); }
                }
                preservingPause = false;
            }
            return true;
        }

        void fail() {
            if (closed || failed) return;
            failed = true;
            playing = false;
            Object player = official.get();
            if (player != null) try {
                // Preserve the official play intent while the existing bounded recovery
                // chooses another exact-episode source. A paused user is still protected.
                XposedHelpers.callMethod(player, "notifyOnInfo", 701, 0, new Bundle());
            } catch (Throwable ignored) {}
            log("kernelDisconnectedOrError");
        }

        void close() {
            if (closed) return;
            closed = true; playing = false;
            MAIN.post(() -> {
                if (viewport != null) { viewport.close(); viewport = null; }
                if (remote != null && opened) try {
                    Message message = Message.obtain(null, RELEASE);
                    message.setData(payload()); message.replyTo = callback; remote.send(message);
                } catch (Exception ignored) {}
                remote = null;
                if (bound) try { context.unbindService(this); } catch (Exception ignored) {}
                bound = false;
            });
            log("kernelSessionClosed");
        }
    }

    private static void log(String message) {
        XposedBridge.log("BiliCacheFix/Media3Kernel: " + message);
        if (BuildConfig.DEBUG) android.util.Log.i("BiliCacheFixEngine", "host " + message);
    }
}
