package io.github.luckylca.bilienhance.data.catalog;

import android.os.CancellationSignal;

import org.json.JSONException;

import java.io.IOException;

/** Shared read-only catalog contract for Bangumi, Animeko and isolated CatVod providers. */
public interface CatalogSource {
    String providerId();

    CatalogModels.Page<CatalogModels.Subject> search(
            String keyword, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException;

    CatalogModels.Subject detail(CatalogIdentity subject, CancellationSignal cancellationSignal)
            throws IOException, JSONException;

    CatalogModels.Page<CatalogModels.Episode> episodes(
            CatalogIdentity subject, int offset, CancellationSignal cancellationSignal)
            throws IOException, JSONException;
}
