/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 * SPDX-License-Identifier: AGPL-3.0-only
 * Java adaptation of the conservative filtering policy in Animeko HlsManifestFilter.kt,
 * commit 5bc9006ba4aea2b4ebc9e25899755bc51153fdc0. The bounded line parser is module-specific.
 * See third_party/animeko/NOTICE.md and COPYING.
 */
package io.github.luckylca.bilienhance.data.media.hls;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class HlsAdFilter {
    static final class Group {
        final int index, startLine, endLine;
        final long durationMs;
        final String firstUri;
        Group(int index, int start, int end, double seconds, String firstUri) {
            this.index = index; startLine = start; endLine = end;
            durationMs = Math.round(seconds * 1000); this.firstUri = firstUri;
        }
    }

    static final class Analysis {
        final String original, reason;
        final List<Group> groups;
        Analysis(String original, List<Group> groups, String reason) {
            this.original = original; this.groups = Collections.unmodifiableList(groups); this.reason = reason;
        }
    }

    static final class Result {
        final String content, reason;
        final int removedGroups;
        final long removedMs;
        Result(String content, String reason, int count, long removedMs) {
            this.content = content; this.reason = reason; removedGroups = count; this.removedMs = removedMs;
        }
    }

    static Analysis analyze(String content, String baseUrl) {
        String[] lines = content.split("\n", -1);
        if (lines.length > 50_000 || !content.trim().startsWith("#EXTM3U"))
            return unchanged(content, "invalid_playlist");
        boolean end = false;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-STREAM-INF:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:"))
                return unchanged(content, "master_playlist");
            if (line.startsWith("#EXT-X-KEY:") && !line.substring(line.indexOf(':') + 1)
                    .matches("(?:.*,)?METHOD=NONE(?:,.*)?")) return unchanged(content, "encrypted");
            if (line.startsWith("#EXT-X-SESSION-KEY:")) return unchanged(content, "encrypted");
            if (line.startsWith("#EXT-X-BYTERANGE:")) return unchanged(content, "byterange");
            if (line.startsWith("#EXT-X-MAP:") || line.startsWith("#EXT-X-PART:")
                    || line.startsWith("#EXT-X-SKIP:") || line.startsWith("#EXT-X-DEFINE:")
                    || line.equals("#EXT-X-GAP") || line.equals("#EXT-X-I-FRAMES-ONLY"))
                return unchanged(content, "unsupported_layout");
            end |= line.equals("#EXT-X-ENDLIST");
        }
        if (!end) return unchanged(content, "live_or_incomplete");
        List<Group> groups = new ArrayList<>();
        int start = -1, last = -1, pending = -1;
        double seconds = 0;
        Double duration = null;
        String first = null;
        try {
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.equals("#EXT-X-DISCONTINUITY")) {
                    if (duration != null) return unchanged(content, "invalid_playlist");
                    if (first != null) groups.add(new Group(groups.size(), start, last, seconds, first));
                    start = -1; seconds = 0; first = null;
                    if (pending < 0) pending = i;
                } else if (line.startsWith("#EXTINF:")) {
                    if (duration != null) return unchanged(content, "invalid_playlist");
                    String value = line.substring(8).split(",", 2)[0];
                    duration = Double.parseDouble(value);
                    if (!Double.isFinite(duration) || duration <= 0 || duration > 86_400)
                        return unchanged(content, "invalid_duration");
                    if (pending < 0) pending = i;
                } else if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")
                        || line.startsWith("#EXT-X-BITRATE:")) {
                    if (pending < 0) pending = i;
                } else if (!line.isEmpty() && !line.startsWith("#")) {
                    if (duration == null) return unchanged(content, "invalid_playlist");
                    URI uri = URI.create(baseUrl).resolve(line);
                    if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                            || uri.getHost() == null || uri.getUserInfo() != null)
                        return unchanged(content, "invalid_uri");
                    if (first == null) { first = uri.toString(); start = pending; }
                    seconds += duration;
                    last = i; duration = null; pending = -1;
                }
                if (groups.size() > 512) return unchanged(content, "group_limit");
            }
        } catch (IllegalArgumentException invalid) { return unchanged(content, "invalid_playlist"); }
        if (duration != null) return unchanged(content, "invalid_playlist");
        if (first != null) groups.add(new Group(groups.size(), start, last, seconds, first));
        if (groups.size() > 512) return unchanged(content, "group_limit");
        if (groups.size() < 2) return unchanged(content, "single_group");
        return new Analysis(content, groups, null);
    }

    static Result filter(Analysis analysis, Map<String, Long> pts) {
        if (analysis.reason != null) return new Result(analysis.original, analysis.reason, 0, 0);
        List<HlsPtsContinuity.Group> timeline = new ArrayList<>();
        for (Group group : analysis.groups)
            timeline.add(new HlsPtsContinuity.Group(group.index, group.durationMs, pts.get(group.firstUri)));
        Set<Integer> ads = HlsPtsContinuity.ads(timeline), removed = new HashSet<>();
        List<Group> run = new ArrayList<>();
        for (Group group : analysis.groups) {
            if (ads.contains(group.index)) run.add(group);
            else { removable(run, removed); run.clear(); }
        }
        removable(run, removed);
        if (removed.isEmpty()) return new Result(analysis.original, "no_confirmed_ad", 0, 0);
        String[] lines = analysis.original.split("\n", -1);
        boolean[] drop = new boolean[lines.length];
        long duration = 0;
        for (Group group : analysis.groups) if (removed.contains(group.index)) {
            for (int line = group.startLine; line <= group.endLine; line++) drop[line] = true;
            duration += group.durationMs;
        }
        List<String> kept = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) if (!drop[i]) kept.add(lines[i]);
        return new Result(String.join("\n", kept), "filtered", removed.size(), duration);
    }

    private static void removable(List<Group> run, Set<Integer> removed) {
        // This ceiling only prevents deletion. A short duration alone never marks a group as an ad.
        if (run.stream().mapToLong(g -> g.durationMs).sum() <= 60_000)
            for (Group group : run) removed.add(group.index);
    }

    private static Analysis unchanged(String content, String reason) {
        return new Analysis(content, Collections.emptyList(), reason);
    }
}
