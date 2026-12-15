package io.github.luckylca.bilienhance.data.media;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import me.him188.ani.app.domain.mediasource.BlockingKeywordSearchChain;

/** Shared HTML/JSON keyword pipeline. No title-specific branches or source credentials. */
final class SourceSearchPipeline {
    static final class KeywordResult<T> {
        final List<T> rows;
        final boolean hasResources, subjectMatches;
        KeywordResult(List<T> rows, boolean hasResources, boolean subjectMatches) {
            this.rows = rows; this.hasResources = hasResources; this.subjectMatches = subjectMatches;
        }
    }
    interface ResourceSearch<T> { KeywordResult<T> search(String keyword) throws IOException; }

    static <T> List<T> searchResources(SourceEpisodeRequest request, int count,
            Function<String, String> normalize, File directory, String revision, long ttl,
            android.os.CancellationSignal signal, ResourceSearch<T> search) throws IOException {
        List<String> primary = request.onlineQueries(count, false, normalize);
        List<String> fallback = request.onlineQueries(count, true, normalize);
        List<String> all = new ArrayList<>(primary);
        all.addAll(fallback);
        SourceKeywordMemory memory = new SourceKeywordMemory(directory,
                request.subject.identity.key + "\u0000" + revision, ttl);
        IOException[] failure = { null };
        List<T> published = new ArrayList<>();
        List<T> result;
        boolean[] matchedSubject = { false };
        boolean[] anyResources = { false };
        try {
            result = BlockingKeywordSearchChain.INSTANCE.run(primary, fallback,
                    memory.remembered(all, System.currentTimeMillis()), rows -> matchedSubject[0], keyword -> {
                        try {
                            KeywordResult<T> found = search.search(keyword);
                            List<T> rows = found.rows;
                            matchedSubject[0] = found.subjectMatches;
                            anyResources[0] |= found.hasResources;
                            if (found.hasResources) memory.remember(keyword, System.currentTimeMillis());
                            published.addAll(rows);
                            return rows;
                        } catch (IOException unavailable) {
                            if (!SourceEpisodeRequest.retryWithAlias(unavailable)) throw unavailable;
                            failure[0] = unavailable;
                            matchedSubject[0] = false;
                            return Collections.emptyList();
                        }
                    });
        } catch (IOException unavailable) {
            if (Thread.currentThread().isInterrupted() || signal != null && signal.isCanceled()
                    || published.isEmpty()) throw unavailable;
            // Candidate callbacks already published these results. A later keyword failure
            // must not remove them from the final snapshot either.
            return published;
        }
        if (result.isEmpty() && !anyResources[0] && failure[0] != null) throw failure[0];
        return result;
    }
}
