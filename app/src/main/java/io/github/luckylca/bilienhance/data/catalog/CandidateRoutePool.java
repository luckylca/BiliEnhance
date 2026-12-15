package io.github.luckylca.bilienhance.data.catalog;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

/** Owns probed candidate routes until one is selected or discovery ends. */
final class CandidateRoutePool {
    private final Set<String> routes = new LinkedHashSet<>();
    private final Consumer<String> release;
    private boolean closed;

    CandidateRoutePool(Consumer<String> release) { this.release = release; }

    synchronized boolean register(String route) {
        if (closed || route == null || route.isEmpty()) return false;
        routes.add(route);
        return true;
    }

    /** A failed in-flight candidate stops owning its route immediately. */
    void discard(String route) {
        boolean removed;
        synchronized (this) { removed = routes.remove(route); }
        if (removed) release.accept(route);
    }

    void close(String keep) {
        closeKeeping(keep == null ? java.util.Collections.emptySet()
                : java.util.Collections.singleton(keep));
    }

    void closeKeeping(Set<String> keep) {
        ArrayList<String> discarded = new ArrayList<>();
        synchronized (this) {
            if (closed) return;
            closed = true;
            for (String route : routes) if (!keep.contains(route)) discarded.add(route);
            routes.clear();
        }
        for (String route : discarded) release.accept(route);
    }
}
