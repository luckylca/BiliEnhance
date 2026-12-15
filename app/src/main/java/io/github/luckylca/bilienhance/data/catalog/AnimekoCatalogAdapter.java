package io.github.luckylca.bilienhance.data.catalog;

import android.os.CancellationSignal;

import org.json.JSONException;

import java.io.IOException;

/** Adapts Animeko's anonymous read-only anime catalog to the shared catalog contract. */
public final class AnimekoCatalogAdapter implements CatalogSource {
    public static final String PROVIDER_ID = "animeko";

    @Override public String providerId() { return PROVIDER_ID; }

    @Override
    public CatalogModels.Page<CatalogModels.Subject> search(
            String keyword, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return AnimekoCatalogSource.search(keyword, offset, cancellationSignal);
    }

    @Override
    public CatalogModels.Subject detail(
            CatalogIdentity subject, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        requireAnimekoSubject(subject);
        return AnimekoCatalogSource.detail(subject, cancellationSignal);
    }

    @Override
    public CatalogModels.Page<CatalogModels.Episode> episodes(
            CatalogIdentity subject, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        requireAnimekoSubject(subject);
        return AnimekoCatalogSource.episodePage(subject, offset, cancellationSignal);
    }

    private void requireAnimekoSubject(CatalogIdentity identity) {
        if (identity == null || !PROVIDER_ID.equals(identity.provider)
                || !"subject".equals(identity.kind) || identity.remoteId <= 0)
            throw new IllegalArgumentException("Animeko subject identity required");
    }
}
