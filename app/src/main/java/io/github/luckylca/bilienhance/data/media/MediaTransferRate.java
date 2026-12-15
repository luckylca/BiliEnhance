package io.github.luckylca.bilienhance.data.media;

/** Content-free four-second transfer window; idle and future buckets never count. */
public final class MediaTransferRate {
    private final long[] seconds = {-1, -1, -1, -1};
    private final long[] bytes = new long[4];
    private long firstAt = -1;
    public synchronized void record(long now, int count) {
        if (now < 0 || count <= 0) return;
        if (firstAt < 0 || now < firstAt) firstAt = now;
        long second = now / 1000;
        int slot = (int) (second % 4);
        if (seconds[slot] != second) { seconds[slot] = second; bytes[slot] = 0; }
        bytes[slot] += count;
    }
    public synchronized long bytesPerSecond(long now) {
        if (firstAt < 0 || now < firstAt) return 0;
        long current = now / 1000, total = 0;
        for (int i = 0; i < 4; i++)
            if (seconds[i] >= 0 && seconds[i] <= current && seconds[i] > current - 4) total += bytes[i];
        return total * 1000 / Math.max(1000, Math.min(4000, now - firstAt));
    }
}
