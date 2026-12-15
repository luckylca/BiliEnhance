package io.github.luckylca.bilienhance.data.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class BufferingSpeedTextPolicyTest {

    @Test public void onlyTheBufferingBadgeIsTouched() {
        assertTrue(BufferingSpeedTextPolicy.isBufferingText("正在缓冲…0KB/s"));
        assertFalse(BufferingSpeedTextPolicy.isBufferingText("缓冲完成"));
        assertFalse(BufferingSpeedTextPolicy.isBufferingText(""));
    }

    @Test public void theOfficialWordingSurvivesAndTheFigureIsReplaced() {
        assertEquals("正在缓冲…512KB/s",
                BufferingSpeedTextPolicy.rewrite("正在缓冲…0KB/s", 512 * 1024));
        assertEquals("正在缓冲…1.5MB/s",
                BufferingSpeedTextPolicy.rewrite("正在缓冲…0KB/s", 1536 * 1024));
    }

    @Test public void withoutAFigureTheOriginalStands() {
        assertEquals("正在缓冲…0KB/s",
                BufferingSpeedTextPolicy.rewrite("正在缓冲…0KB/s", 0));
    }

    @Test public void otherTextIsLeftAloneEvenWithARate() {
        assertEquals("弹幕功能关闭", BufferingSpeedTextPolicy.rewrite("弹幕功能关闭", 2048));
    }

    @Test public void byteUnitsStayHonestBelowAKilobyte() {
        assertEquals("900B/s", BufferingSpeedTextPolicy.formatRate(900));
    }
}
