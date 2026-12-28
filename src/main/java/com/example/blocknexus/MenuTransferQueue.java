package com.example.blocknexus;

import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Server-thread only. Pending requests have no inventory or database reservation. */
final class MenuTransferQueue {
    private static final int MAX_WAIT_TICKS = 10;
    private record Request(int tick, Runnable action) {}
    private final LinkedHashMap<UUID, Request> waiting = new LinkedHashMap<>();
    private final HashMap<UUID, Integer> lastNotice = new HashMap<>();
    private final LongSupplier clock;
    private long windowStart;
    private long budgetNanos;
    private int tick;
    private int used;

    MenuTransferQueue() {
        this(System::nanoTime);
    }

    MenuTransferQueue(LongSupplier clock) {
        this.clock = clock;
    }

    void setBudgetMillis(int millis) {
        budgetNanos = millis * 1_000_000L;
    }

    private boolean acquire(int now, int limit) {
        if (now != tick) {
            tick = now;
            used = 0;
        }
        if (used >= limit) return false;
        // Always allow one start for progress. Never interrupt an in-flight save.
        if (budgetNanos > 0) {
            long time = clock.getAsLong();
            if (used == 0) windowStart = time;
            else if (time - windowStart >= budgetNanos) return false;
        }
        used++;
        return true;
    }

    boolean immediate(int now, int limit) {
        return limit == 0 || (waiting.isEmpty() && acquire(now, limit));
    }

    boolean hasRoom(UUID player, int limit) {
        return waiting.size() < (long) limit * MAX_WAIT_TICKS && !waiting.containsKey(player);
    }

    boolean enqueue(UUID player, int now, int limit, Runnable action) {
        if (!hasRoom(player, limit)) return false;
        waiting.put(player, new Request(now, action));
        return true;
    }

    Runnable poll(int now, int limit) {
        while (!waiting.isEmpty()) {
            var request = waiting.firstEntry().getValue();
            int age = now - request.tick();
            if (age > MAX_WAIT_TICKS || age < 0) {
                waiting.pollFirstEntry();
                continue;
            }
            if (age == 0 || !acquire(now, limit)) break;
            return waiting.pollFirstEntry().getValue().action();
        }
        return null;
    }

    boolean pending() { return !waiting.isEmpty(); }
    boolean waiting(UUID player) { return waiting.containsKey(player); }

    boolean shouldNotify(UUID player, int now) {
        Integer previous = lastNotice.get(player);
        if (previous != null && now - previous < 20) return false;
        lastNotice.put(player, now);
        return true;
    }

    void cancel(UUID player) {
        waiting.remove(player);
        lastNotice.remove(player);
    }

    void clear() {
        waiting.clear();
        lastNotice.clear();
    }
}
