package io.github.luckylca.bilienhance.data.media;

/** Fit a decoded video inside the host without stretching or cropping it. */
public final class VideoViewport {
    private VideoViewport() {}
    public static int[] fit(int width, int height, int videoWidth, int videoHeight) {
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return null;
        double scale = Math.min((double) width / videoWidth, (double) height / videoHeight);
        return new int[]{Math.max(1, Math.min(width, (int) Math.round(videoWidth * scale))),
                Math.max(1, Math.min(height, (int) Math.round(videoHeight * scale)))};
    }
    public static int[] fitRect(int parentWidth, int parentHeight, int left, int top,
            int right, int bottom, int videoWidth, int videoHeight) {
        int l = Math.max(0, left), t = Math.max(0, top);
        int r = Math.min(parentWidth, right), b = Math.min(parentHeight, bottom);
        int[] size = fit(r - l, b - t, videoWidth, videoHeight);
        return size == null ? null : new int[]{l + (r - l - size[0]) / 2,
                t + (b - t - size[1]) / 2, size[0], size[1]};
    }
    public static int[] fitTransformed(int localWidth, int localHeight, int screenWidth,
            int screenHeight, int videoWidth, int videoHeight) {
        if (localWidth <= 0 || localHeight <= 0) return null;
        int[] visible = fit(screenWidth, screenHeight, videoWidth, videoHeight);
        if (visible == null) return null;
        return new int[]{Math.max(1, Math.min(localWidth,
                (int) Math.round((double) visible[0] * localWidth / screenWidth))),
                Math.max(1, Math.min(localHeight,
                (int) Math.round((double) visible[1] * localHeight / screenHeight)))};
    }
}
