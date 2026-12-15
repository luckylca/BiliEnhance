package io.github.luckylca.bilienhance.data.media;

/** Display-safe summary of a source configuration loaded from Animeko's built-in subscriptions. */
public final class BuiltinMediaSourceSummary {
    public final String id;
    public final String subscriptionId;
    public final String factoryId;
    public final int version;
    public final String name;

    public BuiltinMediaSourceSummary(String id, String subscriptionId, String factoryId,
                                     int version, String name) {
        this.id = id == null ? "" : id;
        this.subscriptionId = subscriptionId == null ? "" : subscriptionId;
        this.factoryId = factoryId == null ? "" : factoryId;
        this.version = Math.max(0, version);
        this.name = name == null ? "" : name;
    }
}
