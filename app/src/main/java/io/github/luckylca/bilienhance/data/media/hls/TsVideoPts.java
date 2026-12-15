/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 * SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Animeko TsPacketReader in TsTimestampRewriter.kt, commit 5bc9006.
 * This reader additionally rejects damaged/scrambled packets and invalid PTS marker bits.
 * See third_party/animeko/NOTICE.md and COPYING.
 */
package io.github.luckylca.bilienhance.data.media.hls;

/** Read-only MPEG-TS video PTS extraction. It never rewrites media timestamps. */
final class TsVideoPts {
    static Long firstMillis(byte[] data, int length) {
        int start = -1;
        for (int i = 0; i + 376 < length; i++) {
            if (data[i] == 0x47 && data[i + 188] == 0x47 && data[i + 376] == 0x47) {
                start = i;
                break;
            }
        }
        if (start < 0) return null;
        for (int base = start; base + 188 <= length; base += 188) {
            if (data[base] != 0x47) return null;
            if ((data[base + 1] & 0xc0) != 0x40 || (data[base + 3] & 0xc0) != 0) continue;
            int control = (data[base + 3] >>> 4) & 3;
            if ((control & 1) == 0) continue;
            int pes = base + 4;
            if ((control & 2) != 0) pes += 1 + (data[base + 4] & 255);
            if (pes + 14 > base + 188) continue;
            int streamId = data[pes + 3] & 255;
            if (data[pes] != 0 || data[pes + 1] != 0 || data[pes + 2] != 1
                    || streamId < 0xe0 || streamId > 0xef || (data[pes + 6] & 0xc0) != 0x80
                    || (data[pes + 7] & 0x80) == 0 || (data[pes + 8] & 255) < 5) continue;
            int at = pes + 9;
            int prefix = (data[at] >>> 4) & 15;
            if ((prefix != 2 && prefix != 3) || (data[at] & data[at + 2] & data[at + 4] & 1) != 1)
                continue;
            long ticks = ((long) (data[at] & 14) << 29) | ((long) (data[at + 1] & 255) << 22)
                    | ((long) (data[at + 2] & 254) << 14) | ((long) (data[at + 3] & 255) << 7)
                    | ((data[at + 4] & 254) >>> 1);
            return ticks / 90;
        }
        return null;
    }
}
