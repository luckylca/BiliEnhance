package io.github.luckylca.bilienhance.data.catalog;

import java.util.Objects;
import java.util.regex.Pattern;

/** Stable provider-scoped key; never a Bilibili aid/cid/season/episode identifier. */
public final class CatalogIdentity {
    private static final Pattern TOKEN = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");

    public final String provider;
    public final String kind;
    /** Opaque ID in the provider's own namespace. */
    public final String remoteKey;
    /** Numeric convenience for APIs such as Bangumi; -1 when a source uses opaque IDs. */
    public final long remoteId;
    /** Stable internal key. Cross-provider records remain distinct until explicitly mapped. */
    public final String key;

    private CatalogIdentity(String provider, String kind, String remoteKey) {
        if (provider == null || !TOKEN.matcher(provider).matches())
            throw new IllegalArgumentException("invalid provider namespace");
        if (kind == null || !TOKEN.matcher(kind).matches())
            throw new IllegalArgumentException("invalid identity kind");
        if (remoteKey == null || remoteKey.isEmpty() || remoteKey.length() > 256)
            throw new IllegalArgumentException("invalid remote key");
        for (int i = 0; i < remoteKey.length(); i++) {
            char c = remoteKey.charAt(i);
            if (Character.isISOControl(c)) throw new IllegalArgumentException("invalid remote key");
        }
        this.provider = provider;
        this.kind = kind;
        this.remoteKey = remoteKey;
        long parsed = -1;
        try {
            long value = Long.parseLong(remoteKey);
            if (value > 0) parsed = value;
        } catch (NumberFormatException ignored) {
            // Opaque source IDs are valid; callers must not coerce them into numeric IDs.
        }
        this.remoteId = parsed;
        this.key = provider + ":" + kind + ":" + remoteKey;
    }

    public static CatalogIdentity fromSource(String provider, String kind, String remoteKey) {
        return new CatalogIdentity(provider, kind, remoteKey);
    }

    public static CatalogIdentity bangumiSubject(long id) {
        if (id <= 0) throw new IllegalArgumentException("Bangumi subject ID must be positive");
        return new CatalogIdentity("bangumi", "subject", Long.toString(id));
    }

    public static CatalogIdentity bangumiEpisode(long id) {
        if (id <= 0) throw new IllegalArgumentException("Bangumi episode ID must be positive");
        return new CatalogIdentity("bangumi", "episode", Long.toString(id));
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof CatalogIdentity)) return false;
        CatalogIdentity that = (CatalogIdentity) other;
        return provider.equals(that.provider) && kind.equals(that.kind)
                && remoteKey.equals(that.remoteKey);
    }

    @Override public int hashCode() { return Objects.hash(provider, kind, remoteKey); }
    @Override public String toString() { return key; }
}
