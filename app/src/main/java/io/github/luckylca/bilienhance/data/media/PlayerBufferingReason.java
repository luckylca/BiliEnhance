package io.github.luckylca.bilienhance.data.media;

/** Buffering reason values verified from Bilibili 8.98.0's bundled IJK DEX. */
public final class PlayerBufferingReason {
    private PlayerBufferingReason() {}

    public static String label(int reason) {
        switch (reason) {
            case 1: return "seek";
            case 2: return "switch_item";
            case 3: return "switch_source";
            case 4: return "first_play";
            case 6: return "unknown";
            case 7: return "tcp_read_timeout";
            case 8: return "tcp_speed_low";
            case 9: return "bitrate_higher";
            case 10: return "network_error";
            case 11: return "video_decoder_error";
            case 12: return "low_performance";
            case 13: return "sparse_audio";
            case 14: return "tcp_connect_timeout";
            case 15: return "network_change";
            case 16: return "dns_fail";
            case 17: return "file_unreachable";
            default: return "unrecognized";
        }
    }
}
