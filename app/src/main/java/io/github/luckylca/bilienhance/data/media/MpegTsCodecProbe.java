package io.github.luckylca.bilienhance.data.media;

/** Reads only MPEG-TS PSI tables to identify the video codec; it does not retain media bytes. */
final class MpegTsCodecProbe {
    private static final int PACKET_SIZE = 188;
    private MpegTsCodecProbe() {}

    static String detectVideoCodec(byte[] data) {
        if (data == null || data.length < PACKET_SIZE * 2) return "unknown";
        int syncOffset = findSyncOffset(data);
        if (syncOffset < 0) return "unknown";
        int pmtPid = -1;
        for (int packet = syncOffset; packet + PACKET_SIZE <= data.length;
             packet += PACKET_SIZE) {
            int pid = packetPid(data, packet);
            if (pid != 0) continue;
            int section = sectionOffset(data, packet);
            if (section < 0 || (data[section] & 0xff) != 0x00) continue;
            int sectionEnd = sectionEnd(data, section);
            if (sectionEnd < 0) continue;
            for (int entry = section + 8; entry + 4 <= sectionEnd - 4; entry += 4) {
                int program = ((data[entry] & 0xff) << 8) | (data[entry + 1] & 0xff);
                if (program != 0) {
                    pmtPid = ((data[entry + 2] & 0x1f) << 8)
                            | (data[entry + 3] & 0xff);
                    break;
                }
            }
            if (pmtPid >= 0) break;
        }
        if (pmtPid < 0) return "unknown";

        for (int packet = syncOffset; packet + PACKET_SIZE <= data.length;
             packet += PACKET_SIZE) {
            if (packetPid(data, packet) != pmtPid) continue;
            int section = sectionOffset(data, packet);
            if (section < 0 || (data[section] & 0xff) != 0x02) continue;
            int sectionEnd = sectionEnd(data, section);
            if (sectionEnd < 0 || section + 12 > sectionEnd - 4) continue;
            int programInfoLength = ((data[section + 10] & 0x0f) << 8)
                    | (data[section + 11] & 0xff);
            int entry = section + 12 + programInfoLength;
            while (entry + 5 <= sectionEnd - 4) {
                int streamType = data[entry] & 0xff;
                if (streamType == 0x1b) return "h264";
                if (streamType == 0x24) return "h265";
                int infoLength = ((data[entry + 3] & 0x0f) << 8)
                        | (data[entry + 4] & 0xff);
                entry += 5 + infoLength;
            }
        }
        return "unknown";
    }

    private static int findSyncOffset(byte[] data) {
        int max = Math.min(PACKET_SIZE, data.length - PACKET_SIZE * 2);
        for (int offset = 0; offset <= max; offset++) {
            if ((data[offset] & 0xff) == 0x47
                    && (data[offset + PACKET_SIZE] & 0xff) == 0x47
                    && (data[offset + PACKET_SIZE * 2] & 0xff) == 0x47) return offset;
        }
        return -1;
    }

    private static int packetPid(byte[] data, int packet) {
        if ((data[packet] & 0xff) != 0x47) return -1;
        return ((data[packet + 1] & 0x1f) << 8) | (data[packet + 2] & 0xff);
    }

    private static int sectionOffset(byte[] data, int packet) {
        int adaptationControl = (data[packet + 3] >> 4) & 0x03;
        if (adaptationControl == 0 || adaptationControl == 2) return -1;
        int payload = packet + 4;
        if (adaptationControl == 3) {
            payload += 1 + (data[payload] & 0xff);
        }
        if (payload >= packet + PACKET_SIZE) return -1;
        int startIndicator = (data[packet + 1] >> 6) & 0x01;
        if (startIndicator == 0) return -1;
        int pointer = data[payload] & 0xff;
        int section = payload + 1 + pointer;
        return section < packet + PACKET_SIZE ? section : -1;
    }

    private static int sectionEnd(byte[] data, int section) {
        if (section + 3 > data.length) return -1;
        int length = ((data[section + 1] & 0x0f) << 8) | (data[section + 2] & 0xff);
        int end = section + 3 + length;
        return end <= data.length ? end : -1;
    }
}
