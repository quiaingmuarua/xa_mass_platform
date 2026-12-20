package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.util.*;
import java.util.stream.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Metrics.*;

final class ManualMetrics {
    static String classify(double rate, double fraction, double rejected, boolean invalid) {
        if (invalid)
            return "invalid";
        if (rejected > 0)
            return "saturated";
        return fraction == 1 && rate >= .99 ? "achieved" : "below_target";
    }

    static JsonObject stats(List<Attempt> all, Batch batch, double a, double b) {
        var rows = all.stream().filter(r -> inside(r.planned, a, b)).toList();
        var finished = all.stream().filter(r -> r.complete() && inside(r.stop, a, b)).toList();
        var origins = rows.stream().map(r -> batch.calls.get(r.cid)).filter(Objects::nonNull).toList();
        Map<String, Integer> outcomes = new TreeMap<>(), upstream = new TreeMap<>();
        rows.forEach(r -> count(outcomes, r.classification()));
        origins.forEach(r -> count(upstream, r.outcome));
        double seconds = b - a;
        int ok = outcomes.getOrDefault("complete", 0);
        var byStatus = new TreeMap<String, Integer>();
        rows.forEach(r -> count(byStatus, r.http == 0 ? "None" : "" + r.http));
        var sizes = percentiles(rows.stream().filter(r -> r.input > 0).mapToDouble(r -> r.input), 1);
        var result = obj("planned", rows.size(), "offered", rows.size(), "complete", ok, "outcomes", outcomes,
                "originOutcomes", upstream, "http", byStatus, "closedOrigins",
                upstream.getOrDefault("complete", 0), "lateOffers",
                rows.stream().filter(r -> r.offered - r.planned > .1).count(), "offerLagMs",
                ms(rows.stream().filter(r -> r.offered != 0).mapToDouble(r -> r.offered - r.planned)), "enqueueMs",
                ms(rows.stream().filter(r -> r.wire > 0).mapToDouble(r -> r.wire - r.start)), "headerMs",
                ms(rows.stream().filter(r -> r.head > 0).mapToDouble(r -> r.head - r.start)), "ttftMs",
                ms(rows.stream().filter(r -> r.first > 0).mapToDouble(r -> r.first - r.start)), "e2eMs",
                ms(rows.stream().filter(Attempt::complete).mapToDouble(r -> r.stop - r.start)), "providerStartQps",
                all.stream().map(r -> batch.calls.get(r.cid)).filter(c -> c != null && inside(c.at, a, b)).count()
                        / seconds,
                "qps", round(finished.size() / seconds, 4), "windowCompletions", finished.size(), "submitted",
                rows.stream().filter(r -> r.wire > 0).count(), "withWorker",
                rows.stream().filter(r -> r.worker != null).count(), "withMessageId",
                rows.stream().filter(r -> r.mid != null).count(), "withReceipt",
                rows.stream().filter(r -> r.receipt).count(), "started", origins.size(), "cohortSuccess",
                ratio(ok, rows.size()), "afterWindow",
                rows.stream().filter(r -> r.complete() && r.stop >= b).count(), "inputBytes", sizes, "offeredQps",
                rows.size() / seconds, "submittedQps",
                all.stream().filter(r -> inside(r.wire, a, b)).count() / seconds, "ssePerSec",
                finished.stream().mapToInt(r -> r.events).sum() / seconds, "deltasPerSec",
                finished.stream().mapToInt(r -> r.profile.count()).sum() / seconds, "bodyBytesPerSec",
                finished.stream().mapToLong(r -> r.bytes).sum() / seconds, "encodedBytesPerSec",
                finished.stream().mapToLong(r -> batch.calls.get(r.cid).bytes).sum() / seconds, "providerLagMs",
                ms(origins.stream().mapToDouble(r -> r.lag)), "writeBlockedMs",
                ms(origins.stream().mapToDouble(r -> r.block)), "providerDurationMs",
                ms(all.stream().map(r -> batch.calls.get(r.cid))
                                .filter(c -> c != null && inside(c.at, a, b))
                                .mapToDouble(r -> r.end - r.at)),
                "generatorMs", ms(rows.stream().mapToDouble(r -> (r.wire == 0 ? r.start : r.wire) - r.planned)),
                "latencyMs", ms(rows.stream().filter(Attempt::complete).mapToDouble(r -> r.stop - r.planned)),
                "terminalMs",
                ms(rows.stream().filter(Attempt::complete).mapToDouble(r -> r.stop - batch.calls.get(r.cid).end)),
                "cancelMs",
                ms(rows.stream().filter(r -> r.outcome.matches("cancel|slow_close|stall_close"))
                                .filter(r
                                        -> batch.calls.containsKey(r.cid)
                                                && batch.calls.get(r.cid).outcome.equals("disconnected"))
                                .mapToDouble(r -> batch.calls.get(r.cid).end - r.close)
                                .filter(v -> v >= 0)));
        result.add("timing", timing(rows, batch));
        var buckets = obj();
        for (int millis : List.of(100, 250, 500, 1000, 5000))
            buckets.addProperty("" + millis,
                    ratio(rows.stream().filter(r -> r.complete() && r.stop - r.planned <= millis / 1000.).count(),
                            rows.size()));
        result.add("completionByMs", buckets);
        result.addProperty("rejectRate",
                ratio(rows.stream().filter(r -> r.http == 429 || r.outcome.equals("refused")).count(),
                        rows.size()));
        result.addProperty("timeoutRate",
                ratio(rows.stream().filter(r -> r.http == 504 || r.outcome.equals("client_timeout")).count(),
                        rows.size()));
        return result;
    }
    /** Intersect each failed A/C arrival with periods when B occupied all its compatible seats. */
    static JsonObject contention(Batch b) {
        var result = obj();
        for (var group : List.of("A", "C")) {
            String provider = group.equals("A") ? "left" : "right";
            int seats = group.equals("A") ? 12 : 4;
            var failed =
                    b.rows.stream()
                            .filter(r
                                    -> r.group.equals(group) && !r.complete() && inside(r.planned, b.start, b.end))
                            .toList();
            double end = Math.max(b.end, failed.stream().mapToDouble(r -> r.end).max().orElse(b.end));
            Map<Double, int[]> changes = new TreeMap<>();
            for (var r : b.rows) {
                var c = b.calls.get(r.cid);
                if (c == null || c.end <= b.start || c.at >= end)
                    continue;
                int side = c.provider.equals(provider) ? 0 : 1;
                if (side == 0 && !r.group.equals("B"))
                    continue;
                changes.computeIfAbsent(Math.max(c.at, b.start), k -> new int[2])[side]++;
                changes.computeIfAbsent(Math.min(c.end, end), k -> new int[2])[side]--;
            }
            double full = 0, longest = 0, from = 0;
            int used = 0, other = 0, peak = -1;
            double[] duration = new double[failed.size()];
            for (var e : changes.entrySet()) {
                double t = e.getKey();
                int next = used + e.getValue()[0];
                other += e.getValue()[1];
                if (used == seats && next != seats) {
                    full += clip(from, t, b.start, b.end);
                    longest = Math.max(longest, t - from);
                    for (int i = 0; i < failed.size(); i++)
                        duration[i] += clip(from, t, failed.get(i).start, failed.get(i).end);
                } else if (used != seats && next == seats)
                    from = t;
                used = next;
                if (used == seats)
                    peak = Math.max(peak, other);
            }
            result.add(group,
                    obj("failures", failed.size(), "failedBeforeProvider",
                            failed.stream().filter(r -> !b.calls.containsKey(r.cid)).count(), "http504",
                            failed.stream().filter(r -> r.http == 504).count(), "allSlotsBusyWithBSeconds",
                            round(full, 3), "longestFullSeconds", round(longest, 3),
                            "failuresOverlappingFullMoreThan4800ms",
                            Arrays.stream(duration).filter(v -> v > 4.8).count(), "peakOtherOriginWhileFull",
                            peak < 0 ? null : peak));
        }

        return result;
    }

    static double cores(JsonObject res, String prefix) {
        var roles = res.getAsJsonObject("roles");
        return roles.keySet()
                .stream()
                .filter(k -> k.startsWith(prefix))
                .mapToDouble(k -> d(roles.getAsJsonObject(k), "cpuCores"))
                .sum();
    }

    static JsonObject score(World w, Batch batch, String name, int rep, int rate, int ceiling) throws Exception {
        double a = batch.start, b = batch.end;
        var rows = batch.rows;
        var scheduled = rows.stream().filter(r -> inside(r.planned, a, b)).toList();
        var m = stats(rows, batch, a, b);
        var res = w.monitor.measure(a, b, null, 0, 0, false);
        var providers = providers(w, batch, scheduled, a, b);
        var groups = obj();
        rows.stream()
                .collect(Collectors.groupingBy(r -> rate > 0 ? r.model : r.group))
                .forEach((k, v) -> groups.add(k, stats(v, batch, a, b)));
        var issues = new ArrayList<String>();
        if (!res.has("samples") || num(res, "samples") < .8 * (b - a) || d(res, "maxGap") > 3)
            issues.add("sampling");
        if (yes(res, "swapChanged"))
            issues.add("swap");
        var outcomes = m.getAsJsonObject("outcomes");
        if ((rate > 0 && (outcomes.has("late") || num(m, "lateOffers") > 0))
                || d(m.getAsJsonObject("generatorMs"), "p99") > 100 && (rate > 0 || !outcomes.has("refused")))
            issues.add("generatorLag");
        if (m.getAsJsonObject("providerLagMs").has("p99") && d(m.getAsJsonObject("providerLagMs"), "p99") > 100
                && !Set.of("slow", "stall").contains(name))
            issues.add("originLag");
        String status;
        double qps = d(m, "qps");
        if (rate > 0) {
            check(scheduled.size() == Math.round(rate * (b - a)) && groups.size() == 2, "challenge_count");
            for (var item : groups.entrySet())
                check(num(item.getValue().getAsJsonObject(), "planned") * 2 == scheduled.size(), "model_count");
            if (!batch.direct && rate > ceiling)
                issues.add("outsideCalibration");
            m.addProperty("attainment", qps / rate);
            if (!batch.direct)
                m.addProperty("verifiedQps", qps);
            status = classify(qps / rate, d(m, "cohortSuccess"), d(m, "rejectRate"), !issues.isEmpty());
        } else
            status = !issues.isEmpty() ? "invalid"
                    : Set.of("complete", "cancel", "stall_close", "slow_close").containsAll(outcomes.keySet())
                    ? "measured"
                    : "saturated";
        var costs = obj();
        if (!batch.direct && res.has("roles")) {
            double cpu = 1000 * (cores(res, "runtime") + cores(res, "host-"));
            double busy = providers.entrySet()
                                  .stream()
                                  .mapToDouble(e -> d(e.getValue().getAsJsonObject(), "busySeconds"))
                                  .sum()
                    / (b - a);
            costs = obj("cpuMillisPerSuccess", ratio(cpu, qps), "redisPerSuccess", ratio(d(res, "redisOps"), qps),
                    "redisPerProviderSecond", ratio(d(res, "redisOps"), busy), "cpuMillisPerThousandEvents",
                    ratio(cpu * 1000, d(m, "ssePerSec")), "cpuMillisPerMiB",
                    ratio(cpu * 1048576, d(m, "bodyBytesPerSec")), "platformMillisPerSuccess",
                    ratio(d(res, "platformCores") * 1000, qps));
        }

        var counts = new TreeMap<String, Integer>();
        w.workers.forEach((wid, worker) -> counts.put(worker.provider() + "/" + worker.ordinal(), 0));
        for (var r : scheduled)
            if (r.worker != null) {
                var worker = w.workers.get(r.worker);
                count(counts, worker.provider() + "/" + worker.ordinal());
            }
        m.add("workers", JSON.toJsonTree(counts));
        var timeline = new Timeline(a, b);
        for (var r : rows) {
            timeline.point(r.planned, "planned");
            if (r.wire > 0) {
                timeline.point(r.wire, "submitted");
                timeline.interval(r.wire, r.end, "inFlight", false);
            }
            if (r.complete())
                timeline.point(r.stop, "complete");
            else
                timeline.point(r.end,
                        r.http == 504 || r.outcome.equals("client_timeout") ? "timeout" : r.classification());
        }

        for (var origin : batch.calls.values()) {
            timeline.point(origin.at, "originStarts");
            timeline.interval(origin.at, origin.end, "activeOrigins", false);
        }

        timeline.write(w, name, rep);
        return obj("case", name, "start", a, "repetition", rep, "seconds", Math.round(b - a), "target", rate,
                "direct", batch.direct, "status", status, "valid", issues.isEmpty(), "issues", issues,
                "reconciliation", batch.proof, "metrics", m, "groups", groups, "providers", providers, "resources",
                res, "costs", costs, "candidateCount", w.plan.candidates(), "drainSeconds",
                Math.max(0, rows.stream().mapToDouble(r -> r.end).max().orElse(b) - b));
    }
}
