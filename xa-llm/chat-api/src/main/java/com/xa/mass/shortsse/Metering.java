package com.xa.mass.shortsse;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Local paid admission only. A model is resolved before the actual supplying instance is known. */
final class Metering {
    static final int THRESHOLD = 5;
    static final long WINDOW = TimeUnit.SECONDS.toNanos(60);
    static final long PAUSE = TimeUnit.SECONDS.toNanos(60);
    private static final long HISTORY = TimeUnit.MINUTES.toNanos(10);
    private static final int MAX_RECENT = 256;

    record Route(String model, String channel, boolean streaming) {}
    private record Sample(long time, String reason) {}
    private record Window(List<Sample> samples, String host, String instance, long priceRevision) {
        long last() { return samples.getLast().time(); }
        boolean triggered() { return samples.size() == THRESHOLD; }
        long remaining(long now) { return triggered() ? PAUSE - (now-last()) : 0; }
        boolean expired(long now) { return now-last() >= (triggered() ? PAUSE : WINDOW); }
    }

    static final class Paused extends RuntimeException {
        final long seconds;
        Paused(long nanos) {
            super("errorCode=metering_unavailable operation=llm.metering.admit");
            seconds = 1 + TimeUnit.NANOSECONDS.toSeconds(nanos-1);
        }
    }

    public record MeteringRoute(String model, String channel, boolean streaming, String status, String reason,
                                int consecutive, Map<String,Integer> reasons, long remainingMs, long ageMs,
                                String host, String instance, long priceRevision) {}
    public record MeteringHealth(int paused, int total, boolean truncated, List<MeteringRoute> routes) {}

    private final LongSupplier clock;
    private final ConcurrentHashMap<Route,Window> active = new ConcurrentHashMap<>();
    // Bound the diagnostic cache separately. Eviction must never grant admission.
    private final LinkedHashMap<Route,Window> recent = new LinkedHashMap<>();
    private long lastSweep;

    Metering(LongSupplier clock) {
        this.clock = clock;
        lastSweep = clock.getAsLong();
    }

    void requireOpen(Route route) {
        var window = active.get(route);
        if (window == null) return;
        long now = clock.getAsLong();
        long remaining = window.remaining(now);
        if (remaining > 0) throw new Paused(remaining);
        if (window.expired(now)) active.remove(route,window);
    }

    void valid(Route route) {
        // No lock or per-route state for healthy traffic. Serialize only against an existing streak.
        if (active.get(route) != null)
            active.computeIfPresent(route, (key,w) -> w.remaining(clock.getAsLong()) > 0 ? w : null);
    }

    void missing(Route route, String reason, ProviderAffinity.Provider provider, long priceRevision) {
        active.compute(route, (key,prior) -> {
            long now = clock.getAsLong();
            if (prior != null && prior.remaining(now) > 0) return prior;
            var samples = new ArrayList<Sample>(THRESHOLD);
            if (prior != null && !prior.triggered()) {
                for (var event : prior.samples()) if (now-event.time() < WINDOW) samples.add(event);
            }
            samples.add(new Sample(now,reason));
            var next = new Window(List.copyOf(samples),provider == null ? null : provider.hostKey(),
                    provider == null ? null : provider.providerId(),priceRevision);
            remember(key,next);
            return next;
        });
        sweep(false);
    }

    private synchronized void remember(Route key, Window window) {
        recent.remove(key);
        recent.put(key,window);
        if (recent.size()>MAX_RECENT) recent.pollFirstEntry();
    }

    // Never take a map bin lock under the diagnostics lock. Run only on faults or explicit inspection.
    private void sweep(boolean requested) {
        long now = clock.getAsLong();
        synchronized (this) {
            if (!requested && now-lastSweep < WINDOW) return;
            lastSweep = now;
            recent.values().removeIf(w -> now-w.last() >= HISTORY);
        }
        active.forEach((key,w) -> { if (w.expired(now)) active.remove(key,w); });
    }

    MeteringHealth health() {
        sweep(true);
        Map<Route,Window> all;
        synchronized (this) { all = new HashMap<>(recent); }
        all.putAll(active);
        long now = clock.getAsLong();
        int paused = (int) all.values().stream().filter(w -> w.remaining(now)>0).count();
        var rows = all.entrySet().stream()
                .sorted(Comparator.comparingLong(entry -> now-entry.getValue().last()))
                .limit(20).map(entry -> describe(entry.getKey(),entry.getValue(),now)).toList();
        return new MeteringHealth(paused,all.size(),all.size()>rows.size(),rows);
    }

    private MeteringRoute describe(Route key, Window w, long now) {
        var reasons = new LinkedHashMap<String,Integer>();
        long remaining = w.remaining(now);
        int count = 0;
        for (var sample : w.samples()) {
            reasons.merge(sample.reason(),1,Integer::sum);
            if (remaining>0 || (active.get(key)==w && !w.triggered() && now-sample.time()<WINDOW)) count++;
        }
        return new MeteringRoute(key.model(),key.channel(),key.streaming(),
                remaining>0 ? "paused" : w.triggered() ? "resumed" : "observed",
                w.samples().getLast().reason(),count,reasons,
                remaining>0 ? 1+TimeUnit.NANOSECONDS.toMillis(remaining-1) : 0,
                Math.max(0,TimeUnit.NANOSECONDS.toMillis(now-w.last())),w.host(),w.instance(),w.priceRevision());
    }
}
