package io.github.luckylca.bilienhance.data.catalog;

/**
 * Which catalog subjects the read-only CommentV3 route may be registered for.
 *
 * <p>The route used to accept only {@code animeko} and {@code bangumi}, so a third-party site subject was refused
 * and Bilibili's own reply tab fell back to its "no episode to comment on" empty state - the comment page was
 * empty because nothing was ever registered for it, not because a review source could not be matched. Third-party
 * providers are admitted on the same terms as the other two: read-only, under a synthetic subject id, with every
 * Bilibili write path still closed.
 */
public final class CommentRouteAdmissionPolicy {
    private CommentRouteAdmissionPolicy() {}

    /** Providers whose subjects may get a read-only comment route. */
    public static boolean acceptsProvider(String provider) {
        if (provider == null || provider.isEmpty()) return false;
        if ("animeko".equals(provider) || "bangumi".equals(provider)) return true;
        // The whole animeko source family: animeko_src_<slug> is a site, not the standard catalog.
        return provider.startsWith("animeko_") || provider.startsWith("animeko-");
    }

    public static boolean accepts(CatalogIdentity identity) {
        return identity != null && "subject".equals(identity.kind)
                && acceptsProvider(identity.provider)
                && identity.remoteKey != null && !identity.remoteKey.isEmpty();
    }
}
