package io.github.luckylca.bilienhance.data.media;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Result of loading the built-in registry, including feed-level partial failures. */
public final class BuiltinMediaSourceRegistry {
    public final List<BuiltinMediaSourceSummary> sources;
    public final List<String> failedSubscriptions;
    public final List<Update> updates;

    public BuiltinMediaSourceRegistry(List<BuiltinMediaSourceSummary> sources,
                                      List<String> failedSubscriptions, List<Update> updates) {
        this.sources = Collections.unmodifiableList(new ArrayList<>(sources));
        this.failedSubscriptions = Collections.unmodifiableList(
                new ArrayList<>(failedSubscriptions));
        this.updates = Collections.unmodifiableList(new ArrayList<>(updates));
    }

    /** Public diagnostics only: no source request headers, selectors or session data. */
    public static final class Update {
        public final String id, factoryId, status, protocolIssue;
        public final int version;
        public final long fetchedAtMs;
        public Update(String id, String factoryId, int version, String status, long fetchedAtMs, String protocolIssue) {
            this.id = id == null ? "" : id;
            this.factoryId = factoryId == null ? "" : factoryId;
            this.version = Math.max(0, version);
            this.status = status == null ? "" : status;
            this.fetchedAtMs = Math.max(0L, fetchedAtMs);
            this.protocolIssue = protocolIssue == null ? "" : protocolIssue;
        }
    }
}
