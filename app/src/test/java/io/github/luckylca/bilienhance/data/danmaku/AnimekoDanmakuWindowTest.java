package io.github.luckylca.bilienhance.data.danmaku;

import static org.junit.Assert.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public final class AnimekoDanmakuWindowTest {
    @Test public void reportsSaturationAndPreservesAllAcceptedItems() throws Exception {
        JSONArray rows = new JSONArray();
        for (int i = 0; i < 2000; i++) rows.put(new JSONObject().put("id", "id-" + i)
                .put("danmakuInfo", new JSONObject().put("text", "text")
                        .put("playTime", 2000 - i).put("location", "NORMAL")));
        AnimekoDanmakuSource.Window window = AnimekoDanmakuSource.parseWindow(
                new JSONObject().put("danmakuList", rows).toString());
        assertEquals(2000, window.receivedCount);
        assertEquals(2000, window.items.size());
        assertTrue(window.mayBeTruncated);
        assertTrue(window.items.get(0).playTimeMillis < window.items.get(1999).playTimeMillis);
    }
    @Test public void filteredRowsRemainVisibleInCounts() throws Exception {
        JSONArray rows = new JSONArray().put(new JSONObject().put("id", "ok")
                .put("danmakuInfo", new JSONObject().put("text", "hi")
                        .put("playTime", 10).put("location", "TOP")))
                .put(new JSONObject().put("id", "bad"));
        AnimekoDanmakuSource.Window window = AnimekoDanmakuSource.parseWindow(
                new JSONObject().put("danmakuList", rows).toString());
        assertEquals(2, window.receivedCount);
        assertEquals(1, window.items.size());
        assertFalse(window.mayBeTruncated);
    }
}
