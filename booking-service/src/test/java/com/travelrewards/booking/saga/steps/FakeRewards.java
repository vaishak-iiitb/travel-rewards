package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.clients.RemoteResult;
import com.travelrewards.booking.clients.RewardsClient;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Rewards as the saga sees it, in memory: one reservation per booking_ref (reserve is idempotent),
 * commit only from RESERVED (idempotent once COMMITTED), release by ref with tombstones. The HTTP
 * adapter is tested against WireMock (ResilientClientsTest); the real service in S23's e2e suite.
 */
final class FakeRewards implements RewardsClient {

    final Map<UUID, Long> balance = new ConcurrentHashMap<>();
    /** ref -> RESERVED / RELEASED / COMMITTED / EXPIRED / REFUNDED */
    final Map<String, String> reservations = new ConcurrentHashMap<>();
    final Set<String> tombstones = ConcurrentHashMap.newKeySet();
    final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    /** Each counts state changes only: a replay that changes nothing is not an effect. */
    final AtomicInteger reserveEffects = new AtomicInteger();
    final AtomicInteger commitEffects = new AtomicInteger();
    final AtomicInteger releaseEffects = new AtomicInteger();
    final Deque<RemoteResult<Reservation>> scriptCommit = new ArrayDeque<>();

    static UUID idOf(String ref) {
        return UUID.nameUUIDFromBytes(ref.getBytes());
    }

    @Override
    public synchronized RemoteResult<Reservation> reserve(UUID userId, long coins, String ref, int ttl, String key) {
        calls.add("reserve " + ref);
        if (tombstones.contains(ref)) {
            return new RemoteResult.Rejected<>(409, "BOOKING_REF_RELEASED", "released");
        }
        if (!reservations.containsKey(ref)) {
            if (balance.getOrDefault(userId, 1_000_000L) < coins) {
                return new RemoteResult.Rejected<>(409, "INSUFFICIENT_BALANCE", "not enough");
            }
            reservations.put(ref, "RESERVED");
            reserveEffects.incrementAndGet();
        }
        return new RemoteResult.Ok<>(new Reservation(idOf(ref), reservations.get(ref), coins));
    }

    @Override
    public synchronized RemoteResult<Reservation> commit(UUID reservationId, String key) {
        String ref = reservations.keySet().stream().filter(r -> idOf(r).equals(reservationId)).findFirst().orElse(null);
        calls.add("commit " + ref);
        if (!scriptCommit.isEmpty()) {
            return scriptCommit.poll();
        }
        if (ref == null) {
            return new RemoteResult.Rejected<>(404, "RESERVATION_NOT_FOUND", "unknown");
        }
        switch (reservations.get(ref)) {
            case "RESERVED" -> {
                reservations.put(ref, "COMMITTED");
                commitEffects.incrementAndGet();
            }
            case "COMMITTED" -> { }
            case "EXPIRED" -> {
                return new RemoteResult.Rejected<>(409, "RESERVATION_EXPIRED", "expired");
            }
            default -> {
                return new RemoteResult.Rejected<>(409, "RESERVATION_NOT_COMMITTABLE", reservations.get(ref));
            }
        }
        return new RemoteResult.Ok<>(new Reservation(reservationId, "COMMITTED", 0));
    }

    final AtomicInteger refundEffects = new AtomicInteger();

    @Override
    public synchronized RemoteResult<Refund> refundByBookingRef(String ref, String key) {
        calls.add("refund " + ref);
        String state = reservations.get(ref);
        if (state == null) {
            return new RemoteResult.Rejected<>(404, "RESERVATION_NOT_FOUND", "unknown");
        }
        return switch (state) {
            case "COMMITTED" -> {
                reservations.put(ref, "REFUNDED");
                refundEffects.incrementAndGet();
                yield new RemoteResult.Ok<>(new Refund("REFUNDED"));
            }
            case "REFUNDED" -> new RemoteResult.Ok<>(new Refund("ALREADY_REFUNDED"));
            default -> new RemoteResult.Rejected<>(409, "RESERVATION_NOT_REFUNDABLE", state);
        };
    }

    @Override
    public synchronized RemoteResult<Release> releaseByBookingRef(String ref, String key) {
        calls.add("release " + ref);
        String state = reservations.get(ref);
        if (state == null) {
            tombstones.add(ref);
            return new RemoteResult.Ok<>(new Release("NOTHING_TO_RELEASE"));
        }
        if ("RESERVED".equals(state)) {
            reservations.put(ref, "RELEASED");
            releaseEffects.incrementAndGet();
            return new RemoteResult.Ok<>(new Release("RELEASED"));
        }
        return new RemoteResult.Ok<>(new Release("ALREADY_RELEASED"));
    }
}
