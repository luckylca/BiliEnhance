package io.github.luckylca.bilienhance.data.catalog;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persists "this site episode is that standard episode" across process restarts.
 *
 * <p>The bridge used to keep that mapping in a process-local map only, so the identity survived within one
 * playback session and vanished on the next start: the site episode went back to having no danmaku identity
 * and the match had to be redone over the network. The mapping is site-scoped by construction - it is stored
 * under the site identity and answers with a standard identity - so a site episode never borrows another
 * work's episode, and a stored answer is only reused for the exact same site episode.
 *
 * <p>Format: one line per mapping, tab separated, {@code siteProvider, siteKind, siteKey, standardProvider,
 * standardKind, standardKey, matchedAtMs}. Unparsable lines are skipped rather than failing the whole load,
 * the file is replaced atomically, and the oldest entries are dropped past {@link #MAX_ENTRIES}.
 */
public final class StandardEpisodeMappingStore {
    static final int MAX_ENTRIES = 500;
    // Old records may have been persisted after an unscoped ordinal lookup. Keep the old file intact,
    // but do not import unverifiable answers into the corrected matching policy.
    static final String FILE_NAME = "standard-episode-mappings-v2.tsv";

    /** One persisted mapping, with what is needed to serve a DIFFERENT source the same answer. */
    public static final class Mapping {
        public final CatalogIdentity site;
        public final CatalogIdentity standard;
        /** The site subject this episode belonged to, so a subject can be recognised across sources. */
        public final CatalogIdentity siteSubject;
        /** Episode ordinal inside the work; the only cross-source key that is comparable. */
        public final double sort;
        public final long matchedAtMs;
        /** The site's own label for this episode, kept so a shifted ordinal cannot borrow silently. */
        public final String siteLabel;
        /** The site's own duration for this episode, same purpose; 0 when unknown. */
        public final long siteDurationMs;

        Mapping(CatalogIdentity site, CatalogIdentity standard, CatalogIdentity siteSubject,
                double sort, long matchedAtMs) {
            this(site, standard, siteSubject, sort, matchedAtMs, "", 0L);
        }

        Mapping(CatalogIdentity site, CatalogIdentity standard, CatalogIdentity siteSubject,
                double sort, long matchedAtMs, String siteLabel, long siteDurationMs) {
            this.site = site;
            this.standard = standard;
            this.siteSubject = siteSubject;
            this.sort = sort;
            this.matchedAtMs = matchedAtMs;
            this.siteLabel = siteLabel == null ? "" : siteLabel;
            this.siteDurationMs = siteDurationMs;
        }
    }

    private final File file;
    private final LinkedHashMap<String, Mapping> bySite = new LinkedHashMap<>();

    public StandardEpisodeMappingStore(File directory) {
        this.file = new File(directory, FILE_NAME);
    }

    private static String keyOf(CatalogIdentity identity) {
        return identity.provider + '\t' + identity.kind + '\t' + identity.remoteKey;
    }

    /** Load from disk; a missing or unreadable file simply yields an empty store. */
    public synchronized void load() {
        bySite.clear();
        if (!file.isFile()) return;
        List<String> lines;
        try {
            lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            return;
        }
        for (String line : lines) {
            String[] parts = line.split("\t", -1);
            try {
                if (parts.length == 7) {
                    // Legacy line: no subject and no ordinal, still usable for the same site episode.
                    long matchedAtMs = Long.parseLong(parts[6]);
                    CatalogIdentity site = CatalogIdentity.fromSource(parts[0], parts[1], parts[2]);
                    CatalogIdentity standard = CatalogIdentity.fromSource(parts[3], parts[4], parts[5]);
                    if (parts[2].isEmpty() || parts[5].isEmpty()) continue;
                    bySite.put(keyOf(site), new Mapping(site, standard, null, Double.NaN,
                            matchedAtMs));
                    continue;
                }
                if (parts.length != 10 && parts.length != 12) continue;
                long matchedAtMs = Long.parseLong(parts[9]);
                CatalogIdentity site = CatalogIdentity.fromSource(parts[0], parts[1], parts[2]);
                CatalogIdentity siteSubject = parts[3].isEmpty() || parts[4].isEmpty() ? null
                        : CatalogIdentity.fromSource(parts[3], "subject", parts[4]);
                double sort = parts[5].isEmpty() ? Double.NaN : Double.parseDouble(parts[5]);
                CatalogIdentity standard = CatalogIdentity.fromSource(parts[6], parts[7], parts[8]);
                if (parts[2].isEmpty() || parts[8].isEmpty()) continue;
                String label = parts.length == 12 ? unescape(parts[10]) : "";
                long duration = parts.length == 12 ? Long.parseLong(parts[11]) : 0L;
                bySite.put(keyOf(site), new Mapping(site, standard, siteSubject, sort,
                        matchedAtMs, label, duration));
            } catch (RuntimeException malformed) {
                // Skip one bad line; never lose the rest of the file over it.
            }
        }
        while (bySite.size() > MAX_ENTRIES) {
            java.util.Iterator<Map.Entry<String, Mapping>> it = bySite.entrySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); }
        }
    }

    /** The standard episode recorded for this exact site episode, or {@code null}. */
    public synchronized CatalogIdentity standardFor(CatalogIdentity site) {
        if (site == null) return null;
        Mapping mapping = bySite.get(keyOf(site));
        return mapping == null ? null : mapping.standard;
    }

    public synchronized int size() {
        return bySite.size();
    }

    /** Reuse requires the exact provider-scoped work as well as a compatible ordinal. */
    public synchronized CatalogIdentity standardEpisodeAtSort(CatalogIdentity siteSubject, double sort,
                                                              String requestedLabel, long requestedDurationMs) {
        if (siteSubject == null || !"subject".equals(siteSubject.kind) || !Double.isFinite(sort)) return null;
        CatalogIdentity found = null;
        for (Mapping mapping : bySite.values()) {
            if (!siteSubject.equals(mapping.siteSubject)) continue;
            if (Double.isNaN(mapping.sort) || Math.abs(mapping.sort - sort) >= 0.0001d) continue;
            if (!OrdinalReusePolicy.compatible(mapping.siteLabel, requestedLabel,
                    mapping.siteDurationMs, requestedDurationMs)) continue;
            if (found != null && !found.equals(mapping.standard)) return null;
            found = mapping.standard;
        }
        return found;
    }

    private static String escape(String text) {
        if (text == null) return "";
        return text.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n");
    }

    private static String unescape(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            if (c == '\\' && index + 1 < text.length()) {
                char next = text.charAt(++index);
                out.append(next == 't' ? '\t' : next == 'n' ? '\n' : next);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** The standard subject recorded for a site subject (any episode of it), or {@code null}. */
    public synchronized CatalogIdentity standardSubjectFor(CatalogIdentity siteSubject) {
        if (siteSubject == null) return null;
        for (Mapping mapping : bySite.values())
            if (mapping.siteSubject != null && mapping.siteSubject.key.equals(siteSubject.key))
                return mapping.standard;
        return null;
    }

    /** Record a mapping and write the whole file atomically. Returns false when nothing changed. */
    public synchronized boolean put(CatalogIdentity site, CatalogIdentity standard, long matchedAtMs)
            throws IOException {
        return put(site, null, Double.NaN, standard, matchedAtMs);
    }

    /** Record a mapping including the site subject and ordinal used for cross-source reuse. */
    public synchronized boolean put(CatalogIdentity site, CatalogIdentity siteSubject, double sort,
                                    CatalogIdentity standard, long matchedAtMs) throws IOException {
        return put(site, siteSubject, sort, standard, matchedAtMs, "", 0L);
    }

    /** As above, also remembering the site's label and duration so ordinal reuse can be checked. */
    public synchronized boolean put(CatalogIdentity site, CatalogIdentity siteSubject, double sort,
                                    CatalogIdentity standard, long matchedAtMs,
                                    String label, long durationMs) throws IOException {
        if (site == null || standard == null || site.remoteKey == null || standard.remoteKey == null)
            return false;
        Mapping previous = bySite.get(keyOf(site));
        if (previous != null && previous.standard.key.equals(standard.key)
                && (Double.isNaN(sort) || Math.abs(previous.sort - sort) < 0.0001d)
                && (siteSubject == null || previous.siteSubject != null
                && previous.siteSubject.key.equals(siteSubject.key))) return false;
        bySite.remove(keyOf(site));
        bySite.put(keyOf(site), new Mapping(site, standard, siteSubject, sort, matchedAtMs,
                label, durationMs));
        while (bySite.size() > MAX_ENTRIES) {
            java.util.Iterator<Map.Entry<String, Mapping>> it = bySite.entrySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); }
        }
        write();
        return true;
    }

    /** Forget one site episode's mapping. Returns true when a row was actually removed. */
    public synchronized boolean remove(CatalogIdentity site) throws IOException {
        if (site == null || site.remoteKey == null) return false;
        if (bySite.remove(keyOf(site)) == null) return false;
        write();
        return true;
    }

    private void write() throws IOException {
        StringBuilder text = new StringBuilder();
        for (Mapping mapping : bySite.values())
            text.append(mapping.site.provider).append('\t')
                    .append(mapping.site.kind).append('\t')
                    .append(mapping.site.remoteKey).append('\t')
                    .append(mapping.siteSubject == null ? "" : mapping.siteSubject.provider)
                    .append('\t')
                    .append(mapping.siteSubject == null ? "" : mapping.siteSubject.remoteKey)
                    .append('\t')
                    .append(Double.isNaN(mapping.sort) ? "" : Double.toString(mapping.sort))
                    .append('\t')
                    .append(mapping.standard.provider).append('\t')
                    .append(mapping.standard.kind).append('\t')
                    .append(mapping.standard.remoteKey).append('\t')
                    .append(mapping.matchedAtMs).append('\t')
                    .append(escape(mapping.siteLabel)).append('\t')
                    .append(mapping.siteDurationMs).append('\n');
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new IOException("mapping directory unavailable");
        File temp = new File(file.getParentFile(), FILE_NAME + ".tmp");
        Files.write(temp.toPath(), text.toString().getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Read-only view for diagnostics. */
    public synchronized List<Mapping> mappings() {
        return new ArrayList<>(bySite.values());
    }
}
