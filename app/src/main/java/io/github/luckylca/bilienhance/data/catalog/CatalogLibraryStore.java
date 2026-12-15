package io.github.luckylca.bilienhance.data.catalog;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Device-local subject library. Owned exclusively by :catalog, independent of Bilibili accounts. */
public final class CatalogLibraryStore {
    private static final Object LOCK = new Object();
    private static final int MAX_ROWS = 2000;
    private final File file;
    public CatalogLibraryStore(File file) { this.file = file; }

    public static CatalogIdentity subject(String value) {
        String[] parts = value == null ? new String[0] : value.split(":", 3);
        if (parts.length != 3) throw new IllegalArgumentException("invalid library identity");
        CatalogIdentity id = CatalogIdentity.fromSource(parts[0], parts[1], parts[2]);
        if (!"subject".equals(id.kind) || !("animeko".equals(id.provider)
                || "bangumi".equals(id.provider) || AnimekoMediaSourceCatalog.isSourceProvider(id.provider)))
            throw new IllegalArgumentException("unsupported library subject");
        return id;
    }

    public static final class Entry {
        public final CatalogIdentity identity, origin;
        public final String title, query, sourceName, sourceTitle;
        public final boolean favorite, following;
        public final long updated;
        public Entry(String identity, String title, String query, String sourceName,
                String sourceTitle, String origin, boolean favorite, boolean following, long updated) {
            this.identity = subject(identity);
            this.origin = origin == null || origin.isEmpty() ? null : subject(origin);
            if (this.origin != null && !"animeko".equals(this.origin.provider))
                throw new IllegalArgumentException("invalid canonical origin");
            this.title = clean(title, 300); this.query = clean(query, 120);
            this.sourceName = clean(sourceName, 80); this.sourceTitle = clean(sourceTitle, 160);
            if (this.title.isEmpty() || (AnimekoMediaSourceCatalog.isSourceProvider(this.identity.provider)
                    && this.query.isEmpty())) throw new IllegalArgumentException("missing library route context");
            this.favorite = favorite; this.following = following; this.updated = Math.max(0, updated);
        }
    }

    public Entry get(CatalogIdentity id) throws IOException {
        synchronized (LOCK) { return read().get(id.key); }
    }
    public List<Entry> list(boolean following) throws IOException {
        synchronized (LOCK) {
            ArrayList<Entry> rows = new ArrayList<>();
            for (Entry row : read().values()) if (following ? row.following : row.favorite) rows.add(row);
            rows.sort(Comparator.comparingLong((Entry e) -> e.updated).reversed().thenComparing(e -> e.identity.key));
            return rows;
        }
    }
    /** Explicit set is retry-safe; changing one list never clears membership in the other. */
    public Entry set(Entry metadata, boolean followList, boolean selected) throws IOException {
        synchronized (LOCK) {
            Map<String, Entry> rows = read(); Entry old = rows.get(metadata.identity.key);
            boolean favorite = followList ? old != null && old.favorite : selected;
            boolean following = followList ? selected : old != null && old.following;
            Entry row = new Entry(metadata.identity.key, metadata.title, metadata.query, metadata.sourceName,
                    metadata.sourceTitle, metadata.origin == null ? "" : metadata.origin.key,
                    favorite, following, System.currentTimeMillis());
            if (favorite || following) rows.put(row.identity.key, row); else rows.remove(row.identity.key);
            if (rows.size() > MAX_ROWS) throw new IOException("library full");
            write(rows); return row;
        }
    }
    private Map<String, Entry> read() throws IOException {
        LinkedHashMap<String, Entry> rows = new LinkedHashMap<>();
        if (!file.exists()) return rows;
        Properties p = new Properties();
        try (InputStream in = new FileInputStream(file)) { p.load(in); }
        try {
            if (!"1".equals(p.getProperty("version"))) throw new IllegalArgumentException("version");
            int size = Integer.parseInt(p.getProperty("count"));
            if (size < 0 || size > MAX_ROWS) throw new IllegalArgumentException("count");
            for (int i = 0; i < size; i++) {
                String k = i + ".";
                Entry e = new Entry(p.getProperty(k+"id"), p.getProperty(k+"title"), p.getProperty(k+"query"),
                        p.getProperty(k+"source"), p.getProperty(k+"sourceTitle"), p.getProperty(k+"origin"),
                        flag(p.getProperty(k+"favorite")), flag(p.getProperty(k+"following")),
                        Long.parseLong(p.getProperty(k+"updated")));
                if ((!e.favorite && !e.following) || rows.put(e.identity.key, e) != null)
                    throw new IllegalArgumentException("invalid membership");
            }
        } catch (RuntimeException invalid) { throw new IOException("library data invalid", invalid); }
        return rows;
    }
    private static boolean flag(String value) {
        if (!"true".equals(value) && !"false".equals(value)) throw new IllegalArgumentException("flag");
        return Boolean.parseBoolean(value);
    }
    private void write(Map<String, Entry> rows) throws IOException {
        File parent = file.getAbsoluteFile().getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("library directory unavailable");
        Properties p = new Properties(); p.setProperty("version", "1"); p.setProperty("count", ""+rows.size());
        int i = 0;
        for (Entry e : rows.values()) {
            String k = i++ + ".";
            p.setProperty(k+"id", e.identity.key); p.setProperty(k+"title", e.title); p.setProperty(k+"query", e.query);
            p.setProperty(k+"source", e.sourceName); p.setProperty(k+"sourceTitle", e.sourceTitle);
            p.setProperty(k+"origin", e.origin == null ? "" : e.origin.key);
            p.setProperty(k+"favorite", ""+e.favorite); p.setProperty(k+"following", ""+e.following);
            p.setProperty(k+"updated", ""+e.updated);
        }
        File temp = File.createTempFile("library-", ".tmp", parent);
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) { p.store(out, "Local catalog library"); out.getFD().sync(); }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { if (temp.exists()) temp.delete(); }
    }
    private static String clean(String value, int max) {
        String s = value == null ? "" : value.trim();
        if (s.length() > max) throw new IllegalArgumentException("library metadata too long");
        for (int i=0;i<s.length();i++) if (Character.isISOControl(s.charAt(i)))
            throw new IllegalArgumentException("library metadata control character");
        return s;
    }
}
