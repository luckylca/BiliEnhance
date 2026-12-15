package io.github.luckylca.bilienhance.data.catalog;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Select distinct, unambiguous lines for one source episode without changing its content key. */
final class EpisodeChannelPolicy {
    static final class Row {
        final CatalogIdentity episode;
        final int type;
        final double sort;
        final String channel;
        final String name;
        Row(CatalogIdentity episode, int type, double sort, String channel, String name) {
            this.episode = episode;
            this.type = type;
            this.sort = sort;
            this.channel = channel == null ? "" : channel.trim();
            this.name = name == null ? "" : name.trim();
        }
    }

    static List<Row> channels(List<Row> rows, CatalogIdentity selected) {
        Row target = null;
        for (Row row : rows) {
            if (!row.episode.equals(selected)) continue;
            if (target != null) return Collections.emptyList();
            target = row;
        }
        if (target == null || !Double.isFinite(target.sort) || target.sort <= 0)
            return Collections.emptyList();
        LinkedHashMap<String, Row> result = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (Row row : rows) {
            if (row.type != target.type || !Double.isFinite(row.sort)
                    || Math.abs(row.sort - target.sort) > 0.0001) continue;
            if (row.type != 0 && (target.name.isEmpty()
                    || !normalize(row.name).equals(normalize(target.name)))) continue;
            String key = Normalizer.normalize(row.channel, Normalizer.Form.NFKC)
                    .replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
            Row previous = result.putIfAbsent(key, row);
            if (previous != null && !previous.episode.equals(row.episode)) ambiguous.add(key);
        }
        for (String key : ambiguous) result.remove(key);
        return Collections.unmodifiableList(new ArrayList<>(result.values()));
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC)
                .replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }
}
