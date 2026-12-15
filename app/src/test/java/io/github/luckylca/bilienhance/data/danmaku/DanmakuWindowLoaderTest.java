package io.github.luckylca.bilienhance.data.danmaku;

import static org.junit.Assert.*;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class DanmakuWindowLoaderTest {
    @Test public void splitsSaturatedWindowAndDeduplicatesOverlap() throws Exception {
        List<ThirdPartyDanmaku> all = new ArrayList<>();
        for (int i = 0; i < 9; i++) all.add(item("id" + i, i * 100));
        DanmakuWindowLoader.Result result = DanmakuWindowLoader.load((from, to) -> {
            ArrayList<ThirdPartyDanmaku> rows = new ArrayList<>();
            for (ThirdPartyDanmaku item : all)
                if (item.playTimeMillis >= from && (to < 0 || item.playTimeMillis <= to)) rows.add(item);
            boolean saturated = rows.size() >= 4;
            if (saturated) rows = new ArrayList<>(rows.subList(0, 4));
            return new DanmakuWindowLoader.Window(rows, saturated, 0);
        }, 1000);
        assertFalse(result.mayBeIncomplete);
        assertTrue(result.windowsFetched > 3);
        assertEquals(9, result.items.size());
        for (int i = 0; i < 9; i++) assertEquals(i * 100, result.items.get(i).playTimeMillis);
    }
    @Test public void reportsUnknownDurationAndIrreducibleSaturation() throws Exception {
        DanmakuWindowLoader.Fetcher saturated = (from, to) ->
                new DanmakuWindowLoader.Window(Collections.singletonList(item("id", 1)), true, 0);
        assertTrue(DanmakuWindowLoader.load(saturated, -1).mayBeIncomplete);
        DanmakuWindowLoader.Result bounded = DanmakuWindowLoader.load(saturated, 1000);
        assertTrue(bounded.mayBeIncomplete);
        assertTrue(bounded.windowsFetched <= 64);
    }
    @Test public void conflictingIdsAreReportedAsIncomplete() throws Exception {
        DanmakuWindowLoader.Result result = DanmakuWindowLoader.load((from, to) ->
                new DanmakuWindowLoader.Window(java.util.Arrays.asList(item("same", 1), item("same", 2)),
                        false, 1), 100);
        assertTrue(result.mayBeIncomplete);
        assertTrue(result.hadFilteredRows);
    }
    private static ThirdPartyDanmaku item(String id, long time) {
        return new ThirdPartyDanmaku(id, "", time, 0xffffff, id, ThirdPartyDanmaku.Location.NORMAL);
    }
}
