package io.github.luckylca.bilienhance.data.media;

import android.content.Context;
import android.util.Log;

import android.os.CancellationSignal;
import android.util.AtomicFile;

import io.github.luckylca.bilienhance.data.catalog.AnimekoMediaSourceCatalog;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

/**
 * Loads Animeko's built-in source subscriptions in the isolated module process.
 * This class only discovers and validates configuration; it does not execute a site or Spider.
 */
public final class AnimekoDefaultMediaSources {
    private static final String TAG = "BiliCacheFixSources";
    private static final String USER_AGENT =
            "BiliCacheFix/1.54 (Android; Animeko default source configuration adapter)";
    private static final long CACHE_TTL_MS = 60L * 60L * 1000L;
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_SOURCES_PER_FEED = 64;
    private static final int MAX_TOTAL_SOURCES = 96;
    private static final String CUSTOM_GROUP = "custom";
    private static final String[] FEED_IDS = {"bt1", "css1"};
    private static final String[] FEED_URLS = {
            "https://sub.creamycake.org/v1/bt1.json",
            "https://sub.creamycake.org/v1/css1.json"
    };
    private static final Map<String, CachedFeed> FEED_CACHE = new LinkedHashMap<>();
    private static Snapshot executableSnapshot;

    private AnimekoDefaultMediaSources() {}

    /** Load only the APK-pinned definitions; user/source subscription refreshes are not used
     * to populate the built-in search catalog or playback identities. */
    public static Snapshot loadPinnedBundled(Context context) throws IOException {
        Map<String, List<SourceConfig>> embedded = loadEmbeddedFeeds(context);
        ArrayList<SourceConfig> combined = new ArrayList<>();
        for (String feedId : FEED_IDS)
            appendBounded(combined, embedded.getOrDefault(feedId, Collections.emptyList()));
        return new Snapshot(combined, Collections.emptyList(), Collections.emptyList());
    }

    /** Capture one immutable executable revision set for this catalog process. Updates are
     * staged for the next process, so search results cannot change rules halfway through a
     * detail or playback session. Only locally validated, authorized revisions are considered. */
    public static synchronized Snapshot loadExecutable(Context context) throws IOException {
        if (context == null) throw new IOException("source application context missing");
        if (executableSnapshot == null) {
            Snapshot bundled = loadPinnedBundled(context);
            ValidatedSourceStore store = storeFor(context);
            ArrayList<SourceConfig> sources = new ArrayList<>(applyValidated(bundled.sources, store));
            List<SourceConfig> custom = loadEmbeddedFeed(context, CUSTOM_GROUP,
                    "custom-media-sources/defaults.json");
            for (SourceConfig source : custom) {
                if (source.isSiteSource() && SourceProtocolValidator.structuralIssue(source) == null)
                    sources.add(source);
            }
            executableSnapshot = new Snapshot(sources, Collections.emptyList(), Collections.emptyList());
        }
        return executableSnapshot;
    }

    /** Ids whose revision currently has an open failure streak; keeps the success path disk-free. */
    private static final java.util.Set<String> FAILING_SOURCES =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private static ValidatedSourceStore storeFor(Context context) {
        return new ValidatedSourceStore(
                new File(context.getFilesDir(), "validated-source-revisions"));
    }

    /** The pinned bundled definition for one source provider id, or {@code null}. */
    private static SourceConfig pinnedFor(Context context, String providerId) throws IOException {
        if (context == null || providerId == null
                || !AnimekoMediaSourceCatalog.isSourceProvider(providerId)) return null;
        for (SourceConfig source : loadPinnedBundled(context).sources)
            if (providerId.equals(AnimekoMediaSourceCatalog.providerId(source))) return source;
        return null;
    }

    /**
     * Runtime outcome of one request against a site source.
     *
     * <p>This is the only place a promoted revision can be demoted, and it demotes only on
     * repeated failure of the revision this module itself put in force: the bundled definition is
     * the floor and is never touched, and a single failure is network noise on these sources. A
     * rollback takes effect for the next catalog process, which is why the executable snapshot is
     * dropped rather than rewritten mid-session.
     */
    public static void recordSourceOutcome(Context context, String providerId, boolean ok,
            String reason) {
        if (context == null || providerId == null) return;
        try {
            SourceConfig bundled = pinnedFor(context, providerId);
            if (bundled == null) return;
            String key = bundled.stableKey();
            ValidatedSourceStore store = storeFor(context);
            if (ok) {
                if (!FAILING_SOURCES.remove(key)) return;
                store.noteSuccess(bundled);
                return;
            }
            FAILING_SOURCES.add(key);
            ValidatedSourceStore.FailureOutcome outcome = store.recordFailure(bundled,
                    reason == null ? "unknown" : reason, System.currentTimeMillis());
            if (outcome == ValidatedSourceStore.FailureOutcome.KEPT
                    || outcome == ValidatedSourceStore.FailureOutcome.NO_PROMOTION) return;
            executableSnapshot = null;
            Log.w(TAG, "sourceRevision"
                    + (outcome == ValidatedSourceStore.FailureOutcome.ROLLED_BACK
                    ? "RolledBack" : "Blocked")
                    + " provider=" + providerId + " reason="
                    + (reason == null ? "unknown" : reason));
        } catch (IOException | RuntimeException ignored) {
            // Accounting must never turn a catalog request into a failure of its own.
        }
    }

    /**
     * Promote a remote revision of a pinned source after this device proved the whole ladder on it.
     *
     * <p>{@link ValidatedSourceStore#promote} was until now reachable only from tests, so a real
     * subscription update could never take effect: the store's rollback half ran, its promotion half
     * never did. This is the missing input side. It is deliberately conservative - it only considers a
     * revision the fetched feed actually carries and that differs from the pinned definition, re-runs
     * the structural gate, and requires the caller to have seen search, episodes and a media route on
     * this source. Nothing here fetches: if the feed has not been loaded there is simply no candidate
     * and no promotion, which keeps a hot catalog path off the network.
     */
    private static volatile SourceAuthorizationStore AUTHORIZATIONS;

    /** Operator-written authorizations; read-only here, and they never widen the executable allowlist. */
    static SourceAuthorizationStore authorizations(Context context) {
        if (AUTHORIZATIONS == null) {
            SourceAuthorizationStore store = new SourceAuthorizationStore(context.getFilesDir());
            store.load();
            AUTHORIZATIONS = store;
        }
        return AUTHORIZATIONS;
    }

    public static void promoteValidatedRevision(Context context, SourceConfig source) {
        if (context == null || source == null) return;
        try {
            String providerId = AnimekoMediaSourceCatalog.providerIdFromSourceKey(source.stableKey());
            if (providerId.isEmpty()) return;
            SourceConfig bundled = pinnedFor(context, providerId);
            if (bundled == null) {
                // The feed carries this source but the APK does not, so it has no baseline to revise
                // and no admission either: promotion of a brand-new source needs an authorization
                // this module does not take from the feed itself.
                boolean authorized = authorizations(context).isAuthorized(source.stableKey());
                SourceAdmissionPolicy.Decision admission = SourceAdmissionPolicy.decide(
                        source.stableKey(),
                        MediaPlaybackAuthorization.isKnownSourceKey(source.stableKey()), authorized);
                Log.i(TAG, "sourcePromotionRefused provider=" + providerId
                        + " reason=" + admission.reason + " baseline=absent"
                        + " executable=" + MediaPlaybackAuthorization.isKnownSourceKey(
                        source.stableKey()));
                return;
            }
            CachedFeed remote = cacheFor("css1");
            if (remote == null) {
                Log.i(TAG, "sourcePromotionSkipped provider=" + providerId + " reason=no_feed");
                return;
            }
            SourceConfig candidate = null;
            for (SourceConfig item : remote.sources)
                if (bundled.stableKey().equals(item.stableKey())) { candidate = item; break; }
            if (candidate == null) {
                Log.i(TAG, "sourcePromotionSkipped provider=" + providerId + " reason=not_in_feed");
                return;
            }
            if (!ValidatedSourceStore.revision(candidate).equals(ValidatedSourceStore.revision(source))) {
                Log.i(TAG, "sourcePromotionSkipped provider=" + providerId + " reason=unverified_revision");
                return;
            }
            // Compare the normalized revision, not the raw fields: a feed that only reorders keys or
            // rewrites a number is the same source and must not be promoted as a new revision.
            if (ValidatedSourceStore.revision(candidate)
                    .equals(ValidatedSourceStore.revision(bundled))) {
                Log.i(TAG, "sourcePromotionSkipped provider=" + providerId + " reason=identical");
                return;
            }
            if (SourceProtocolValidator.structuralIssue(candidate) != null) {
                Log.w(TAG, "sourcePromotionRefused provider=" + providerId + " reason=structural");
                return;
            }
            ValidatedSourceStore store = storeFor(context);
            boolean promoted = store.promote(bundled, candidate,
                    new ValidatedSourceStore.Evidence(ValidatedSourceStore.revision(candidate),
                            System.currentTimeMillis(), true, true, true, true));
            Log.i(TAG, (promoted ? "sourceRevisionPromoted" : "sourcePromotionRefused")
                    + " provider=" + providerId + " feedAtMs=" + remote.fetchedAtMs);
            if (promoted) executableSnapshot = null;
        } catch (IOException | RuntimeException ignored) {
            // Promotion accounting must never turn a catalog request into a failure of its own.
        }
    }


    /** Per-source revision diagnostics for the lab entry; values are provider-scoped ids only. */
    public static String describeRevisions(Context context) {
        if (context == null) return "";
        StringBuilder text = new StringBuilder();
        try {
            ValidatedSourceStore store = storeFor(context);
            CachedFeed feed = cacheFor("css1");
            int feedOnly = 0;
            int authorizedOnly = 0;
            if (feed != null) {
                java.util.Set<String> pinnedKeys = new java.util.HashSet<>();
                for (SourceConfig item : loadPinnedBundled(context).sources)
                    pinnedKeys.add(item.stableKey());
                for (SourceConfig item : feed.sources)
                    if (!pinnedKeys.contains(item.stableKey())
                            && !SourceAdmissionPolicy.decide(item.stableKey(), false, false).admitted) {
                        if (authorizations(context).isAuthorized(item.stableKey())) authorizedOnly++;
                        else feedOnly++;
                    }
            }
            if (authorizedOnly > 0) text.append("；另有 ").append(authorizedOnly)
                    .append(" 个源已获操作者授权但仍不可执行（可执行白名单未变）");
            if (feedOnly > 0) text.append("；订阅中有 ").append(feedOnly)
                    .append(" 个源不在固定白名单内（未授权，不可执行，也不会被晋升）");
            for (SourceConfig source : loadPinnedBundled(context).sources) {
                String providerId = AnimekoMediaSourceCatalog.providerId(source);
                if (providerId.isEmpty()) continue;
                ValidatedSourceStore.RevisionState state = store.state(source);
                if (state.currentRevision.isEmpty() && state.rejectedRevision.isEmpty()) continue;
                if (text.length() > 0) text.append('\n');
                text.append(providerId).append(' ').append(state.describe());
            }
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
        return text.toString();
    }

    static List<SourceConfig> applyValidated(List<SourceConfig> bundled,
            ValidatedSourceStore store) {
        ArrayList<SourceConfig> result = new ArrayList<>();
        for (SourceConfig source : bundled) {
            try {
                result.add(store.load(source));
            } catch (IOException invalid) {
                result.add(source);
            }
        }
        return Collections.unmodifiableList(result);
    }

    public static Snapshot load(Context context, CancellationSignal signal) throws IOException {
        return load(context, signal, false);
    }

    public static Snapshot load(Context context, CancellationSignal signal, boolean forceRefresh)
            throws IOException {
        List<SourceConfig> combined = new ArrayList<>();
        List<String> failedFeeds = new ArrayList<>();
        List<SourceUpdate> updates = new ArrayList<>();
        IOException firstError = null;
        Map<String, List<SourceConfig>> embeddedFeeds = loadEmbeddedFeeds(context);
        long now = System.currentTimeMillis();
        for (int i = 0; i < FEED_URLS.length; i++) {
            throwIfCanceled(signal);
            String feedId = FEED_IDS[i];
            List<SourceConfig> bundled = embeddedFeeds.getOrDefault(
                    feedId, Collections.emptyList());
            boolean css = "css1".equals(feedId);
            List<SourceConfig> installed = css && context != null
                    ? applyValidated(bundled, storeFor(context)) : bundled;
            CachedFeed cached = cacheFor(feedId);
            if (cached == null && context != null) {
                cached = readPersistedFeed(context.getFilesDir(), feedId);
                if (cached != null) cache(feedId, cached);
            }
            if (!forceRefresh && cached != null && now >= cached.fetchedAtMs
                    && now - cached.fetchedAtMs <= CACHE_TTL_MS) {
                appendBounded(combined, mergeBundledAndRemote(bundled, cached.sources));
                if (css) updates.addAll(reviewUpdates(installed, cached.sources, cached.fetchedAtMs));
                continue;
            }
            try {
                byte[] body = requestWithAnimekoFallback(FEED_URLS[i], signal);
                List<SourceConfig> sources = parseFeed(feedId, body);
                if (!bundled.isEmpty() && sources.isEmpty())
                    throw new IOException("Animeko source subscription has no supported sources");
                throwIfCanceled(signal);
                long fetchedAtMs = System.currentTimeMillis();
                cache(feedId, new CachedFeed(sources, fetchedAtMs));
                if (context != null) writePersistedFeed(context.getFilesDir(), feedId, body);
                appendBounded(combined, mergeBundledAndRemote(bundled, sources));
                if (css) updates.addAll(reviewUpdates(installed, sources, fetchedAtMs));
            } catch (IOException e) {
                throwIfCanceled(signal);
                if (firstError == null) firstError = e;
                failedFeeds.add(feedId);
                List<SourceConfig> stale = cached != null ? cached.sources : Collections.emptyList();
                appendBounded(combined, mergeBundledAndRemote(bundled, stale));
                if (css && cached != null)
                    updates.addAll(reviewUpdates(installed, stale, cached.fetchedAtMs));
            } catch (JSONException e) {
                throwIfCanceled(signal);
                IOException wrapped = new IOException("Animeko source subscription format error", e);
                if (firstError == null) firstError = wrapped;
                failedFeeds.add(feedId);
                List<SourceConfig> stale = cached != null ? cached.sources : Collections.emptyList();
                appendBounded(combined, mergeBundledAndRemote(bundled, stale));
                if (css && cached != null)
                    updates.addAll(reviewUpdates(installed, stale, cached.fetchedAtMs));
            }
        }
        if (combined.isEmpty() && firstError != null) throw firstError;
        return new Snapshot(combined, failedFeeds, updates);
    }

    /** Read a staged, already-authorized definition for isolated diagnostics only. */
    public static SourceConfig pendingCandidate(Context context, String sourceKey,
            CancellationSignal signal) throws IOException {
        if (!MediaPlaybackAuthorization.isKnownSourceKey(sourceKey))
            throw new IOException("source_pending_authorization");
        load(context, signal);
        CachedFeed remote = cacheFor("css1");
        if (remote == null) throw new IOException("subscription_unavailable");
        SourceConfig baseline = null;
        for (SourceConfig source : loadPinnedBundled(context).sources)
            if (sourceKey.equals(source.stableKey())) baseline = source;
        if (baseline == null) throw new IOException("source_baseline_missing");
        for (SourceConfig source : remote.sources) {
            if (!sourceKey.equals(source.stableKey())) continue;
            if (!baseline.factoryId.equals(source.factoryId) || baseline.version != source.version)
                throw new IOException("source_unsupported_protocol");
            String issue = SourceProtocolValidator.check(source);
            if (!issue.isEmpty()) throw new IOException("source_protocol_" + issue);
            return source;
        }
        throw new IOException("source_not_in_subscription");
    }

    /** Compare by stable ID only. A changed definition is a candidate, never an automatic grant. */
    static List<SourceUpdate> reviewUpdates(List<SourceConfig> bundled,
            List<SourceConfig> remote, long fetchedAtMs) {
        LinkedHashMap<String, SourceConfig> originals = new LinkedHashMap<>();
        for (SourceConfig item : bundled) originals.put(item.stableKey(), item);
        Set<String> seen = new HashSet<>();
        ArrayList<SourceUpdate> result = new ArrayList<>();
        for (SourceConfig item : remote) {
            String key = item.stableKey();
            SourceConfig original = originals.get(key);
            seen.add(key);
            String status;
            if (original == null || !MediaPlaybackAuthorization.isKnownSourceKey(key)) {
                status = "pending_authorization";
            } else if (!original.factoryId.equals(item.factoryId)
                    || original.version != item.version) {
                status = "unsupported_protocol";
            } else {
                try {
                    status = sameJson(new JSONObject(original.argumentsJson),
                            new JSONObject(item.argumentsJson), 0) ? "unchanged" : "pending_validation";
                } catch (JSONException malformed) {
                    status = "invalid_configuration";
                }
            }
            String protocolIssue = "pending_validation".equals(status)
                    ? SourceProtocolValidator.check(item) : "";
            result.add(new SourceUpdate(key, item.factoryId, item.version, status, fetchedAtMs,
                    protocolIssue));
        }
        for (SourceConfig original : bundled) {
            if (!seen.contains(original.stableKey()))
                result.add(new SourceUpdate(original.stableKey(), original.factoryId,
                        original.version, "missing_from_subscription", fetchedAtMs, ""));
        }
        return Collections.unmodifiableList(result);
    }

    private static boolean sameJson(Object a, Object b, int depth) {
        if (depth > 64) return false;
        if (a == b) return true;
        if (a == null || b == null || a == JSONObject.NULL || b == JSONObject.NULL) return false;
        if (a instanceof JSONObject && b instanceof JSONObject) {
            JSONObject left = (JSONObject) a, right = (JSONObject) b;
            if (left.length() != right.length()) return false;
            java.util.Iterator<String> keys = left.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (!right.has(key) || !sameJson(left.opt(key), right.opt(key), depth + 1))
                    return false;
            }
            return true;
        }
        if (a instanceof JSONArray && b instanceof JSONArray) {
            JSONArray left = (JSONArray) a, right = (JSONArray) b;
            if (left.length() != right.length()) return false;
            for (int i = 0; i < left.length(); i++)
                if (!sameJson(left.opt(i), right.opt(i), depth + 1)) return false;
            return true;
        }
        if (a instanceof Number && b instanceof Number) {
            try {
                return new java.math.BigDecimal(a.toString())
                        .compareTo(new java.math.BigDecimal(b.toString())) == 0;
            } catch (NumberFormatException invalid) { return false; }
        }
        return a.equals(b);
    }

    private static Map<String, List<SourceConfig>> loadEmbeddedFeeds(Context context)
            throws IOException {
        LinkedHashMap<String, List<SourceConfig>> feeds = new LinkedHashMap<>();
        if (context == null) return feeds;
        for (String feedId : FEED_IDS) {
            feeds.put(feedId, loadEmbeddedFeed(context, feedId,
                    "animeko-default-sources/" + feedId + ".json"));
        }
        return Collections.unmodifiableMap(feeds);
    }

    private static List<SourceConfig> loadEmbeddedFeed(Context context, String feedId, String path)
            throws IOException {
        try (InputStream input = context.getAssets().open(path)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_RESPONSE_BYTES)
                    throw new IOException("embedded source feed exceeds bound");
                output.write(buffer, 0, count);
            }
            return parseFeed(feedId, output.toByteArray());
        } catch (FileNotFoundException missing) {
            return Collections.emptyList();
        } catch (JSONException invalid) {
            throw new IOException("embedded source feed is invalid: " + feedId, invalid);
        }
    }

    private static byte[] requestWithAnimekoFallback(String subscriptionUrl,
                                                      CancellationSignal signal)
            throws IOException {
        try {
            return request(subscriptionUrl, signal);
        } catch (IOException directError) {
            String proxyUrl = "https://api.animeko.org/v1/subs/proxy?url="
                    + URLEncoder.encode(subscriptionUrl, "UTF-8");
            try {
                return request(proxyUrl, signal);
            } catch (IOException proxyError) {
                proxyError.addSuppressed(directError);
                throw proxyError;
            }
        }
    }

    private static byte[] request(String address, CancellationSignal signal) throws IOException {
        if (!address.startsWith("https://sub.creamycake.org/v1/")
                && !address.startsWith("https://api.animeko.org/v1/subs/proxy?url="))
            throw new IOException("Animeko source host rejected");
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setUseCaches(false);
            if (signal != null) signal.setOnCancelListener(connection::disconnect);
            throwIfCanceled(signal);
            int status = connection.getResponseCode();
            if (status >= 300 && status < 400)
                throw new IOException("Animeko source subscription redirect rejected");
            if (status < 200 || status >= 300)
                throw new SourceHttpException(status);
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    throwIfCanceled(signal);
                    if (output.size() + count > MAX_RESPONSE_BYTES)
                        throw new IOException("Animeko source subscription too large");
                    output.write(buffer, 0, count);
                }
                return output.toByteArray();
            }
        } finally {
            if (signal != null) signal.setOnCancelListener(null);
            connection.disconnect();
        }
    }

    static List<SourceConfig> parseFeed(String subscriptionId, byte[] body)
            throws JSONException, IOException {
        JSONObject root = new JSONObject(new String(body, StandardCharsets.UTF_8));
        int schema = root.optInt("schemaVersion", 1);
        if (schema < 1 || schema > 2)
            throw new IOException("Unsupported Animeko source schema version");
        JSONArray entries = root.optJSONArray("mediaSources");
        if (entries == null) {
            JSONObject legacy = root.optJSONObject("exportedMediaSourceDataList");
            entries = legacy == null ? null : legacy.optJSONArray("mediaSources");
        }
        if (entries == null) throw new IOException("Animeko source list missing");
        if (entries.length() > MAX_SOURCES_PER_FEED)
            throw new IOException("Animeko source count exceeds bound");

        List<SourceConfig> result = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) throw new IOException("Invalid Animeko source entry at " + i);
            String id = item.optString("id", "").trim();
            if (id.isEmpty() || id.length() > 128)
                throw new IOException("Invalid Animeko source ID at " + i);
            if (!seenIds.add(id))
                throw new IOException("Duplicate Animeko source ID: " + id);
            String factoryId = bounded(item.optString("factoryId", ""), 64);
            // Unknown factories are not executable, but their IDs still participate in
            // duplicate detection so ordering cannot select an ambiguous definition.
            if (!"rss".equals(factoryId) && !"web-selector".equals(factoryId)
                    && !"json-api".equals(factoryId)) continue;
            int version = item.optInt("version", 1);
            JSONObject arguments = item.optJSONObject("arguments");
            if (arguments == null) {
                String serialized = item.optString("arguments", "");
                if (!serialized.isEmpty()) {
                    try { arguments = new JSONObject(serialized); }
                    catch (JSONException invalid) {
                        throw new IOException("Invalid Animeko source arguments: " + id, invalid);
                    }
                }
            }
            if (version <= 0 || arguments == null)
                throw new IOException("Invalid Animeko source definition: " + id);
            String name = bounded(arguments.optString("name", ""), 200);
            if (name.isEmpty()) throw new IOException("Animeko source name missing: " + id);
            Set<String> tags = new HashSet<>();
            JSONArray declaredTags = item.optJSONArray("tags");
            if (declaredTags != null) for (int tag = 0; tag < Math.min(32, declaredTags.length()); tag++) {
                String value = bounded(declaredTags.optString(tag, ""), 64);
                if (!value.isEmpty()) tags.add(value);
            }
            result.add(new SourceConfig(subscriptionId, id, factoryId, version, name,
                    bounded(arguments.optString("description", ""), 500), arguments.toString(), tags));
        }
        return Collections.unmodifiableList(result);
    }

    private static void appendBounded(List<SourceConfig> into, List<SourceConfig> source) {
        for (SourceConfig item : source) {
            if (into.size() >= MAX_TOTAL_SOURCES) return;
            boolean duplicate = false;
            for (SourceConfig existing : into) {
                if (existing.subscriptionId.equals(item.subscriptionId)
                        && existing.id.equals(item.id)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) into.add(item);
        }
    }

    /** Bundled definitions are pinned; subscription updates may add IDs but cannot replace them. */
    static List<SourceConfig> mergeBundledAndRemote(List<SourceConfig> bundled,
                                                    List<SourceConfig> remote) {
        LinkedHashMap<String, SourceConfig> byIdentity = new LinkedHashMap<>();
        addByIdentity(byIdentity, bundled);
        addByIdentity(byIdentity, remote);
        ArrayList<SourceConfig> result = new ArrayList<>(
                Math.min(byIdentity.size(), MAX_TOTAL_SOURCES));
        for (SourceConfig source : byIdentity.values()) {
            if (result.size() >= MAX_TOTAL_SOURCES) break;
            result.add(source);
        }
        return Collections.unmodifiableList(result);
    }

    private static void addByIdentity(Map<String, SourceConfig> into,
                                      List<SourceConfig> sources) {
        if (sources == null) return;
        for (SourceConfig source : sources) {
            if (source == null || into.size() >= MAX_TOTAL_SOURCES) continue;
            String identity = source.subscriptionId + "\u0000" + source.id;
            into.putIfAbsent(identity, source);
        }
    }

    private static CachedFeed cacheFor(String feedId) {
        synchronized (FEED_CACHE) { return FEED_CACHE.get(feedId); }
    }

    private static void cache(String feedId, CachedFeed feed) {
        synchronized (FEED_CACHE) { FEED_CACHE.put(feedId, feed); }
    }

    private static File cacheFile(File filesDir, String feedId) {
        if (!"css1".equals(feedId) && !"bt1".equals(feedId))
            throw new IllegalArgumentException("unknown subscription");
        return new File(filesDir, "animeko-subscription-" + feedId + ".json");
    }

    static synchronized CachedFeed readPersistedFeed(File filesDir, String feedId) {
        File file = cacheFile(filesDir, feedId);
        AtomicFile atomic = new AtomicFile(file);
        try (InputStream input = atomic.openRead()) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > MAX_RESPONSE_BYTES) return null;
                output.write(buffer, 0, count);
            }
            List<SourceConfig> sources = parseFeed(feedId, output.toByteArray());
            if (sources.isEmpty()) return null;
            return new CachedFeed(sources, file.lastModified());
        } catch (IOException | JSONException invalid) {
            return null;
        }
    }

    static synchronized boolean writePersistedFeed(File filesDir, String feedId, byte[] body) {
        AtomicFile atomic = new AtomicFile(cacheFile(filesDir, feedId));
        FileOutputStream output = null;
        try {
            // Validate before opening the atomic file so invalid data cannot replace a snapshot.
            if (body == null || body.length > MAX_RESPONSE_BYTES
                    || parseFeed(feedId, body).isEmpty()) return false;
            output = atomic.startWrite();
            output.write(body);
            atomic.finishWrite(output);
            return true;
        } catch (IOException | JSONException failure) {
            if (output != null) atomic.failWrite(output);
            return false;
        }
    }

    private static String bounded(String value, int maxLength) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
    }

    private static void throwIfCanceled(CancellationSignal signal) throws IOException {
        if (signal != null && signal.isCanceled()) throw new IOException("source request cancelled");
    }

    public static final class SourceConfig {
        public final String subscriptionId;
        public final String id;
        public final String factoryId;
        public final int version;
        public final String name;
        public final String description;
        /** Keep source-specific options in :catalog; never pass them through Bilibili IPC. */
        public final String argumentsJson;
        /** Subscription metadata; unknown tags are retained but never executed. */
        public final Set<String> tags;

        private SourceConfig(String subscriptionId, String id, String factoryId, int version,
                             String name, String description, String argumentsJson, Set<String> tags) {
            this.subscriptionId = subscriptionId;
            this.id = id;
            this.factoryId = factoryId;
            this.version = version;
            this.name = name;
            this.description = description;
            this.argumentsJson = argumentsJson;
            this.tags = Collections.unmodifiableSet(new HashSet<>(tags));
        }

        public boolean isCustom() { return CUSTOM_GROUP.equals(subscriptionId); }

        public boolean isSiteSource() {
            return "css1".equals(subscriptionId) || ("web-selector".equals(factoryId)
                    && MediaPlaybackAuthorization.CUSTOM_DM84_KEY.equals(stableKey()));
        }

        public String stableKey() {
            return isCustom() ? "custom-source:" + id : "animeko-source:" + subscriptionId + ":" + id;
        }
    }

    public static final class Snapshot {
        public final List<SourceConfig> sources;
        public final List<String> failedSubscriptions;
        public final List<SourceUpdate> updates;

        private Snapshot(List<SourceConfig> sources, List<String> failedSubscriptions,
                         List<SourceUpdate> updates) {
            this.sources = Collections.unmodifiableList(new ArrayList<>(sources));
            this.failedSubscriptions = Collections.unmodifiableList(
                    new ArrayList<>(failedSubscriptions));
            this.updates = Collections.unmodifiableList(new ArrayList<>(updates));
        }
    }

    public static final class SourceUpdate {
        public final String sourceKey, factoryId, status, protocolIssue;
        public final int version;
        public final long fetchedAtMs;
        SourceUpdate(String sourceKey, String factoryId, int version, String status,
                     long fetchedAtMs, String protocolIssue) {
            this.sourceKey = sourceKey;
            this.factoryId = factoryId;
            this.version = version;
            this.status = status;
            this.fetchedAtMs = fetchedAtMs;
            this.protocolIssue = protocolIssue;
        }
    }

    static final class CachedFeed {
        final List<SourceConfig> sources;
        final long fetchedAtMs;
        CachedFeed(List<SourceConfig> sources, long fetchedAtMs) {
            this.sources = Collections.unmodifiableList(new ArrayList<>(sources));
            this.fetchedAtMs = fetchedAtMs;
        }
    }

    public static final class SourceHttpException extends IOException {
        public final int statusCode;
        SourceHttpException(int statusCode) {
            super("Animeko source subscription HTTP " + statusCode);
            this.statusCode = statusCode;
        }
    }
}
