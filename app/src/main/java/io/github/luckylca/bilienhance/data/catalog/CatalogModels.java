package io.github.luckylca.bilienhance.data.catalog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Provider-neutral, read-only catalog records. They carry no media URL or Bilibili identity. */
public final class CatalogModels {
    private CatalogModels() {}

    public static final class Page<T> {
        public final List<T> items;
        public final int offset;
        public final int limit;
        public final long total;
        public final boolean totalKnown;
        public final boolean hasMore;

        public Page(List<T> items, int offset, int limit, long total) {
            this(items, offset, limit, total,
                    total >= 0 && (long) offset + limit < total);
        }

        public Page(List<T> items, int offset, int limit, long total, boolean hasMore) {
            if (offset < 0 || limit <= 0) throw new IllegalArgumentException("invalid page bounds");
            List<T> copy = new ArrayList<>(items);
            this.items = Collections.unmodifiableList(copy);
            this.offset = offset;
            this.limit = limit;
            this.totalKnown = total >= 0;
            this.total = totalKnown ? Math.max(total, (long) offset + copy.size()) : -1;
            this.hasMore = hasMore;
        }

        public int nextOffset() {
            if (!hasMore) return -1;
            return Math.addExact(offset, limit);
        }
    }

    public static final class Subject {
        public final CatalogIdentity identity;
        public final String title;
        public final String originalTitle;
        public final String summary;
        public final String coverUrl;
        /**
         * Page the artwork was extracted from. Used only as the upstream {@code Referer} for the
         * loopback cover proxy; hotlink-protected sites reject image requests without it.
         */
        public final String pageUrl;
        public final String airDate;
        public final String platform;
        public final int type;
        public final int episodeCount;
        public final int volumeCount;

        public Subject(CatalogIdentity identity, String title, String originalTitle,
                       String summary, String coverUrl, String airDate, String platform,
                       int type, int episodeCount, int volumeCount) {
            this(identity, title, originalTitle, summary, coverUrl, "", airDate, platform,
                    type, episodeCount, volumeCount);
        }

        public Subject(CatalogIdentity identity, String title, String originalTitle,
                       String summary, String coverUrl, String pageUrl, String airDate,
                       String platform, int type, int episodeCount, int volumeCount) {
            if (identity == null || !"subject".equals(identity.kind))
                throw new IllegalArgumentException("subject identity required");
            this.identity = identity;
            this.title = safe(title);
            this.originalTitle = safe(originalTitle);
            this.summary = safe(summary);
            this.coverUrl = safe(coverUrl);
            this.pageUrl = safe(pageUrl);
            this.airDate = safe(airDate);
            this.platform = safe(platform);
            this.type = type;
            this.episodeCount = Math.max(episodeCount, -1);
            this.volumeCount = Math.max(volumeCount, -1);
        }
    }

    public static final class Episode {
        public final CatalogIdentity identity;
        public final CatalogIdentity subjectIdentity;
        /** Normalized episode type; main episodes, specials and other entries remain distinct. */
        public final int type;
        public final double sort;
        public final String title;
        public final String originalTitle;
        public final String duration;
        public final String airDate;
        public final String comment;
        public final int disc;

        public Episode(CatalogIdentity identity, CatalogIdentity subjectIdentity,
                       int type, double sort, String title, String originalTitle,
                       String duration, String airDate, String comment, int disc) {
            if (identity == null || !"episode".equals(identity.kind))
                throw new IllegalArgumentException("episode identity required");
            if (subjectIdentity == null || !"subject".equals(subjectIdentity.kind))
                throw new IllegalArgumentException("parent subject identity required");
            if (!identity.provider.equals(subjectIdentity.provider))
                throw new IllegalArgumentException("episode and subject providers differ");
            this.identity = identity;
            this.subjectIdentity = subjectIdentity;
            this.type = type;
            this.sort = Double.isFinite(sort) ? sort : 0.0;
            this.title = safe(title);
            this.originalTitle = safe(originalTitle);
            this.duration = safe(duration);
            this.airDate = safe(airDate);
            this.comment = safe(comment);
            this.disc = disc;
        }
    }

    private static String safe(String value) { return value == null ? "" : value; }
}
