package io.github.luckylca.bilienhance;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class ThirdPartyDanmakuActionPolicyTest {

    private static final String PREFIX = ThirdPartyDanmakuActionPolicy.INPUT_ACTION_PREFIX;

    @Test public void blocksTheInputPanelAction() {
        assertTrue(ThirdPartyDanmakuActionPolicy.isInputPanelAction(PREFIX + "b", true));
        // The name alone is enough, so a build that drops the boolean payload is still blocked.
        assertTrue(ThirdPartyDanmakuActionPolicy.isInputPanelAction(PREFIX + "b", false));
    }

    /**
     * The danmaku on/off toggle is the field-less singleton {@code $b$a}. Blocking it would make
     * the official toggle unresponsive on third-party episodes, so the boolean-field fallback must
     * never reach it.
     */
    @Test public void neverBlocksTheDanmakuToggle() {
        assertFalse(ThirdPartyDanmakuActionPolicy.isInputPanelAction(PREFIX + "a", false));
        assertFalse(ThirdPartyDanmakuActionPolicy.isInputPanelAction(PREFIX + "a", true));
    }

    @Test public void ignoresUnrelatedActions() {
        assertFalse(ThirdPartyDanmakuActionPolicy.isInputPanelAction(null, true));
        assertFalse(ThirdPartyDanmakuActionPolicy.isInputPanelAction("", true));
        assertFalse(ThirdPartyDanmakuActionPolicy.isInputPanelAction(
                "com.bilibili.ship.theseus.united.page.danmaku.OtherService$b$a", true));
        assertFalse(ThirdPartyDanmakuActionPolicy.isInputPanelAction(
                "tv.danmaku.biliplayer.SomeAction", true));
    }

    @Test public void fallsBackOnlyForNestedImplementations() {
        assertTrue(ThirdPartyDanmakuActionPolicy.isInputPanelAction(PREFIX + "c", true));
        assertFalse(ThirdPartyDanmakuActionPolicy.isInputPanelAction(PREFIX + "c", false));
    }

    @Test public void treatsEveryThirdPartyProviderFamilyAsReadOnly() {
        assertTrue(ThirdPartyDanmakuActionPolicy.isThirdPartyProvider("animeko"));
        assertTrue(ThirdPartyDanmakuActionPolicy.isThirdPartyProvider("bangumi"));
        // A CSS1 site row carries a provider of this shape, measured on device as
        // provider=animeko_src_senzhiwu-dongman.
        assertTrue(ThirdPartyDanmakuActionPolicy.isThirdPartyProvider(
                "animeko_src_senzhiwu-dongman"));
        assertFalse(ThirdPartyDanmakuActionPolicy.isThirdPartyProvider(null));
        assertFalse(ThirdPartyDanmakuActionPolicy.isThirdPartyProvider(""));
        // A Bilibili-native provider must never be treated as third-party.
        assertFalse(ThirdPartyDanmakuActionPolicy.isThirdPartyProvider("bilibili"));
    }
}
