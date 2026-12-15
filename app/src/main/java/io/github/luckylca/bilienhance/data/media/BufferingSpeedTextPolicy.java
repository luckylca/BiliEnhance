package io.github.luckylca.bilienhance.data.media;

/**
 * Rewrites the official buffering badge's speed figure with the throughput the proxy is really delivering.
 *
 * <p>The player measures its own reads, and for a loopback proxy route that measurement says nothing about what
 * the source is giving us - during a stall it sits at {@code 0KB/s} even while the proxy is downloading at full
 * speed, and during normal playback it can report loopback speed. The badge text is the official view's, so it is
 * kept and only its number is replaced.
 */
public final class BufferingSpeedTextPolicy {
    private BufferingSpeedTextPolicy() {}

    /** The badge the official player shows while it stalls. */
    public static boolean isBufferingText(CharSequence text) {
        if (!(text instanceof String) && text == null) return false;
        String value = text.toString();
        return value.startsWith("正在缓冲");
    }

    /** Only when we actually have a figure does the text change; otherwise the official value stands. */
    public static String rewrite(CharSequence original, long bytesPerSecond) {
        if (original == null || bytesPerSecond <= 0) return original == null ? "" : original.toString();
        String value = original.toString();
        if (!value.startsWith("正在缓冲")) return value;
        String prefix = "正在缓冲";
        String rest = value.substring(prefix.length());
        // Keep whatever separator the client used (…, ·, a space) and replace only the trailing figure.
        String separator = rest.isEmpty() ? "…" : rest.substring(0, 1);
        return prefix + separator + formatRate(bytesPerSecond);
    }

    public static String formatRate(long bytesPerSecond) {
        if (bytesPerSecond < 1024L) return bytesPerSecond + "B/s";
        double kilobytes = bytesPerSecond / 1024.0d;
        if (kilobytes < 1024.0d) return String.format(java.util.Locale.US, "%.0fKB/s", kilobytes);
        return String.format(java.util.Locale.US, "%.1fMB/s", kilobytes / 1024.0d);
    }
}
