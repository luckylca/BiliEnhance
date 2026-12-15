package io.github.luckylca.bilienhance.data.media;

/**
 * When the native detail page asks for playback, decide whether to serve, keep waiting or give up.
 *
 * <p>The detail Activity calls {@code PlayerMoss.playViewUnite} as soon as it launches, which is
 * <em>before</em> its {@code onResume} marks the route foreground and before the default episode is
 * selected. Deciding on the first poll therefore rejects the page's very first request even though
 * the page is still coming up. The distinction that matters is between a route that has not become
 * foreground <em>yet</em> and one that was foreground and then left, because the user navigated
 * away while resolution was still running.
 */
public final class MarkedReadinessPolicy {

    public enum Decision {
        /** The selected episode already has media; hand it to the player now. */
        SERVE,
        /** Nothing is ready yet; keep polling until the deadline. */
        WAIT,
        /** The route was foreground and then left; stop immediately. */
        ABANDON_LEFT_FOREGROUND,
        /** The deadline passed without the route ever becoming foreground. */
        ABANDON_NEVER_FOREGROUND,
        /** The route was foreground but its media never became ready before the deadline. */
        TIMED_OUT
    }

    private MarkedReadinessPolicy() {}

    /**
     * @param mediaReady     the marked route already has a media binding for the selected episode
     * @param foreground     the route is foreground on this poll
     * @param sawForeground  the route was foreground on some earlier poll
     * @param elapsedMs      milliseconds spent waiting so far
     * @param timeoutMs      bounded wait budget; must be positive
     */
    public static Decision decide(boolean mediaReady, boolean foreground, boolean sawForeground,
                                  long elapsedMs, long timeoutMs) {
        if (timeoutMs <= 0) throw new IllegalArgumentException("timeout must be positive");
        if (mediaReady) return Decision.SERVE;
        if (!foreground && sawForeground) return Decision.ABANDON_LEFT_FOREGROUND;
        if (elapsedMs < timeoutMs) return Decision.WAIT;
        return sawForeground ? Decision.TIMED_OUT : Decision.ABANDON_NEVER_FOREGROUND;
    }
}
