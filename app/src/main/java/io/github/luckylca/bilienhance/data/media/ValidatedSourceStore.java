package io.github.luckylca.bilienhance.data.media;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/** Private, per-source revisions that have passed the caller's isolated validation workflow.
 * The store never turns an unknown subscription ID into a playback authorization. */
final class ValidatedSourceStore {
    private static final int MAX_BYTES = 256 * 1024;
    /** A failure streak older than this no longer counts towards a rollback. */
    static final long FAILURE_WINDOW_MS = 30L * 60L * 1000L;
    private final File directory;

    ValidatedSourceStore(File directory) { this.directory = directory; }

    /** The proof is bound to the precise definition, not merely the stable source ID. */
    static final class Evidence {
        final String revision;
        final long validatedAtMs;
        final boolean protocol, search, episode, mediaProbe;

        Evidence(String revision, long validatedAtMs, boolean protocol, boolean search,
                 boolean episode, boolean mediaProbe) {
            this.revision = revision;
            this.validatedAtMs = validatedAtMs;
            this.protocol = protocol;
            this.search = search;
            this.episode = episode;
            this.mediaProbe = mediaProbe;
        }
    }

    static String revision(AnimekoDefaultMediaSources.SourceConfig source) throws IOException {
        if (source == null) throw new IOException("source revision missing");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String data = source.stableKey() + "\n" + source.factoryId + "\n" + source.version
                    + "\n" + canonical(new JSONObject(source.argumentsJson), 0);
            byte[] bytes = digest.digest(data.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte b : bytes) result.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException | JSONException invalid) {
            throw new IOException("invalid source revision", invalid);
        }
    }

    private static String canonical(Object value, int depth) throws IOException, JSONException {
        if (depth > 64) throw new IOException("source configuration too deeply nested");
        if (value == null || value == JSONObject.NULL) return "null";
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            java.util.ArrayList<String> keys = new java.util.ArrayList<>();
            java.util.Iterator<String> iterator = object.keys();
            while (iterator.hasNext()) keys.add(iterator.next());
            java.util.Collections.sort(keys);
            StringBuilder result = new StringBuilder("{");
            for (String key : keys) {
                if (result.length() > 1) result.append(',');
                result.append(JSONObject.quote(key)).append(':')
                        .append(canonical(object.get(key), depth + 1));
            }
            return result.append('}').toString();
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            StringBuilder result = new StringBuilder("[");
            for (int i = 0; i < array.length(); i++) {
                if (i != 0) result.append(',');
                result.append(canonical(array.get(i), depth + 1));
            }
            return result.append(']').toString();
        }
        if (value instanceof String) return JSONObject.quote((String) value);
        if (value instanceof Boolean) return value.toString();
        if (value instanceof Number) {
            try {
                return new java.math.BigDecimal(value.toString()).stripTrailingZeros().toPlainString();
            } catch (NumberFormatException invalid) {
                throw new IOException("invalid numeric source configuration", invalid);
            }
        }
        throw new IOException("unsupported source configuration value");
    }

    boolean promote(AnimekoDefaultMediaSources.SourceConfig bundled,
            AnimekoDefaultMediaSources.SourceConfig candidate, Evidence evidence) throws IOException {
        synchronized (ValidatedSourceStore.class) {
            return promoteLocked(bundled, candidate, evidence);
        }
    }

    private boolean promoteLocked(AnimekoDefaultMediaSources.SourceConfig bundled,
            AnimekoDefaultMediaSources.SourceConfig candidate, Evidence evidence) throws IOException {
        if (!eligible(bundled, candidate, evidence)) return false;
        JSONObject old = readFile(bundled);
        try {
            JSONObject next = new JSONObject();
            next.put("schema", 1);
            JSONObject current = old == null ? null : old.optJSONObject("current");
            // Preserve only a revision which remains valid for this bundled identity.
            if (decode(bundled, current) == null && old != null)
                current = old.optJSONObject("previous");
            if (decode(bundled, current) != null) next.put("previous", current);
            next.put("current", encode(bundled, candidate, evidence.validatedAtMs));
            byte[] body = next.toString().getBytes(StandardCharsets.UTF_8);
            if (body.length > MAX_BYTES) return false;
            if (!directory.isDirectory() && !directory.mkdirs()) return false;
            writeAtomically(file(bundled), body);
            return true;
        } catch (JSONException malformed) {
            throw new IOException("unable to persist source revision", malformed);
        }
    }

    /** Consecutive runtime failures a promoted revision may show before it is rolled back. */
    static final int FAILURES_BEFORE_ROLLBACK = 3;

    /** What a recorded runtime failure did to the stored revision set. */
    enum FailureOutcome { NO_PROMOTION, KEPT, ROLLED_BACK, BLOCKED }

    /**
     * Record one runtime failure of the revision currently in force.
     *
     * <p>Only a revision this module promoted can be rolled back: the bundled definition is the
     * floor and is never demoted. A single failure is treated as network noise (these sources fail
     * routinely on transport), so {@link #FAILURES_BEFORE_ROLLBACK} consecutive failures are needed,
     * and any success clears the count. Rolling back restores the previously validated revision
     * when there is one, and otherwise blocks the source back to its bundled definition rather than
     * leaving a failing revision in force.
     */
    FailureOutcome recordFailure(AnimekoDefaultMediaSources.SourceConfig bundled, String reason,
                                 long nowMs) throws IOException {
        synchronized (ValidatedSourceStore.class) {
            if (bundled == null || !MediaPlaybackAuthorization.isKnownSourceKey(bundled.stableKey()))
                return FailureOutcome.NO_PROMOTION;
            JSONObject saved = readFile(bundled);
            if (saved == null) return FailureOutcome.NO_PROMOTION;
            JSONObject current = saved.optJSONObject("current");
            if (current == null || decode(bundled, current) == null)
                return FailureOutcome.NO_PROMOTION;
            try {
            long failedAtMs = saved.optLong("failedAtMs", 0L);
            int failures = nowMs >= failedAtMs
                    && (failedAtMs == 0L || nowMs - failedAtMs <= FAILURE_WINDOW_MS)
                    ? saved.optInt("failures", 0) : 0;
            failures++;
            saved.put("failedAtMs", nowMs);
            saved.put("failures", failures);
            FailureOutcome outcome = FailureOutcome.KEPT;
            if (failures >= FAILURES_BEFORE_ROLLBACK) {
                JSONObject rejected = new JSONObject();
                rejected.put("record", current);
                rejected.put("reason", boundedReason(reason));
                rejected.put("rejectedAtMs", nowMs);
                saved.put("rejected", rejected);
                JSONObject previous = saved.optJSONObject("previous");
                if (previous != null && decode(bundled, previous) != null) {
                    saved.put("current", previous);
                    saved.remove("previous");
                    outcome = FailureOutcome.ROLLED_BACK;
                } else {
                    saved.remove("current");
                    outcome = FailureOutcome.BLOCKED;
                }
                saved.remove("failures");
                saved.remove("failedAtMs");
            }
            writeFile(bundled, saved);
            return outcome;
            } catch (JSONException malformed) {
                throw new IOException("unable to record source failure", malformed);
            }
        }
    }

    /** A success clears the consecutive-failure count for the revision in force. */
    void noteSuccess(AnimekoDefaultMediaSources.SourceConfig bundled) throws IOException {
        synchronized (ValidatedSourceStore.class) {
            JSONObject saved = readFile(bundled);
            if (saved == null || saved.optInt("failures", 0) == 0) return;
            saved.remove("failures");
            saved.remove("failedAtMs");
            writeFile(bundled, saved);
        }
    }

    /** Diagnostics for one source: what is in force, what can be restored, what was rejected. */
    static final class RevisionState {
        final String currentRevision;
        final String previousRevision;
        final String rejectedRevision;
        final String rejectedReason;
        final int failures;

        RevisionState(String currentRevision, String previousRevision, String rejectedRevision,
                      String rejectedReason, int failures) {
            this.currentRevision = currentRevision;
            this.previousRevision = previousRevision;
            this.rejectedRevision = rejectedRevision;
            this.rejectedReason = rejectedReason;
            this.failures = failures;
        }

        String describe() {
            return "current=" + shortRevision(currentRevision)
                    + " previous=" + shortRevision(previousRevision)
                    + " rejected=" + shortRevision(rejectedRevision)
                    + " failures=" + failures
                    + (rejectedReason.isEmpty() ? "" : " reason=" + rejectedReason);
        }
    }

    RevisionState state(AnimekoDefaultMediaSources.SourceConfig bundled) throws IOException {
        synchronized (ValidatedSourceStore.class) {
            JSONObject saved = readFile(bundled);
            if (saved == null) return new RevisionState("", "", "", "", 0);
            JSONObject rejected = saved.optJSONObject("rejected");
            JSONObject rejectedRecord = rejected == null ? null : rejected.optJSONObject("record");
            return new RevisionState(
                    saved.optJSONObject("current") == null ? ""
                            : saved.optJSONObject("current").optString("revision", ""),
                    saved.optJSONObject("previous") == null ? ""
                            : saved.optJSONObject("previous").optString("revision", ""),
                    rejectedRecord == null ? "" : rejectedRecord.optString("revision", ""),
                    rejected == null ? "" : boundedReason(rejected.optString("reason", "")),
                    saved.optInt("failures", 0));
        }
    }

    private void writeFile(AnimekoDefaultMediaSources.SourceConfig bundled, JSONObject body)
            throws IOException {
        byte[] encoded = body.toString().getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_BYTES) return;
        if (!directory.isDirectory() && !directory.mkdirs()) return;
        writeAtomically(file(bundled), encoded);
    }

    /**
     * Replace one store file in a single step.
     *
     * <p>The class stays free of Android APIs so the promotion and rollback rules can be exercised
     * on the JVM, where a half-written revision file is exactly the kind of defect that has to be
     * provable rather than assumed.
     */
    private static void writeAtomically(File target, byte[] body) throws IOException {
        File temp = new File(target.getPath() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temp)) {
            output.write(body);
            output.getFD().sync();
        }
        try {
            java.nio.file.Files.move(temp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            if (!temp.renameTo(target)) throw new IOException("unable to replace source revision");
        }
    }

    private static String boundedReason(String reason) {
        if (reason == null) return "unknown";
        String cleaned = reason.replaceAll("[^A-Za-z0-9_.:-]", "").trim();
        if (cleaned.isEmpty()) return "unknown";
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    private static String shortRevision(String revision) {
        if (revision == null || revision.isEmpty()) return "-";
        return revision.substring(0, Math.min(8, revision.length()));
    }

    AnimekoDefaultMediaSources.SourceConfig load(
            AnimekoDefaultMediaSources.SourceConfig bundled) throws IOException {
        synchronized (ValidatedSourceStore.class) {
            return loadLocked(bundled);
        }
    }

    private AnimekoDefaultMediaSources.SourceConfig loadLocked(
            AnimekoDefaultMediaSources.SourceConfig bundled) throws IOException {
        JSONObject saved = readFile(bundled);
        if (saved == null) return bundled;
        AnimekoDefaultMediaSources.SourceConfig current = decode(bundled,
                saved.optJSONObject("current"));
        if (current != null) return current;
        AnimekoDefaultMediaSources.SourceConfig previous = decode(bundled,
                saved.optJSONObject("previous"));
        return previous == null ? bundled : previous;
    }

    static boolean eligible(AnimekoDefaultMediaSources.SourceConfig bundled,
            AnimekoDefaultMediaSources.SourceConfig candidate, Evidence evidence) throws IOException {
        // Structural defects block promotion; unimplemented preferences do not, because the module
        // already runs its own bundled definitions that carry them. They are recorded instead.
        return compatible(bundled, candidate)
                && SourceProtocolValidator.structuralIssue(candidate) == null
                && evidence != null && evidence.validatedAtMs > 0
                && evidence.protocol && evidence.search && evidence.episode && evidence.mediaProbe
                && revision(candidate).equals(evidence.revision);
    }

    private static boolean compatible(AnimekoDefaultMediaSources.SourceConfig bundled,
            AnimekoDefaultMediaSources.SourceConfig candidate) {
        return bundled != null && candidate != null
                && MediaPlaybackAuthorization.isKnownSourceKey(bundled.stableKey())
                && bundled.stableKey().equals(candidate.stableKey())
                && bundled.factoryId.equals(candidate.factoryId)
                && bundled.version == candidate.version;
    }

    private JSONObject encode(AnimekoDefaultMediaSources.SourceConfig bundled,
            AnimekoDefaultMediaSources.SourceConfig source, long validatedAtMs)
            throws JSONException, IOException {
        JSONObject entry = new JSONObject();
        entry.put("id", source.id);
        entry.put("factoryId", source.factoryId);
        entry.put("version", source.version);
        entry.put("arguments", new JSONObject(source.argumentsJson));
        JSONArray ignored = new JSONArray();
        for (String preference : SourceProtocolValidator.ignoredPreferences(source))
            ignored.put(preference);
        entry.put("ignoredPreferences", ignored);
        JSONObject record = new JSONObject();
        record.put("entry", entry);
        record.put("revision", revision(source));
        record.put("bundleRevision", revision(bundled));
        record.put("validatedAtMs", validatedAtMs);
        return record;
    }

    private AnimekoDefaultMediaSources.SourceConfig decode(
            AnimekoDefaultMediaSources.SourceConfig bundled, JSONObject record) throws IOException {
        if (bundled == null || record == null || record.optLong("validatedAtMs", 0) <= 0
                || !revision(bundled).equals(record.optString("bundleRevision", "")))
            return null;
        try {
            JSONObject entry = record.optJSONObject("entry");
            if (entry == null) return null;
            JSONObject feed = new JSONObject();
            feed.put("mediaSources", new JSONArray().put(entry));
            List<AnimekoDefaultMediaSources.SourceConfig> parsed =
                    AnimekoDefaultMediaSources.parseFeed(bundled.subscriptionId,
                            feed.toString().getBytes(StandardCharsets.UTF_8));
            if (parsed.size() != 1) return null;
            AnimekoDefaultMediaSources.SourceConfig candidate = parsed.get(0);
            return compatible(bundled, candidate) && SourceProtocolValidator.check(candidate).isEmpty()
                    && revision(candidate).equals(record.optString("revision", "")) ? candidate : null;
        } catch (JSONException | IOException invalid) {
            return null;
        }
    }

    private JSONObject readFile(AnimekoDefaultMediaSources.SourceConfig bundled) throws IOException {
        if (bundled == null || !MediaPlaybackAuthorization.isKnownSourceKey(bundled.stableKey()))
            return null;
        try (InputStream input = new java.io.FileInputStream(file(bundled))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (out.size() + count > MAX_BYTES) return null;
                out.write(buffer, 0, count);
            }
            JSONObject result = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            return result.optInt("schema", 0) == 1 ? result : null;
        } catch (IOException | JSONException invalid) {
            return null;
        }
    }

    private File file(AnimekoDefaultMediaSources.SourceConfig bundled) throws IOException {
        // IDs from remote data are never used as path components.
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest(bundled.stableKey().getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder("source-");
            for (byte b : bytes) name.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
            return new File(directory, name.append(".json").toString());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 unavailable", impossible);
        }
    }
}
