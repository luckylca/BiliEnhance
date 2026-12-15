package io.github.luckylca.bilienhance.data.media;

/**
 * Decides whether a source may become executable at all.
 *
 * <p>The pinned allowlist is the module's own safety floor: only definitions shipped with the APK can
 * run media, and a subscription may revise one of them but never add one. A source the feed carries
 * and the APK does not is therefore refused here with a reason rather than silently ignored, and it
 * becomes admissible only on an explicit operator authorization - never on the feed alone.
 */
public final class SourceAdmissionPolicy {
    public static final String REASON_PINNED = "pinned";
    public static final String REASON_OPERATOR = "operator_authorized";
    public static final String REASON_NOT_AUTHORIZED = "not_authorized";

    /** One admission decision with the reason it was taken. */
    public static final class Decision {
        public final boolean admitted;
        public final String reason;

        Decision(boolean admitted, String reason) {
            this.admitted = admitted;
            this.reason = reason;
        }
    }

    private SourceAdmissionPolicy() {
    }

    public static Decision decide(String stableKey, boolean inPinnedAllowlist,
                                  boolean operatorAuthorized) {
        if (stableKey == null || stableKey.isEmpty())
            return new Decision(false, REASON_NOT_AUTHORIZED);
        if (inPinnedAllowlist) return new Decision(true, REASON_PINNED);
        if (operatorAuthorized) return new Decision(true, REASON_OPERATOR);
        return new Decision(false, REASON_NOT_AUTHORIZED);
    }
}
