package io.github.luckylca.bilienhance.data.catalog;

import android.os.CancellationSignal;

import org.json.JSONException;

import java.io.IOException;

/** Adapts the Bangumi API to the shared provider contract without cross-namespace coercion. */
public final class BangumiCatalogAdapter implements CatalogSource {
    public static final String PROVIDER_ID = "bangumi";

    @Override public String providerId() { return PROVIDER_ID; }

    @Override
    public CatalogModels.Page<CatalogModels.Subject> search(
            String keyword, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return BangumiCatalogSource.search(keyword, offset, cancellationSignal);
    }

    @Override
    public CatalogModels.Subject detail(
            CatalogIdentity subject, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return BangumiCatalogSource.detail(requireBangumiSubject(subject), cancellationSignal);
    }

    @Override
    public CatalogModels.Page<CatalogModels.Episode> episodes(
            CatalogIdentity subject, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException {
        return BangumiCatalogSource.episodePage(
                requireBangumiSubject(subject), offset, cancellationSignal);
    }

    private long requireBangumiSubject(CatalogIdentity identity) {
        if (identity == null || !PROVIDER_ID.equals(identity.provider)
                || !"subject".equals(identity.kind) || identity.remoteId <= 0) {
            throw new IllegalArgumentException("Bangumi subject identity required");
        }
        return identity.remoteId;
    }
}
