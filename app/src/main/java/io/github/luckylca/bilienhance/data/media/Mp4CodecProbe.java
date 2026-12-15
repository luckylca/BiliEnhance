package io.github.luckylca.bilienhance.data.media;

import java.nio.charset.StandardCharsets;

/** Finds ISO-BMFF video sample-entry metadata without inspecting or storing media samples. */
final class Mp4CodecProbe {
    private Mp4CodecProbe() {}

    /** Locate the end of a top-level mdat that extends outside the opening sample. */
    static long indexSearchStart(byte[] data, long total) {
        int offset = 0;
        while (offset + 8 <= data.length) {
            long size = uint32(data, offset);
            int header = 8;
            if (size == 1L) {
                if (offset + 16 > data.length) return -1L;
                size = uint64(data, offset + 8);
                header = 16;
            }
            if (size < header || size > total - offset) return -1L;
            long end = offset + size;
            if (end > data.length) {
                boolean media = data[offset + 4] == 'm' && data[offset + 5] == 'd'
                        && data[offset + 6] == 'a' && data[offset + 7] == 't';
                return media && end < total ? end : -1L;
            }
            offset = (int) end;
        }
        return -1L;
    }

    static String detectVideoCodec(byte[] data) {
        if (data == null || data.length < 16) return "unknown";
        String codec = scanBoxes(data, 0, data.length, 0, false);
        if (!"unknown".equals(codec)) return codec;
        // A suffix range may begin inside mdat, before a trailing moov box. Find only the
        // literal top-level box type and then validate its declared size and children.
        for (int offset = 4; offset + 4 <= data.length; offset++) {
            if (data[offset] == 'm' && data[offset + 1] == 'o'
                    && data[offset + 2] == 'o' && data[offset + 3] == 'v') {
                codec = scanBoxes(data, offset - 4, data.length, 0, false);
                if (!"unknown".equals(codec)) return codec;
            }
        }
        return "unknown";
    }

    static long durationMs(byte[] data) {
        if (data == null || data.length < 16) return 0L;
        return scanDuration(data, 0, data.length, 0);
    }

    private static long scanDuration(byte[] data, int start, int end, int depth) {
        if (depth > 12) return 0L;
        int offset = start;
        while (offset + 8 <= end) {
            long size = uint32(data, offset);
            String type = new String(data, offset + 4, 4, StandardCharsets.US_ASCII);
            int header = 8;
            if (size == 1L) {
                if (offset + 16 > end) return 0L;
                size = uint64(data, offset + 8);
                header = 16;
            } else if (size == 0L) {
                size = end - offset;
            }
            if (size < header || size > Integer.MAX_VALUE) return 0L;
            long declaredEnd = offset + size;
            int boxEnd = (int) Math.min((long) end, declaredEnd);
            int body = offset + header;
            if ("mvhd".equals(type)) {
                long duration = mvhdDurationMs(data, body, boxEnd);
                if (duration > 0L) return duration;
            } else if (isContainer(type)) {
                int childStart = "meta".equals(type) ? body + 4 : body;
                long duration = scanDuration(data, childStart, boxEnd, depth + 1);
                if (duration > 0L) return duration;
            }
            if (declaredEnd > end) return 0L;
            offset = (int) declaredEnd;
        }
        return 0L;
    }

    private static long mvhdDurationMs(byte[] data, int body, int end) {
        if (body + 20 > end) return 0L;
        int version = data[body] & 0xff;
        long timescale;
        long duration;
        if (version == 0) {
            if (body + 20 > end) return 0L;
            timescale = uint32(data, body + 12);
            duration = uint32(data, body + 16);
        } else if (version == 1) {
            if (body + 32 > end) return 0L;
            timescale = uint32(data, body + 20);
            duration = uint64(data, body + 24);
        } else {
            return 0L;
        }
        if (timescale <= 0L || duration <= 0L || duration == Long.MAX_VALUE) return 0L;
        double milliseconds = (double) duration * 1000.0 / (double) timescale;
        return milliseconds > 0.0 && milliseconds <= 7L * 24L * 60L * 60L * 1000L
                ? Math.round(milliseconds) : 0L;
    }

    private static String scanBoxes(byte[] data, int start, int end, int depth,
            boolean sampleDescription) {
        if (depth > 12) return "unknown";
        int offset = start;
        while (offset + 8 <= end) {
            long size = uint32(data, offset);
            String type = new String(data, offset + 4, 4, StandardCharsets.US_ASCII);
            int header = 8;
            if (size == 1L) {
                if (offset + 16 > end) return "unknown";
                size = uint64(data, offset + 8);
                header = 16;
            } else if (size == 0L) {
                size = end - offset;
            }
            if (size < header) return "unknown";
            long declaredEnd = offset + size;
            int boxEnd = (int) Math.min((long) end, declaredEnd);
            int body = offset + header;
            if (sampleDescription) {
                String codec = codecForSampleEntry(type);
                if (!"unknown".equals(codec)) return codec;
            }
            if ("stsd".equals(type)) {
                String codec = scanBoxes(data, body + 8, boxEnd, depth + 1, true);
                if (!"unknown".equals(codec)) return codec;
            } else if (isContainer(type)) {
                int childStart = "meta".equals(type) ? body + 4 : body;
                String codec = scanBoxes(data, childStart, boxEnd, depth + 1, false);
                if (!"unknown".equals(codec)) return codec;
            }
            if (declaredEnd > end) return "unknown";
            offset = (int) declaredEnd;
        }
        return "unknown";
    }

    private static String codecForSampleEntry(String type) {
        switch (type) {
            case "avc1": case "avc3": return "h264";
            case "hvc1": case "hev1": return "h265";
            case "av01": return "av1";
            default: return "unknown";
        }
    }

    private static boolean isContainer(String type) {
        switch (type) {
            case "moov": case "trak": case "mdia": case "minf": case "stbl":
            case "edts": case "dinf": case "mvex": case "moof": case "traf":
            case "udta": case "meta":
                return true;
            default:
                return false;
        }
    }

    private static long uint32(byte[] data, int offset) {
        return ((long) (data[offset] & 0xff) << 24)
                | ((long) (data[offset + 1] & 0xff) << 16)
                | ((long) (data[offset + 2] & 0xff) << 8)
                | (long) (data[offset + 3] & 0xff);
    }

    private static long uint64(byte[] data, int offset) {
        long high = uint32(data, offset);
        long low = uint32(data, offset + 4);
        if (high > 0x7fffffffL) return Long.MAX_VALUE;
        return (high << 32) | low;
    }
}
