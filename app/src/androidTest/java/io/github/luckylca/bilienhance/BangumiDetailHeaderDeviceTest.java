package io.github.luckylca.bilienhance;

import static org.junit.Assert.*;

import android.view.View;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** The new presentation must never dispatch third-party social actions to a Bilibili account. */
public final class BangumiDetailHeaderDeviceTest {
    @Test public void accountActionsStayInertWhileReadOnlyEntriesWork() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            BangumiDetailHeader header = new BangumiDetailHeader(
                    InstrumentationRegistry.getInstrumentation().getTargetContext(), "test-cover");
            AtomicInteger sources = new AtomicInteger(), details = new AtomicInteger(), caches = new AtomicInteger();
            AtomicInteger favorites = new AtomicInteger(), follows = new AtomicInteger();
            header.setSourceAction(sources::incrementAndGet);
            header.setDetailsAction(details::incrementAndGet);
            header.setCacheAction(caches::incrementAndGet);
            header.setLibraryActions(favorites::incrementAndGet, follows::incrementAndGet);
            for (String tag : new String[]{"bcf-action-0", "bcf-action-1", "bcf-action-5"}) {
                View action = header.findViewWithTag(tag);
                assertNotNull(action);
                assertFalse(action.hasOnClickListeners());
                assertFalse(action.performClick());
            }
            assertEquals(0, sources.get());
            assertEquals(0, details.get());
            assertTrue(header.findViewWithTag(BangumiDetailHeader.SOURCE_ACTION).performClick());
            assertTrue(header.findViewWithTag(BangumiDetailHeader.PROFILE).performClick());
            assertEquals(1, sources.get());
            assertEquals(1, details.get());
            assertTrue(header.findViewWithTag("bcf-action-3").performClick());
            assertEquals(1, caches.get());
            header.setLibraryState(false,false,true);
            assertTrue(header.findViewWithTag("bcf-action-2").performClick());
            assertTrue(header.findViewWithTag("bcf-action-follow").performClick());
            assertEquals(1,favorites.get());assertEquals(1,follows.get());
            header.setLibraryState(true,true,true);
            assertTrue(header.findViewWithTag("bcf-action-2").isSelected());
            assertEquals("✓ 已追番", ((android.widget.TextView)header.findViewWithTag("bcf-action-follow")).getText().toString());
        });
    }
}
