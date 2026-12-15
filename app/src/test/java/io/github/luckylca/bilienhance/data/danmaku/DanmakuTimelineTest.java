package io.github.luckylca.bilienhance.data.danmaku;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class DanmakuTimelineTest {
    @Test public void calibratedOffsetMovesPlaybackClockWithoutNegativeOrOverflowValues() {
        assertEquals(11_000L, DanmakuTimeline.positionWithOffset(10_000L, 1_000L));
        assertEquals(0L, DanmakuTimeline.positionWithOffset(300L, -1_000L));
        assertEquals(Long.MAX_VALUE, DanmakuTimeline.positionWithOffset(Long.MAX_VALUE, 1L));
        try {
            DanmakuTimeline.positionWithOffset(1L, 600_001L);
            org.junit.Assert.fail("unbounded offset accepted");
        } catch (IllegalArgumentException expected) { }
    }

    @Test
    public void emitsOnlyWhenPlaybackClockReachesTheSourceTimeAndOnlyOnce() {
        DanmakuTimeline timeline = new DanmakuTimeline();
        ThirdPartyDanmaku item = item("e1", "first", 10_000L);

        assertTrue(timeline.poll("route|animeko:episode:1",
                Collections.singletonList(item), 9_999L, 1.0f).items.isEmpty());
        assertEquals(Collections.singletonList(item), timeline.poll("route|animeko:episode:1",
                Collections.singletonList(item), 10_000L, 1.0f).items);
        assertTrue(timeline.poll("route|animeko:episode:1",
                Collections.singletonList(item), 10_300L, 1.0f).items.isEmpty());
    }

    @Test
    public void backwardSeekStartsANewGenerationAndCanReplayLaterItems() {
        DanmakuTimeline timeline = new DanmakuTimeline();
        ThirdPartyDanmaku item = item("e1", "middle", 6_000L);
        List<ThirdPartyDanmaku> items = Collections.singletonList(item);

        DanmakuTimeline.Batch first = timeline.poll("route|episode", items, 6_000L, 1.0f);
        assertEquals(0L, first.generation);
        assertEquals(1, first.items.size());
        assertTrue(timeline.poll("route|episode", items, 10_000L, 1.0f).items.isEmpty());
        assertTrue(timeline.poll("route|episode", items, 4_000L, 1.0f).items.isEmpty());
        DanmakuTimeline.Batch afterSeek = timeline.poll("route|episode", items,
                6_000L, 1.0f);
        assertEquals(1L, afterSeek.generation);
        assertEquals(1, afterSeek.items.size());
    }

    @Test
    public void forwardSeekDropsOldItemsAndPlaybackRateScalesLatenessWindow() {
        DanmakuTimeline timeline = new DanmakuTimeline();
        ThirdPartyDanmaku stale = item("e1", "stale", 2_000L);
        ThirdPartyDanmaku recent = item("e1", "recent", 7_000L);
        List<ThirdPartyDanmaku> items = new ArrayList<>();
        items.add(stale);
        items.add(recent);

        DanmakuTimeline.Batch batch = timeline.poll("route|episode", items, 9_500L, 2.0f);
        assertEquals(Collections.singletonList(recent), batch.items);
        assertEquals(1, batch.expiredCount);
        assertTrue(timeline.poll("route|episode", items, 9_500L, 1.0f).items.isEmpty());
    }

    @Test
    public void retriesNativeDispatchFailureAndBoundsBursts() {
        DanmakuTimeline timeline = new DanmakuTimeline();
        ArrayList<ThirdPartyDanmaku> items = new ArrayList<>();
        for (int index = 0; index < 20; index++)
            items.add(item("e1", "dm-" + index, 0L));

        DanmakuTimeline.Batch first = timeline.poll("route|episode", items, 0L, 1.0f);
        assertEquals(DanmakuTimeline.MAX_ITEMS_PER_TICK, first.items.size());
        timeline.retry(first);
        assertEquals(DanmakuTimeline.MAX_ITEMS_PER_TICK,
                timeline.poll("route|episode", items, 0L, 1.0f).items.size());
        assertEquals(4, timeline.poll("route|episode", items, 0L, 1.0f).items.size());
    }

    private static ThirdPartyDanmaku item(String episode, String id, long timeMs) {
        return new ThirdPartyDanmaku(episode + ":" + id, "", timeMs, 0xFFFFFF,
                id, ThirdPartyDanmaku.Location.NORMAL);
    }
}
