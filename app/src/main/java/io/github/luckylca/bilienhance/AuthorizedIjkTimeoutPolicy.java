package io.github.luckylca.bilienhance;

/** Keeps slow, exact third-party loopback streams from inheriting a short VOD read timeout. */
final class AuthorizedIjkTimeoutPolicy {
    static final long AUTHORIZED_PROXY_READ_TIMEOUT_US = 60_000_000L;

    private AuthorizedIjkTimeoutPolicy() {}

    static long forSelectedLocalRoute(long configuredTimeoutUs,
                                      boolean exactAuthorizedLocalRoute) {
        if (!exactAuthorizedLocalRoute || configuredTimeoutUs < 0L) return configuredTimeoutUs;
        return Math.max(configuredTimeoutUs, AUTHORIZED_PROXY_READ_TIMEOUT_US);
    }
}
