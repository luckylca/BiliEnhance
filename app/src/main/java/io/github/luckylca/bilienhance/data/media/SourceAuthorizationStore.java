package io.github.luckylca.bilienhance.data.media;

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
 * Records that the operator authorized a specific source the APK does not ship.
 *
 * <p>This is deliberately only a record. It answers the {@code operatorAuthorized} argument of
 * {@link SourceAdmissionPolicy} so a feed-only source stops being reported as {@code not_authorized}, and
 * nothing else: the executable allowlist ({@code MediaPlaybackAuthorization}) is a separate gate that this
 * class cannot widen, so an authorized source still cannot play media. That split matters - a subscription
 * must never be able to promote itself into the executable set, and a record written by mistake must not be
 * able to do it either.
 *
 * <p>Format: {@code stableKey, authorizedAtMs, note}, one tab-separated line each. The note is required so an
 * entry always carries why it was written. Writes are atomic, the file is bounded at {@link #MAX_ENTRIES},
 * and a malformed line is skipped rather than failing the load.
 */
public final class SourceAuthorizationStore {
    static final int MAX_ENTRIES = 100;
    private static final String FILE_NAME = "source-authorizations.tsv";

    /** One recorded authorization. */
    public static final class Entry {
        public final String stableKey;
        public final long authorizedAtMs;
        public final String note;

        Entry(String stableKey, long authorizedAtMs, String note) {
            this.stableKey = stableKey;
            this.authorizedAtMs = authorizedAtMs;
            this.note = note;
        }
    }

    private final File file;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();

    public SourceAuthorizationStore(File directory) {
        this.file = new File(directory, FILE_NAME);
    }

    public synchronized void load() {
        entries.clear();
        if (!file.isFile()) return;
        List<String> lines;
        try {
            lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            return;
        }
        for (String line : lines) {
            String[] parts = line.split("\t", -1);
            if (parts.length != 3 || parts[0].isEmpty() || parts[2].isEmpty()) continue;
            try {
                entries.put(parts[0], new Entry(parts[0], Long.parseLong(parts[1]), parts[2]));
            } catch (NumberFormatException malformed) {
                // Skip one bad line; never lose the rest over it.
            }
        }
        while (entries.size() > MAX_ENTRIES) {
            java.util.Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); }
        }
    }

    /** True only for an entry that carries both a key and a reason. */
    public synchronized boolean isAuthorized(String stableKey) {
        if (stableKey == null || stableKey.isEmpty()) return false;
        Entry entry = entries.get(stableKey);
        return entry != null && !entry.note.isEmpty();
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized List<String> authorizedKeys() {
        return new ArrayList<>(entries.keySet());
    }

    /**
     * Record an authorization. A blank note is rejected on purpose: an authorization without a stated reason
     * is not an authorization the operator can audit later.
     */
    public synchronized boolean authorize(String stableKey, String note, long authorizedAtMs)
            throws IOException {
        if (stableKey == null || stableKey.isEmpty()) return false;
        if (note == null || note.trim().isEmpty()) return false;
        Entry previous = entries.get(stableKey);
        if (previous != null && previous.note.equals(note)) return false;
        entries.remove(stableKey);
        entries.put(stableKey, new Entry(stableKey, authorizedAtMs, note.trim()));
        while (entries.size() > MAX_ENTRIES) {
            java.util.Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); }
        }
        write();
        return true;
    }

    public synchronized boolean revoke(String stableKey) throws IOException {
        if (stableKey == null || entries.remove(stableKey) == null) return false;
        write();
        return true;
    }

    private void write() throws IOException {
        StringBuilder text = new StringBuilder();
        for (Entry entry : entries.values())
            text.append(entry.stableKey).append('\t')
                    .append(entry.authorizedAtMs).append('\t')
                    .append(entry.note).append('\n');
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new IOException("authorization directory unavailable");
        File temp = new File(parent, FILE_NAME + ".tmp");
        Files.write(temp.toPath(), text.toString().getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
