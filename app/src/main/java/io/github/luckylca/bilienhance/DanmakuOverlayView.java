package io.github.luckylca.bilienhance;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

import java.util.ArrayDeque;
import java.util.List;

import io.github.luckylca.bilienhance.data.danmaku.DanmakuOverlayLayout;
import io.github.luckylca.bilienhance.data.danmaku.ThirdPartyDanmaku;

/**
 * Draws the lab player's danmaku over the video surface.
 *
 * <p>The lab used to report samples only in a status line, so "is the danmaku actually drawn" could not be
 * answered from a screenshot. This view draws the same rows the timeline dispatched, using a pure layout
 * policy so the same position always produces the same picture.
 */
public final class DanmakuOverlayView extends View {
    private static final int MAX_ACTIVE = 64;
    private static final int LANES = 8;
    /** Exact colour used by the diagnostic mode; not a danmaku colour. */
    static final int PROBE_COLOR = 0xFFFF00FF;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** One row plus the position it was handed over at, so a late row still gets its travel. */
    private static final class Active {
        final ThirdPartyDanmaku item;
        final long arrivalMs;

        Active(ThirdPartyDanmaku item, long arrivalMs) {
            this.item = item;
            this.arrivalMs = arrivalMs;
        }
    }

    private final ArrayDeque<Active> active = new ArrayDeque<>();
    private long positionMs;
    /**
     * Diagnostic mode: draw every item in one exact colour.
     *
     * <p>Pixel checks against real video are scene-dependent - bright scenes defeat any "white text"
     * count, which experiment 271 recorded. One exact colour makes "did our overlay paint" a definite
     * answer instead of a guess.
     */
    private boolean probeColorMode;

    void setProbeColorMode(boolean enabled) {
        probeColorMode = enabled;
        invalidate();
    }
    private float textSizePx;
    private float laneHeightPx;

    public DanmakuOverlayView(Context context) {
        super(context);
        textSizePx = 18f * getResources().getDisplayMetrics().scaledDensity;
        laneHeightPx = textSizePx * 1.6f;
        fill.setTextSize(textSizePx);
        outline.setTextSize(textSizePx);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(textSizePx * 0.14f);
        outline.setColor(Color.BLACK);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
    }

    /** Add rows the timeline just dispatched; older rows are dropped when the buffer is full. */
    public void submit(List<ThirdPartyDanmaku> items) {
        if (items == null || items.isEmpty()) return;
        for (ThirdPartyDanmaku item : items) {
            if (item == null || item.text == null || item.text.isEmpty()) continue;
            active.addLast(new Active(item, positionMs));
            while (active.size() > MAX_ACTIVE) active.removeFirst();
        }
        invalidate();
    }

    public void setPosition(long positionMs) {
        this.positionMs = positionMs;
        invalidate();
    }

    public void clear() {
        active.clear();
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int drawn = 0;
        lastPainted = 0;
        if (active.isEmpty()) { logDraw(0, 0); return; }
        float width = getWidth();
        if (width <= 0f) return;
        float travel = width + 240f;
        int fixedTop = 0;
        int fixedBottom = 0;
        for (Active entry : active) {
            ThirdPartyDanmaku item = entry.item;
            float y;
            float x;
            if (DanmakuOverlayLayout.isFixedBand(item)) {
                long current = positionMs - Math.max(0L, entry.arrivalMs - item.playTimeMillis);
                if (!DanmakuOverlayLayout.isFixedVisible(item, current)) continue;
                boolean top = "TOP".equals(item.location.name());
                y = textSizePx + (top ? fixedTop++ : fixedBottom++) * laneHeightPx
                        + (top ? 0f : getHeight() - textSizePx * 3f);
                x = Math.max(8f, (width - fill.measureText(item.text)) / 2f);
            } else {
                float progress = DanmakuOverlayLayout.progressOf(
                        item.playTimeMillis, entry.arrivalMs, positionMs);
                if (progress < 0f) continue;
                int lane = DanmakuOverlayLayout.laneOf(item, LANES);
                y = textSizePx * 2f + lane * laneHeightPx;
                if (y > getHeight() - textSizePx) continue;
                x = width - progress * travel;
            }
            drawn++;
            fill.setColor(probeColorMode ? PROBE_COLOR
                    : 0xFF000000 | (item.nativeRgbColor() & 0xFFFFFF));
            canvas.drawText(item.text, x, y, outline);
            canvas.drawText(item.text, x, y, fill);
        }
        lastPainted = drawn;
        logDraw(drawn, active.size());
    }

    /** Bounded, content-free: how many rows this overlay painted, never the text itself. */
    private void logDraw(int drawn, int activeCount) {
        long now = System.currentTimeMillis();
        if (now - lastDrawLogMs < 2_000L) return;
        lastDrawLogMs = now;
        android.util.Log.i("BCFLabOverlay", "danmakuOverlayDrawn painted=" + drawn
                + " active=" + activeCount + " w=" + getWidth() + " h=" + getHeight()
                + " positionMs=" + positionMs + " probe=" + probeColorMode);
    }

    private long lastDrawLogMs;
    private int lastPainted;

    /** Rows actually painted by the most recent draw pass - the overlay's own evidence that it drew. */
    int lastPainted() {
        return lastPainted;
    }

    int activeCount() {
        return active.size();
    }
}
