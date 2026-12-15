package io.github.luckylca.bilienhance.data.danmaku;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** A source-owned danmaku item; its identity is never treated as a Bilibili user or comment ID. */
public final class ThirdPartyDanmaku {
    public enum Location { NORMAL, TOP, BOTTOM }

    public final String sourceId;
    public final String sourceSenderId;
    public final long playTimeMillis;
    public final int rgbColor;
    public final String text;
    public final Location location;

    public ThirdPartyDanmaku(String sourceId, String sourceSenderId, long playTimeMillis,
                             int rgbColor, String text, Location location) {
        this.sourceId = sourceId;
        this.sourceSenderId = sourceSenderId;
        this.playTimeMillis = playTimeMillis;
        this.rgbColor = rgbColor;
        this.text = text;
        this.location = location;
    }

    public int nativeMode() {
        switch (location) {
            case TOP: return 5;
            case BOTTOM: return 4;
            case NORMAL:
            default: return 1;
        }
    }

    public int nativeRgbColor() {
        return rgbColor == -1 ? 0xFFFFFF : rgbColor & 0xFFFFFF;
    }

    /**
     * Bilibili 8.98's generic DFM rejects custom danmaku IDs unless Number(id) is positive.
     * This stable 53-bit value is only a local renderer key; it is never sent to a Bilibili API
     * or treated as an archive, comment, or user identity.
     */
    public String localChronosId(String identityScope) {
        long hash = 0xcbf29ce484222325L;
        String identity = (identityScope == null ? "" : identityScope)
                + '\u0000' + (sourceId == null ? "" : sourceId);
        for (int index = 0; index < identity.length(); index++) {
            hash ^= identity.charAt(index);
            hash *= 0x100000001b3L;
        }
        long low52 = hash & ((1L << 52) - 1L);
        return Long.toString((1L << 52) | low52);
    }

    /** Payload fields consumed by Bilibili 8.98's local Chronos AddCustomDanmakus RPC. */
    public Map<String, Object> chronosExtra() {
        LinkedHashMap<String, Object> extra = new LinkedHashMap<>();
        extra.put("appearance_time", playTimeMillis);
        extra.put("mode", nativeMode());
        extra.put("font_size", 25);
        extra.put("color", nativeRgbColor());
        extra.put("content", text);
        return Collections.unmodifiableMap(extra);
    }

    /**
     * Bilibili 8.98's type-103 adapter timestamps a danmaku from the current playback clock.
     * Callers must dispatch it only when playTimeMillis is due. No Bilibili user or media
     * identity is included in this source-owned payload.
     */
    public Map<String, Object> chronosLiveExtra() {
        LinkedHashMap<String, Object> extra = new LinkedHashMap<>();
        extra.put("content", text);
        extra.put("player_mode", nativeMode());
        extra.put("font_size", 25);
        extra.put("color", nativeRgbColor());
        extra.put("recommend_score", 10);
        return Collections.unmodifiableMap(extra);
    }
}
