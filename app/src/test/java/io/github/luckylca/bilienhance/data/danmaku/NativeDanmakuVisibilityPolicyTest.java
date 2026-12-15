package io.github.luckylca.bilienhance.data.danmaku;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class NativeDanmakuVisibilityPolicyTest {
    @Test public void dispatchesOnlyWhenOfficialDanmakuIsEnabledAndVisible() {
        assertTrue(NativeDanmakuVisibilityPolicy.shouldDispatch(true, false, true));
    }

    @Test public void respectsTheOfficialVisibilityToggle() {
        assertFalse(NativeDanmakuVisibilityPolicy.shouldDispatch(true, false, false));
    }

    @Test public void respectsTheOfficialEnableAndForbiddenGates() {
        assertFalse(NativeDanmakuVisibilityPolicy.shouldDispatch(false, false, true));
        assertFalse(NativeDanmakuVisibilityPolicy.shouldDispatch(true, true, true));
    }

    @Test public void unknownClientStateFailsClosed() {
        assertFalse(NativeDanmakuVisibilityPolicy.shouldDispatch(null, false, true));
        assertFalse(NativeDanmakuVisibilityPolicy.shouldDispatch(true, null, true));
        assertFalse(NativeDanmakuVisibilityPolicy.shouldDispatch(true, false, null));
    }
}
