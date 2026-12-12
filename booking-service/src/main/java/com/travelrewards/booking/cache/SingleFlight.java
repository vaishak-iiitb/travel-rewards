package com.travelrewards.booking.cache;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * Stampede guard: concurrent callers for the same key share one load. The first caller runs the
 * loader; the others wait for its result (or its exception). Once the load finishes the key is
 * free again, so a later miss loads afresh. Per JVM: N instances still cause up to N loads.
 */
public final class SingleFlight<T> {

    private final ConcurrentMap<String, CompletableFuture<T>> inflight = new ConcurrentHashMap<>();

    public T run(String key, Supplier<T> loader) {
        CompletableFuture<T> mine = new CompletableFuture<>();
        CompletableFuture<T> existing = inflight.putIfAbsent(key, mine);
        if (existing != null) {
            return await(existing);
        }
        try {
            T value = loader.get();
            mine.complete(value);
            return value;
        } catch (RuntimeException | Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inflight.remove(key, mine);
        }
    }

    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            if (e.getCause() instanceof Error err) {
                throw err;
            }
            throw e;
        }
    }

    int inflightCount() {
        return inflight.size();
    }
}
