package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.ManualPlan.*;
import static com.xa.mass.llm.perf.Workload.*;

/** Source-only independent environments. Only completed, clean points are resumable. */
final class Scale {
    static final JsonObject INGRESS = obj("admin_requests_per_second", 4000, "admin_request_burst", 4000,
            "worker_connection_limit", 1536, "worker_total_connection_limit", 2048, "worker_connections", 8192,
            "worker_requests_per_second", 1000, "worker_request_burst", 2048);
    private final Manual runner;
    private final Path out;
    private final Map<Integer, Integer> ceilings = new HashMap<>();
    private final Map<String, JsonObject> scans = new LinkedHashMap<>();
    private final String signature;
    Scale(Manual runner) throws Exception {
        this.runner = runner;
        out = runner.out;
        var env = runner.cli.environment.deepCopy();
        env.remove("calibration");
        var matrix = obj();
        scan("full").keySet().forEach(k -> matrix.add(k, setting(k)));
        var contract = obj("version", "scale-java-v1", "environment", env, "profile", PROFILES.get(SHORT),
                "matrix", matrix, "ingress", INGRESS, "generators", 8, "inFlight", 2048, "seconds", 30, "warmup",
                15, "idleSeconds", 30);
        signature = sha(JSON.toJson(contract));
        write(out.resolve("workload.json"), obj("contract", contract, "digest", signature, "phase", phase()));
    }

    String phase() { return runner.cli.options.getOrDefault("--scale-phase", "full"); }
    static JsonObject totals(JsonObject res) {
        return obj("runtimeCores", ManualMetrics.cores(res, "runtime"), "hostCores",
                ManualMetrics.cores(res, "host-"), "hostThreads", res.get("fleetPeak_nativeThreads"), "hostFds",
                res.get("fleetPeak_openFileDescriptors"), "platformCores", res.get("platformCores"), "peakMiB",
                res.get("simultaneousPeakMiB"), "redisOps", res.get("redisOps"));
    }

    static void observe(World w, JsonObject row, Batch batch) throws Exception {
        var before = w.identity.getAsJsonObject("drained");
        w.drained();
        var after = w.identity.getAsJsonObject("drained");
        batch.sessions.add(after);
        int peak = batch.sessions.stream().mapToInt(x -> num(x, "intervalPeak")).max().orElseThrow();
        check(peak <= num(w.plan.scale(), "sessions"), "session_limit");
        row.add("sessionBatch",
                obj("peak", peak, "samples", batch.sessions.size(), "start", num(before, "reservedSlots"), "end",
                        num(after, "reservedSlots"), "rejected",
                        num(after, "rejectedSessions") - num(before, "rejectedSessions"), "overflows",
                        num(after, "overflows") - num(before, "overflows")));
        for (String key : List.of("point", "phase", "settings"))
            row.add(key, w.identity.get(key));
        long workers = batch.rows.stream()
                               .filter(r -> Metrics.inside(r.planned, batch.start, batch.end) && r.complete())
                               .map(r -> r.worker)
                               .distinct()
                               .count();
        row.addProperty("participating", workers);
        row.addProperty("participation", workers / (double) w.size());
        row.addProperty("registered", w.size());
        row.addProperty("verified", w.workers.size());
        if (row.getAsJsonObject("resources").has("roles")) {
            var delta = obj();
            var totals = totals(row.getAsJsonObject("resources"));
            var idle = totals(w.identity.getAsJsonObject("idle"));
            for (String k : totals.keySet())
                delta.addProperty(k, d(totals, k) - d(idle, k));
            row.add("totals", totals);
            row.add("aboveIdle", delta);
        }
    }

    void point(String point, String phase, int rep, List<Integer> rates) throws Exception {
        var config = setting(point);
        int hosts = num(config, "hosts");
        var topology = new LinkedHashMap<String, World.Supply>();
        for (int i = 0; i < hosts; i++)
            topology.put("host-" + (i + 1), new World.Supply(num(config, "workers") / hosts, i % 2 == 0 ? A : B));
        var plan = new World.Plan(topology, INGRESS, num(config, "candidates"), config, false, false);
        var identity = obj(
                "phase", phase, "point", point, "rep", rep, "settings", config, "rates", rates, "step", "start");
        int start = runner.results.size();
        runner.experiment(plan, identity, w -> {
            identity.addProperty("step", "precheck");
            identity.add("precheck", Manual.probe(w, true, true));
            w.measure();
            identity.addProperty("step", "calibration");
            if (!ceilings.containsKey(hosts))
                ceilings.put(hosts, runner.calibrate(w, true));
            identity.addProperty("step", "idle");
            w.drained();
            double t = now();
            Thread.sleep(30000);
            identity.add("idle", w.monitor.measure(t, t + 30, null, 0, 0, true));
            var probes = new JsonArray();
            identity.add("probes", probes);
            for (int rate : rates) {
                identity.addProperty("step", "measure-" + rate);
                w.drained();
                runner.fixed(w, phase + "-" + point + "-" + rate, rep, rate, 15, 30, ceilings.get(hosts), false);
                identity.addProperty("step", "recover-" + rate);
                probes.add(Manual.probe(w, true, false));
            }
            w.drained();
            identity.addProperty("digest", sha(JSON.toJson(runner.results.subList(start, runner.results.size()))));
        });
        if (phase.equals("scan"))
            for (var row : runner.results.subList(start, runner.results.size()))
                if (row.has("point"))
                    addScan(row);
    }

    static String key(JsonObject row) { return str(row, "case") + "/" + str(row, "repetition"); }
    void addScan(JsonObject row) {
        String point = str(row, "point");
        check(str(row, "phase").equals("scan") && setting(point).equals(row.get("settings"))
                        && scan("full").get(point).contains(num(row, "target")),
                "scan_condition");
        scans.putIfAbsent(point + "/" + num(row, "target"), row);
    }

    static List<JsonObject> checkedScan(JsonObject data, String signature) {
        check(signature.equals(str(data, "contract"))
                        && sha(JSON.toJson(data.get("results"))).equals(str(data, "digest")),
                "scan_digest");
        return data.getAsJsonArray("results").asList().stream().map(JsonElement::getAsJsonObject).toList();
    }

    Set<String> resume(Path source, List<String> selected) throws Exception {
        check(signature.equals(str(read(source.resolve("workload.json")), "digest")), "scale_identity");
        var all = lines(source.resolve("cases.jsonl"));
        var keep = new HashSet<String>();
        var completed = new HashSet<String>();
        var worlds = JsonParser.parseString(Files.readString(source.resolve("worlds.json"))).getAsJsonArray();
        for (var element : worlds) {
            var w = element.getAsJsonObject();
            String point = str(w, "point");
            boolean first = str(w, "phase").equals("scan");
            if (!str(w, "step").equals("complete") || first != (selected == null)
                    || !first && !selected.contains(point))
                continue;
            int rep = num(w, "rep");
            var rates = first ? scan("full").get(point) : rotate(CONFIRM, rep - 1);
            var redis = w.getAsJsonObject("redis");
            check(rep >= 1 && rep <= (first ? 1 : 3) && completed.add(point + "/" + rep) && yes(w, "cleanup")
                            && yes(w, "monitorDisabled") && yes(redis, "complete") && yes(redis, "positiveControl")
                            && Gate.total(redis, "hitCounts") == 0 && setting(point).equals(w.get("settings"))
                            && JSON.toJsonTree(rates).equals(w.get("rates"))
                            && w.getAsJsonArray("probes").size() == rates.size(),
                    "scale_world");
            int hosts = num(setting(point), "hosts");
            boolean controls = first && !ceilings.containsKey(hosts);
            var rows = all.stream()
                               .filter(r
                                       -> point.equals(str(r, "point")) && str(w, "phase").equals(str(r, "phase"))
                                                       && num(r, "repetition") == rep
                                               || controls
                                                       && (str(r, "case").startsWith("direct-" + hosts + "-")
                                                               || str(r, "case").endsWith("-control-" + hosts)))
                               .toList();
            check(sha(JSON.toJson(rows)).equals(str(w, "digest"))
                            && rows.stream()
                                       .filter(r -> r.has("point"))
                                       .map(r -> num(r, "target"))
                                       .toList()
                                       .equals(rates),
                    "scale_windows");
            if (controls) {
                check(rows.stream().filter(r -> str(r, "case").endsWith("-control-" + hosts)).count() == 2
                                && rows.stream().anyMatch(r -> yes(r, "direct")),
                        "scale_controls");
                ceilings.put(hosts,
                        rows.stream()
                                .filter(r -> yes(r, "direct") && str(r, "status").equals("achieved"))
                                .mapToInt(r -> num(r, "target"))
                                .max()
                                .orElse(0));
            }
            for (var r : rows) {
                check(keep.add(key(r)) && r.getAsJsonObject("reconciliation").getAsJsonObject("errors").isEmpty(),
                        "scale_integrity");
                if (first && r.has("point"))
                    addScan(r);
                runner.results.add(r);
                append(out.resolve("cases.jsonl"), r);
            }
            runner.worlds.add(w);
        }

        for (var r : lines(source.resolve("timeline.jsonl")))
            if (keep.contains(str(r, "case") + "/" + str(r, "rep")))
                append(out.resolve("timeline.jsonl"), r);
        write(out.resolve("worlds.json"), runner.worlds);
        return completed;
    }

    void run() throws Exception {
        var options = runner.cli.options;
        Path previous = options.containsKey("--scale-resume") ? Path.of(options.get("--scale-resume")) : null;
        if (previous != null) {
            var data = checkedScan(read(previous.resolve("scan.json")), signature);
            resume(previous, null);
            check(data.equals(List.copyOf(scans.values())), "scale_resume");
            write(out.resolve("resumed.json"),
                    obj("priorCalibration", read(previous.resolve("environment.json")).get("calibration"),
                            "points", scans.size()));
        }

        if (phase().equals("confirmation")) {
            for (var dir : runner.cli.scans)
                checkedScan(read(dir.resolve("scan.json")), signature).forEach(this::addScan);
            check(scans.size() == 35, "incomplete_scan");
        } else
            for (var p : scan(phase()).entrySet()) {
                if (!scans.containsKey(p.getKey() + "/" + p.getValue().getFirst()))
                    point(p.getKey(), "scan", 1, p.getValue());
                write(out.resolve("scan.json"),
                        obj("contract", signature, "digest", sha(JSON.toJson(scans.values())), "results",
                                scans.values()));
            }
        if (Set.of("supply", "admission").contains(phase()))
            return;
        var selected = choose(List.copyOf(scans.values()));
        check(!selected.isEmpty(), "no_valid_scan");
        write(out.resolve("selection.json"), selected);
        var completed = previous == null ? Set.of() : resume(previous, selected);
        for (int i = 0; i < 3; i++)
            for (String point : selected)
                if (!completed.contains(point + "/" + (i + 1)))
                    point(point, "confirmation", i + 1, rotate(CONFIRM, i));
    }
}
