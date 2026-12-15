package io.github.luckylca.bilienhance.data.danmaku;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Map;

public final class ThirdPartyDanmakuTest {
    @Test
    public void mapsAnimekoFieldsToChronosWithoutBilibiliUserIdentity() {
        ThirdPartyDanmaku item = new ThirdPartyDanmaku("dm-17", "source-user-4",
                12_345L, 0x12ABEF, "example line", ThirdPartyDanmaku.Location.TOP);

        Map<String, Object> extra = item.chronosExtra();
        assertEquals(12_345L, extra.get("appearance_time"));
        assertEquals(5, extra.get("mode"));
        assertEquals(25, extra.get("font_size"));
        assertEquals(0x12ABEF, extra.get("color"));
        assertEquals("example line", extra.get("content"));
        assertFalse(extra.containsKey("user_hash"));
        assertFalse(extra.containsKey("avid"));
        assertFalse(extra.containsKey("cid"));
    }

    @Test
    public void unsupportedSourceColorUsesWhiteAndKeepsLocationMode() {
        ThirdPartyDanmaku item = new ThirdPartyDanmaku("dm-18", "", 0,
                -1, "bottom line", ThirdPartyDanmaku.Location.BOTTOM);

        assertEquals(4, item.chronosExtra().get("mode"));
        assertEquals(0xFFFFFF, item.chronosExtra().get("color"));
    }

    @Test
    public void mapsSourceIdentityToStablePositiveChronosLocalId() {
        ThirdPartyDanmaku item = new ThirdPartyDanmaku("episode-dm-17", "source-user-4",
                12_345L, 0xFFFFFF, "example line", ThirdPartyDanmaku.Location.NORMAL);

        String first = item.localChronosId("animeko:episode:1227087");
        assertTrue(Long.parseLong(first) > 0L);
        assertEquals(first, item.localChronosId("animeko:episode:1227087"));
        assertFalse(first.equals(item.localChronosId("animeko:episode:1227088")));
        assertFalse(first.equals(item.localChronosId("bangumi:episode:1227087")));
    }

    @Test
    public void liveChronosPayloadUsesOnlyFieldsAcceptedByOfficialType103Adapter() {
        ThirdPartyDanmaku item = new ThirdPartyDanmaku("dm-19", "source-user-9",
                45_000L, 0x44AAEE, "scheduled line", ThirdPartyDanmaku.Location.NORMAL);

        Map<String, Object> extra = item.chronosLiveExtra();
        assertEquals("scheduled line", extra.get("content"));
        assertEquals(1, extra.get("player_mode"));
        assertEquals(25, extra.get("font_size"));
        assertEquals(0x44AAEE, extra.get("color"));
        assertEquals(10, extra.get("recommend_score"));
        assertFalse(extra.containsKey("appearance_time"));
        assertFalse(extra.containsKey("user_hash"));
        assertFalse(extra.containsKey("video_id"));
    }
}
