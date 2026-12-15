package io.github.luckylca.bilienhance;

import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import io.github.luckylca.bilienhance.data.media.VideoViewport;
import de.robv.android.xposed.XposedBridge;

/** Resize only the exact video SurfaceView. Official controls/danmaku retain full bounds. */
final class NativeVideoViewport implements AutoCloseable {
    private final View root;
    private final View.OnLayoutChangeListener listener = (v, l, t, r, b, ol, ot, or, ob) -> apply();
    private Surface surface;
    private int videoWidth, videoHeight;
    private SurfaceView target;
    private ViewGroup.LayoutParams original;
    private View parent;
    private boolean probeLogged;
    private float scaleX, scaleY, translationX, translationY;
    private android.graphics.Rect displayRect;

    NativeVideoViewport(View root) {
        this.root = root;
        root.addOnLayoutChangeListener(listener);
    }

    void update(Surface surface, int width, int height, android.graphics.Rect displayRect) {
        this.surface = surface; videoWidth = width; videoHeight = height;
        this.displayRect = displayRect == null ? null : new android.graphics.Rect(displayRect);
        apply();
    }

    private void apply() {
        if (surface == null || videoWidth <= 0 || videoHeight <= 0) return;
        SurfaceView next = find(root, surface);
        if (next == null && root.getRootView() != root) next = find(root.getRootView(), surface);
        if (next == null || !(next.getParent() instanceof FrameLayout)) {
            if (!probeLogged) {
                probeLogged = true;
                XposedBridge.log("BiliCacheFix/Media3Kernel: kernelViewportUnavailable root="
                        + root.getClass().getSimpleName() + " matched=" + (next != null)
                        + " parent=" + (next == null || next.getParent() == null ? "none"
                        : next.getParent().getClass().getName()));
            }
            return;
        }
        if (target != next) {
            restore(); target = next; original = target.getLayoutParams();
            scaleX = target.getScaleX(); scaleY = target.getScaleY();
            translationX = target.getTranslationX(); translationY = target.getTranslationY();
            parent = (View) target.getParent(); parent.addOnLayoutChangeListener(listener);
        }
        android.graphics.Rect screen = new android.graphics.Rect();
        if (!parent.getGlobalVisibleRect(screen)) return;
        int[] size = VideoViewport.fitTransformed(parent.getWidth(), parent.getHeight(),
                screen.width(), screen.height(), videoWidth, videoHeight);
        if (size == null) return;
        FrameLayout.LayoutParams current = (FrameLayout.LayoutParams) target.getLayoutParams();
        int left = (parent.getWidth() - size[0]) / 2, top = (parent.getHeight() - size[1]) / 2;
        int gravity = Gravity.CENTER;
        if (displayRect != null && !displayRect.isEmpty()) {
            int[] bounds = VideoViewport.fitRect(parent.getWidth(), parent.getHeight(),
                    displayRect.left, displayRect.top, displayRect.right, displayRect.bottom,
                    videoWidth, videoHeight);
            if (bounds == null) return;
            left = bounds[0]; top = bounds[1]; size = new int[]{bounds[2], bounds[3]};
            gravity = Gravity.TOP | Gravity.LEFT;
        }
        boolean laidOut = target.getWidth() == size[0] && target.getHeight() == size[1]
                && target.getLeft() == left && target.getTop() == top
                && target.getScaleX() == 1f && target.getScaleY() == 1f
                && target.getTranslationX() == 0f && target.getTranslationY() == 0f;
        if (current.width == size[0] && current.height == size[1]
                && current.gravity == gravity && laidOut) return;
        FrameLayout.LayoutParams fit = new FrameLayout.LayoutParams(current);
        fit.width = size[0]; fit.height = size[1]; fit.gravity = gravity;
        fit.leftMargin = gravity == Gravity.CENTER ? 0 : left;
        fit.topMargin = gravity == Gravity.CENTER ? 0 : top;
        fit.rightMargin = fit.bottomMargin = 0;
        if (current.width != size[0] || current.height != size[1] || current.gravity != gravity
                || current.leftMargin != fit.leftMargin || current.topMargin != fit.topMargin)
            target.setLayoutParams(fit);
        target.setScaleX(1f); target.setScaleY(1f);
        target.setTranslationX(0f); target.setTranslationY(0f);
        target.layout(left, top, left + size[0], top + size[1]);
        XposedBridge.log("BiliCacheFix/Media3Kernel: kernelViewport width=" + size[0] + " height=" + size[1]
                + " parent=" + parent.getWidth() + "x" + parent.getHeight()
                + " screen=" + screen.width() + "x" + screen.height() + " left=" + left + " top=" + top);
    }

    private static SurfaceView find(View view, Surface surface) {
        if (view instanceof SurfaceView && ((SurfaceView) view).getHolder().getSurface() == surface)
            return (SurfaceView) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                SurfaceView match = find(group.getChildAt(i), surface);
                if (match != null) return match;
            }
        }
        return null;
    }

    private void restore() {
        if (parent != null) parent.removeOnLayoutChangeListener(listener);
        if (target != null && original != null) {
            target.setScaleX(scaleX); target.setScaleY(scaleY);
            target.setTranslationX(translationX); target.setTranslationY(translationY);
            target.setLayoutParams(original);
        }
        parent = null; target = null; original = null;
    }

    @Override public void close() { root.removeOnLayoutChangeListener(listener); restore(); }
}
