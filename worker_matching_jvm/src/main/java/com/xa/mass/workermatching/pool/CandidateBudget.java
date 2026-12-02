package com.xa.mass.workermatching.pool;

import java.util.IdentityHashMap;
import java.util.Map;

/** Process capacity accounting only: no Worker identity, projection or matching operation. */
public final class CandidateBudget {
    static final int PER_ELIGIBILITY = 1000, PROCESS = 10_000, ELIGIBILITIES = 100;
    private final Map<Object, Integer> counts = new IdentityHashMap<>();
    private int size, peakSize;
    private long admitted, consumed, expired, capacityLimited, replacedDeferred;
    public synchronized int available() { return PROCESS - size; }
    synchronized int room(Object pool) {
        int count = counts.getOrDefault(pool, 0);
        return count == 0 && counts.size() == ELIGIBILITIES ? 0 : Math.min(PROCESS - size, PER_ELIGIBILITY - count);
    }
    synchronized boolean acquire(Object pool) {
        int count = counts.getOrDefault(pool, 0);
        if (size == PROCESS || count == PER_ELIGIBILITY || count == 0 && counts.size() == ELIGIBILITIES) {
            capacityLimited++; return false;
        }
        counts.put(pool, count + 1); size++; peakSize = Math.max(peakSize, size); admitted++; return true;
    }
    synchronized void release(Object pool, int count, boolean expiration) {
        if (count == 0) return;
        int remaining = counts.get(pool) - count;
        if (remaining == 0) counts.remove(pool); else counts.put(pool, remaining);
        size -= count;
        if (expiration) expired += count; else consumed += count;
    }
    synchronized void replaceDeferred(Object pool) {
        release(pool, 1, false); consumed--; replacedDeferred++;
    }
    public record Snapshot(
            int resident,
            int peakResident,
            int processCapacity,
            int perEligibilityCapacity,
            int activeEligibilities,
            int maxEligibilities,
            long admitted,
            long consumed,
            long expiredUnused,
            long capacityLimited,
            long replacedDeferred
    ) {}

    public synchronized Snapshot snapshot() {
        return new Snapshot(
                size,
                peakSize,
                PROCESS,
                PER_ELIGIBILITY,
                counts.size(),
                ELIGIBILITIES,
                admitted,
                consumed,
                expired,
                capacityLimited,
                replacedDeferred
        );
    }

    public synchronized String diagnostics() {
        return "resident=" + size + " peakResident=" + peakSize + " eligibilities=" + counts.size() + " admitted=" + admitted
                + " consumed=" + consumed + " replacedDeferred=" + replacedDeferred + " expiredUnused=" + expired + " capacityLimited=" + capacityLimited;
    }
}
