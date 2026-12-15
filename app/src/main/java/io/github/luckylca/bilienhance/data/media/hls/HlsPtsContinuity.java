/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 * SPDX-License-Identifier: AGPL-3.0-only
 * Java adaptation of Animeko HlsPtsContinuity.kt at 5bc9006ba4aea2b4ebc9e25899755bc51153fdc0.
 * See third_party/animeko/NOTICE.md and COPYING for source and license.
 */
package io.github.luckylca.bilienhance.data.media.hls;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Timestamp evidence only: duration does not by itself identify an advertisement. */
final class HlsPtsContinuity {
    private static final long TOLERANCE_MS = 2_000;
    private static final long FRESH_TIMELINE_MS = 10_000;

    static final class Group {
        final int index;
        final long durationMs;
        final Long ptsMs;
        Group(int index, long durationMs, Long ptsMs) {
            this.index = index;
            this.durationMs = durationMs;
            this.ptsMs = ptsMs;
        }
    }

    static Set<Integer> ads(List<Group> groups) {
        if (groups.stream().filter(g -> g.ptsMs != null).count() < 2)
            return Collections.emptySet();
        Chain best = null;
        for (int start = 0; start < groups.size(); start++) {
            if (groups.get(start).ptsMs == null) continue;
            Chain chain = chain(groups, start);
            if (best == null || chain.durationMs > best.durationMs) best = chain;
        }
        if (best == null) return Collections.emptySet();
        Set<Integer> positions = new LinkedHashSet<>(), ads = new LinkedHashSet<>();
        for (int i = 1; i < groups.size(); i++) {
            Group group = groups.get(i);
            if (group.ptsMs == null || best.members.contains(i)) continue;
            Group previous = groups.get(i - 1);
            boolean independent = group.ptsMs <= FRESH_TIMELINE_MS
                    || (positions.contains(i - 1) && previous.ptsMs != null
                    && Math.abs(group.ptsMs - previous.ptsMs - previous.durationMs) <= TOLERANCE_MS);
            if (independent) {
                positions.add(i);
                ads.add(group.index);
            }
        }
        return ads;
    }

    private static Chain chain(List<Group> groups, int start) {
        Group anchor = groups.get(start);
        Chain chain = new Chain();
        chain.add(start, anchor.durationMs);
        long cursor = anchor.ptsMs + anchor.durationMs, unknown = 0;
        for (int i = start + 1; i < groups.size(); i++) {
            Group group = groups.get(i);
            if (group.ptsMs == null) {
                chain.add(i, group.durationMs);
                unknown += group.durationMs;
            } else if (group.ptsMs >= cursor - TOLERANCE_MS
                    && group.ptsMs <= cursor + unknown + TOLERANCE_MS) {
                chain.add(i, group.durationMs);
                cursor = group.ptsMs + group.durationMs;
                unknown = 0;
            }
        }
        cursor = anchor.ptsMs;
        unknown = 0;
        for (int i = start - 1; i >= 0; i--) {
            Group group = groups.get(i);
            if (group.ptsMs == null) {
                chain.add(i, group.durationMs);
                unknown += group.durationMs;
            } else {
                long end = group.ptsMs + group.durationMs;
                if (end >= cursor - unknown - TOLERANCE_MS && end <= cursor + TOLERANCE_MS) {
                    chain.add(i, group.durationMs);
                    cursor = group.ptsMs;
                    unknown = 0;
                }
            }
        }
        return chain;
    }

    private static final class Chain {
        final Set<Integer> members = new LinkedHashSet<>();
        long durationMs;
        void add(int index, long duration) { members.add(index); durationMs += duration; }
    }
}
