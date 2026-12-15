package io.github.luckylca.bilienhance;

import java.util.Objects;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;

/** Stable identity for one synthetic episode registration on one local detail route. */
final class EpisodeRouteKey {
    final long syntheticId;
    final String routeToken;
    final CatalogIdentity subjectIdentity;
    final CatalogIdentity episodeIdentity;

    EpisodeRouteKey(long syntheticId, String routeToken, CatalogIdentity subjectIdentity,
                    CatalogIdentity episodeIdentity) {
        if (syntheticId < 0L || routeToken == null || routeToken.isEmpty()
                || subjectIdentity == null || episodeIdentity == null) {
            throw new IllegalArgumentException("invalid episode route identity");
        }
        this.syntheticId = syntheticId;
        this.routeToken = routeToken;
        this.subjectIdentity = subjectIdentity;
        this.episodeIdentity = episodeIdentity;
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof EpisodeRouteKey)) return false;
        EpisodeRouteKey that = (EpisodeRouteKey) other;
        return syntheticId == that.syntheticId
                && routeToken.equals(that.routeToken)
                && subjectIdentity.equals(that.subjectIdentity)
                && episodeIdentity.equals(that.episodeIdentity);
    }

    @Override public int hashCode() {
        return Objects.hash(syntheticId, routeToken, subjectIdentity, episodeIdentity);
    }
}
