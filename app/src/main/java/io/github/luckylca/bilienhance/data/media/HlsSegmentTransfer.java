package io.github.luckylca.bilienhance.data.media;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.Arrays;

/** Shares the bytes of one plain HLS segment between prefetch and the local player. */
final class HlsSegmentTransfer extends OutputStream {
    private static final int PREFIX_BYTES = 1024;
    private byte[] body;
    private int received;
    private String container = "";
    private boolean finished;

    synchronized void expect(int length) {
        if (!finished) body = new byte[length];
    }

    @Override public void write(int value) throws IOException {
        write(new byte[]{(byte) value}, 0, 1);
    }

    @Override public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
        if (finished || body == null || length > body.length - received)
            throw new IOException("unexpected HLS segment length");
        System.arraycopy(bytes, offset, body, received, length);
        received += length;
        if (container.isEmpty() && received >= PREFIX_BYTES) {
            container = MediaContainerPolicy.containerOf(Arrays.copyOf(body, PREFIX_BYTES));
            if (!HlsSegmentAcceptancePolicy.accepts(container, false))
                throw new IOException("unrecognized HLS segment");
        }
        notifyAll();
    }

    synchronized String awaitContainer() throws IOException {
        while (container.isEmpty() && !finished) awaitProgress();
        return HlsSegmentAcceptancePolicy.accepts(container, false) ? container : "";
    }

    synchronized int length() {
        return body.length;
    }

    synchronized byte[] completeBody() throws IOException {
        if (body == null || received != body.length || !HlsSegmentAcceptancePolicy.accepts(container, false))
            throw new IOException("incomplete HLS segment");
        return body;
    }

    void copyTo(OutputStream output, long[] bytesWritten) throws IOException {
        int copied = 0;
        while (copied < length()) {
            int available;
            synchronized (this) {
                while (received == copied && !finished) awaitProgress();
                available = received - copied;
            }
            if (available <= 0) throw new IOException("shared HLS segment ended early");
            output.write(body, copied, available);
            output.flush();
            copied += available;
            bytesWritten[0] = copied;
        }
    }

    synchronized void finish() {
        finished = true;
        notifyAll();
    }

    private void awaitProgress() throws IOException {
        try {
            wait();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("shared HLS segment interrupted");
        }
    }
}
