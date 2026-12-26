package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.util.*;
import java.util.stream.*;
import static com.xa.mass.llm.perf.Data.*;

final class Metrics {
    static boolean inside(double time, double a, double b) { return a <= time && time < b; }
    static double clip(double start, double end, double a, double b) {
        return Math.max(0, Math.min(end, b) - Math.max(start, a));
    }

    static double rank(double[] sorted, double q) { return sorted[(int) Math.ceil(sorted.length * q) - 1]; }
    static JsonObject percentiles(DoubleStream data, double scale) {
        var values = data.sorted().toArray();
        JsonObject result = obj("n", values.length);
        if (values.length > 0)
            for (int p : List.of(50, 95, 99, 100))
                result.addProperty(p == 100 ? "max" : "p" + p, round(scale * rank(values, p / 100.0), 3));
        return result;
    }

    static JsonObject ms(DoubleStream data) { return percentiles(data, 1000); }
    static Double p99(DoubleStream data) {
        var v = data.sorted().toArray();
        return v.length == 0 ? null : rank(v, .99);
    }

    static Double ratio(double sum, double n) { return n == 0 ? null : sum / n; }
    static DoubleStream lag(List<Attempt> rows) {
        return rows.stream().filter(r -> r.wire != 0).mapToDouble(r -> r.wire - r.planned - r.wait);
    }

    static String taskOutcome(List<Attempt> group, double deadline) {
        for (var r : group)
            if (!r.complete())
                return r.outcome;
        return group.getLast().stop <= group.getFirst().due + deadline ? "complete" : "deadline";
    }

    static JsonObject affinity(List<Attempt> rows, Map<String, World.Worker> workers, double a, double b) {
        var counts = new TreeMap<String, Integer>();
        Map<String, String> prior = new HashMap<>();
        Set<String> borrowed = new HashSet<>();
        for (var r : rows.stream().sorted(Comparator.comparingDouble(x -> x.planned)).toList()) {
            if (r.outcome.equals("blocked"))
                continue;
            boolean inside = inside(r.due, a, b);
            if (inside) {
                count(counts, r.selection == null ? "unobserved" : r.selection);
                if (!r.complete())
                    count(counts, "failed");
            }
            if (!r.complete() || r.session == null)
                continue;
            var actual = workers.get(r.worker).provider();
            if ("initial".equals(r.selection))
                prior.put(r.session, actual);
            else if (prior.containsKey(r.session)) {
                boolean reuse = prior.get(r.session).equals(actual);
                check(reuse == "reused".equals(r.selection), "provider_conflict");
                if (!reuse)
                    borrowed.add(r.session);
                else if (borrowed.remove(r.session) && inside)
                    count(counts, "returned");
            }
        }

        int reused = counts.getOrDefault("reused", 0), observed = reused + counts.getOrDefault("borrowed", 0);
        JsonObject result = JSON.toJsonTree(counts).getAsJsonObject();
        result.addProperty("observed", observed);
        result.addProperty("reuseRatio", ratio(reused, observed));
        return result;
    }

    static JsonObject providers(World w, Batch batch, List<Attempt> rows, double a, double b) {
        var supply = obj();
        for (var entry : w.topology.entrySet()) {
            String name = entry.getKey();
            int n = entry.getValue().seats(), starts = 0, peak = 0;
            double busy = 0;
            for (var o : batch.calls.values())
                if (name.equals(o.provider)) {
                    busy += clip(o.at, o.end, a, b);
                    if (inside(o.at, a, b)) {
                        starts++;
                        peak = Math.max(peak, o.concurrent);
                    }
                }
            var seats = new HashSet<String>();
            int verified = 0;
            for (var r : rows)
                if (r.complete() && r.worker != null && w.workers.get(r.worker).provider().equals(name)) {
                    seats.add(r.worker);
                    verified++;
                }
            supply.add(name,
                    obj("seats", n, "participating", seats.size(), "verified", verified, "busySeconds", busy,
                            "utilization", busy / n / (b - a), "startsPerSec", starts / (b - a), "peak", peak));
        }

        return supply;
    }

    static class Timeline {
        final double a, b;
        final List<Map<String, Double>> bins = new ArrayList<>();
        Timeline(double start, double end) {
            a = start;
            b = end;
            for (int i = 0; i < Math.round(b - a); i++)
                bins.add(new TreeMap<>());
        }

        void point(double at, String name) {
            if (inside(at, a, b))
                bins.get((int) (at - a)).merge(name, 1., Double::sum);
        }

        void interval(double from, double to, String name, boolean integral) {
            for (int i = Math.max(0, (int) Math.floor(from - a)); i < Math.min(bins.size(), Math.ceil(to - a));
                    i++) {
                double value = integral                      ? clip(from, to, a + i, a + i + 1)
                        : from < a + i + 1 && a + i + 1 < to ? 1
                                                             : 0;
                if (value > 0)
                    bins.get(i).merge(name, value, Double::sum);
            }
        }

        void write(World w, String label, int rep) throws Exception {
            var lines = new ArrayList<JsonObject>();
            for (int i = 0; i < bins.size(); i++)
                lines.add(obj("case", label, "rep", rep, "second", i + 1, "counts", bins.get(i)));
            w.monitor.timeline(lines, a, b);
            try (var out = java.nio.file.Files.newBufferedWriter(w.output.resolve("timeline.jsonl"),
                         java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)) {
                for (var line : lines) {
                    out.write(JSON.toJson(line));
                    out.newLine();
                }
            }
        }
    }

    static JsonObject timing(List<Attempt> rows, Batch batch) {
        var pairs = rows.stream().filter(r -> batch.calls.containsKey(r.cid)).toList();
        var first = pairs.stream().filter(r -> r.first > 0 && batch.calls.get(r.cid).first > 0).toList();
        var extra = first.stream()
                            .mapToDouble(r -> {
                                var c = batch.calls.get(r.cid);
                                return r.first - r.planned - (c.first - c.at);
                            })
                            .toArray();
        return obj("additionalFirstMs", ms(Arrays.stream(extra)), "toOriginMs",
                ms(pairs.stream().mapToDouble(r -> batch.calls.get(r.cid).at - r.planned)), "originFirstMs",
                ms(pairs.stream()
                                .map(r -> batch.calls.get(r.cid))
                                .filter(c -> c.first != 0)
                                .mapToDouble(c -> c.first - c.at)),
                "firstForwardMs", ms(first.stream().mapToDouble(r -> r.first - batch.calls.get(r.cid).first)),
                "terminalMs",
                ms(pairs.stream().filter(r -> r.stop != 0).mapToDouble(r -> r.stop - batch.calls.get(r.cid).end)),
                "streamGapMs", ms(rows.stream().filter(r -> r.last != 0).mapToDouble(r -> r.gap)), "originLagMs",
                ms(pairs.stream().mapToDouble(r -> batch.calls.get(r.cid).lag)), "sessionWaitMs",
                ms(rows.stream().filter(r -> r.wait > 0).mapToDouble(r -> r.wait)), "toolWaitMs",
                ms(rows.stream().filter(r -> r.toolWait > 0).mapToDouble(r -> r.toolWait)), "firstMs",
                ms(rows.stream().filter(r -> r.first != 0).mapToDouble(r -> r.first - r.planned)), "senderLagMs",
                ms(lag(rows)), "freshTlsSenderLagMs", ms(lag(rows.stream().filter(r -> r.handshake).toList())),
                "rawAdditionalP99", p99(Arrays.stream(extra)));
    }

    static JsonObject evaluate(World w, Batch batch, String label, double a, double b, double deadline,
            JsonObject idle, boolean calibrated) throws Exception {
        var timeline = new Timeline(a, b);
        var result = score(w, batch, label, a, b, deadline, timeline);
        var resources =
                w.monitor.measure(a, b, idle, d(result, "usefulSeconds"), num(result, "completeInside"), true);
        result.add("resources", resources);
        var issues = result.getAsJsonArray("issues");
        if (yes(resources, "swapChanged"))
            issues.add("swap");
        if (!calibrated)
            issues.add("directCalibration");
        timeline.write(w, label, 1);
        return result;
    }

    static JsonObject score(
            World w, Batch batch, String label, double a, double b, double deadline, Timeline timeline) {
        var rows = new ArrayList<Attempt>();
        Map<String, Integer> outcomes = new TreeMap<>(), tasks = new TreeMap<>(), paths = new TreeMap<>();
        Map<String, Integer> withoutUpstream = new TreeMap<>();
        double useful = 0, busy = 0, lost = 0, delivered = 0;
        int finished = 0, carry = 0, after = 0, inStart = 0, inEnd = 0, sent = 0, planned = 0;
        var successfulTimes = new ArrayList<Double>();
        for (var group : batch.groups) {
            String outcome = taskOutcome(group, deadline);
            boolean good = outcome.equals("complete");
            double due = group.getFirst().due, stop = group.getLast().stop;
            boolean cohort = inside(due, a, b), completed = good && inside(stop, a, b);
            double ended = due;
            for (var r : group)
                ended = Math.max(ended, r.end == 0 ? r.planned : r.end);
            timeline.interval(due, ended, "pendingTasks", false);
            if (cohort) {
                count(tasks, outcome);
                planned++;
                rows.addAll(group);
                timeline.point(due, "planned");
                if (good) {
                    timeline.point(due, "successfulCohort");
                    successfulTimes.add(stop - due);
                    if (stop >= b)
                        after++;
                }
            }
            if (completed) {
                finished++;
                timeline.point(stop, "completed");
                if (due < a)
                    carry++;
            }
            for (var r : group) {
                double seconds = r.profile.duration() / 1000;
                if (completed)
                    delivered += seconds;
                if (cohort) {
                    count(outcomes, r.classification());
                    if (r.http >= 400 && "-".equals(r.upstream))
                        count(withoutUpstream, "http_" + r.http);
                    if (r.wire != 0)
                        sent++;
                    if (r.complete())
                        count(paths, w.workers.get(r.worker).local() ? "local" : "remote");
                }
                if (r.wire != 0) {
                    timeline.point(r.wire, "submitted");
                    timeline.interval(r.wire, r.end, "inFlight", false);
                    if (r.wire < a && r.end >= a)
                        inStart++;
                    if (r.wire < b && r.end >= b)
                        inEnd++;
                }
                if (!r.complete())
                    timeline.point(r.planned, r.classification());
                var c = batch.calls.get(r.cid);
                if (c == null)
                    continue;
                double actual = clip(c.at, c.end, a, b);
                busy += actual;
                timeline.point(c.at, "originStarts");
                timeline.interval(c.at, c.end, "busySeconds", true);
                if (good) {
                    double end = Math.min(c.end, c.at + seconds);
                    useful += clip(c.at, end, a, b);
                    timeline.interval(c.at, end, "usefulSeconds", true);
                } else
                    lost += actual;
            }
        }

        var timing = timing(rows, batch);
        timing.add("taskMs", ms(successfulTimes.stream().mapToDouble(Double::doubleValue)));
        var issues = new ArrayList<String>();
        var lag = p99(lag(rows));
        if (outcomes.containsKey("late") || lag != null && lag > .1)
            issues.add("generatorLag");
        var originLag = p99(
                rows.stream().map(r -> batch.calls.get(r.cid)).filter(Objects::nonNull).mapToDouble(o -> o.lag));
        if (originLag != null && originLag > .1)
            issues.add("originLag");
        if (outcomes.containsKey("refused"))
            issues.add("clientCapacity");
        int blocked = outcomes.getOrDefault("blocked", 0);
        var result = obj("case", label, "rep", 1, "seconds", Math.round(b - a), "planned", planned, "successful",
                tasks.getOrDefault("complete", 0), "completeInside", finished, "completedAfter", after, "carryIn",
                carry, "inFlightStart", inStart, "inFlightEnd", inEnd, "plannedCalls", rows.size(), "sent", sent,
                "blocked", blocked, "unsent", rows.size() - sent - blocked, "outcomes", outcomes, "taskOutcomes",
                tasks, "paths", paths, "withoutUpstreamStatus", withoutUpstream, "missingFirst",
                rows.stream().filter(r -> r.wire > 0 && r.first == 0).count(), "noBindingObserved",
                rows.stream().filter(r -> r.wire > 0 && r.worker == null).count(), "inputBytes",
                percentiles(rows.stream().filter(r -> r.input != 0).mapToDouble(r -> r.input), 1), "integrity",
                batch.proof, "issues", issues, "additionalFirstP99", timing.remove("rawAdditionalP99"), "timing",
                timing, "workerCount",
                rows.stream().map(r -> r.worker).filter(Objects::nonNull).distinct().count(), "batchPeakSessions",
                batch.sessions.stream().mapToInt(s -> num(s, "intervalPeak")).max().orElse(0), "providers",
                providers(w, batch, rows, a, b), "affinity", affinity(batch.rows, w.workers, a, b),
                "failedSeconds", lost, "busySeconds", busy, "busy", busy / (b - a), "usefulSeconds", useful,
                "effective", useful / (b - a), "completedEquivalent", delivered / (b - a));
        return result;
    }
}
