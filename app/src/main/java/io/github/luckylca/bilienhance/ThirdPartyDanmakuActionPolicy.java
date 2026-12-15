package io.github.luckylca.bilienhance;

/**
 * Which of the two danmaku actions the official half-screen input service dispatches for a
 * third-party episode may be swallowed.
 *
 * <p>In Bilibili 8.98.0 {@code HalfScreenDanmakuInputService$b} is an empty marker interface with
 * exactly two implementations, and the service's static dispatcher
 * {@code HalfScreenDanmakuInputService.a(service, b)} branches on them:
 *
 * <ul>
 *   <li>{@code $b$a} is a field-less singleton. The dispatcher compares against it first and turns
 *       it into the danmaku <em>on/off toggle</em> ({@code showDanmaku(true)} /
 *       {@code hideDanmaku(true)}).</li>
 *   <li>{@code $b$b} carries a single boolean and drives the <em>input panel</em> through
 *       {@code DanmakuInputRepository} / {@code PostPanelV2}. That is the action third-party
 *       content must not open.</li>
 * </ul>
 *
 * <p>The module used to block "any action with a non-static boolean field", which happens to match
 * only {@code $b$b} today but would also swallow the toggle if {@code $b$a} ever gained a boolean.
 * Matching the concrete class by name is exact, and the boolean-field scan stays as a fallback for
 * a build whose inner-class numbering differs.
 */
final class ThirdPartyDanmakuActionPolicy {

    /** Prefix shared by the marker interface's nested implementations in 8.98.0. */
    static final String INPUT_ACTION_PREFIX =
            "com.bilibili.ship.theseus.united.page.danmaku.HalfScreenDanmakuInputService$b$";

    /** The implementation that opens the input panel. */
    static final String INPUT_PANEL_ACTION = INPUT_ACTION_PREFIX + "b";

    /** The field-less singleton the dispatcher turns into the danmaku on/off toggle. */
    static final String TOGGLE_ACTION = INPUT_ACTION_PREFIX + "a";

    private ThirdPartyDanmakuActionPolicy() {}

    /**
     * True for every provider this module hosts third-party, read-only content for.
     *
     * <p>The danmaku write guards used to test {@code "animeko".equals(provider)} exactly, but a
     * CSS1 site row carries a provider such as {@code animeko_src_senzhiwu-dongman}. Measured on
     * device, a site-source player container reports
     * {@code thirdPartySelectionMatched=true provider=animeko_src_senzhiwu-dongman}, so the exact
     * match left the read-only danmaku input guard disengaged for every site source - the user
     * could open the composer on a third-party episode and post a danmaku to Bilibili against a
     * synthetic episode. Matching the family fixes that.
     */
    static boolean isThirdPartyProvider(String provider) {
        if (provider == null || provider.isEmpty()) return false;
        if ("animeko".equals(provider) || "bangumi".equals(provider)) return true;
        return provider.startsWith("animeko_") || provider.startsWith("animeko-");
    }

    static boolean isInputPanelAction(String className, boolean carriesBooleanField) {
        if (className == null || className.isEmpty()) return false;
        if (INPUT_PANEL_ACTION.equals(className)) return true;
        // The toggle is named explicitly so the fallback can never reach it, whatever fields a
        // future build gives it.
        if (TOGGLE_ACTION.equals(className)) return false;
        return className.startsWith(INPUT_ACTION_PREFIX) && carriesBooleanField;
    }
}
