package io.github.luckylca.bilienhance.data.danmaku;

import java.util.Map;
import java.util.WeakHashMap;

/** A toggle may consume only the visibility call of its own layer and episode. */
public final class DanmakuVisibilityIntents {
    private static final long MAX_AGE_MS = 600L;
    private final Map<Object, Intent> layers = new WeakHashMap<>();

    public synchronized void record(Object layer, String selection, boolean visible, long nowMs) {
        if (layer != null && selection != null && !selection.isEmpty())
            layers.put(layer, new Intent(selection, visible, nowMs));
    }

    public synchronized Boolean consume(Object layer, String selection, long nowMs) {
        Intent intent = layers.remove(layer);
        if (intent == null || !intent.selection.equals(selection)
                || nowMs < intent.atMs || nowMs - intent.atMs > MAX_AGE_MS) return null;
        return intent.visible;
    }

    private static final class Intent {
        final String selection;
        final boolean visible;
        final long atMs;
        Intent(String selection, boolean visible, long atMs) {
            this.selection = selection;
            this.visible = visible;
            this.atMs = atMs;
        }
    }
}
