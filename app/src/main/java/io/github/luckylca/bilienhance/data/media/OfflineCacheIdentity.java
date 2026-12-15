package io.github.luckylca.bilienhance.data.media;

import io.github.luckylca.bilienhance.data.catalog.CatalogIdentity;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Own download namespace. It never encodes or reuses an official Bilibili media id. */
public final class OfflineCacheIdentity {
    public static final String PREFIX = "bcf_offline_v1_";
    public static String key(CatalogIdentity subject, CatalogIdentity episode) {
        if (subject == null || episode == null || !"subject".equals(subject.kind)
                || !"episode".equals(episode.kind) || !subject.provider.equals(episode.provider)
                || !("animeko".equals(subject.provider) || subject.provider.startsWith("animeko_src_")
                || "testmedia".equals(subject.provider))) throw new IllegalArgumentException("offline identity");
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(
                    (subject.key + "\n" + episode.key).getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(PREFIX);
            for (byte value : hash) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            return result.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    public static boolean validKey(String key) { return key != null && key.matches(PREFIX + "[a-f0-9]{64}"); }
    public static long groupId(CatalogIdentity subject) {
        String hash = key(subject, CatalogIdentity.fromSource(subject.provider, "episode", "offline-group"));
        return -Long.parseLong(hash.substring(PREFIX.length(), PREFIX.length() + 14), 16) - 1;
    }
    private OfflineCacheIdentity() { }
}
