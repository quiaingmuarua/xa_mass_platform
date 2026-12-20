package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;
import static com.xa.mass.llm.perf.ManualPlan.*;
import com.xa.mass.llm.perf.Generator.Load;

/** All manual experiments use the same transport, generator, observations and scoring. */
final class Manual {
    final Performance cli;
    final Path out;
    final boolean smoke, diagnostics;
    final List<JsonObject> worlds = new ArrayList<>(), results = new ArrayList<>();
    Manual(Performance cli) {
        this.cli = cli;
        out = cli.out;
        smoke = cli.suite.endsWith("smoke");
        diagnostics = "jfr".equals(cli.options.get("--diagnostics"));
    }

    interface Experiment {
        void measure(World w) throws Exception;
    }

    void experiment(World.Plan plan, JsonObject identity, Experiment run) throws Exception {
        worlds.add(identity);
        System.err.println("Starting " + identity);
        try (var w = new World(cli.bridge, plan, out, identity)) {
            w.start();
            run.measure(w);
            w.finish();
            identity.addProperty("step", "complete");
        } finally {
            write(out.resolve("worlds.json"), worlds);
        }
    }

    void record(JsonObject row, Batch b) throws Exception {
        results.add(row);
        append(out.resolve("cases.jsonl"), row);
        // Explicit trace allowlist. Do not serialize Attempt, raw IDs, credentials or payloads.
        try (var trace = Files.newBufferedWriter(
                     out.resolve("trace.jsonl"), StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (var r : b.rows) {
                var c = b.calls.get(r.cid);
                var line = obj("case", str(row, "case"), "rep", row.get("repetition"), "cid", sha(r.cid), "worker",
                        r.worker == null ? null : sha(r.worker), "mid", r.mid == null ? null : sha(r.mid), "model",
                        r.model, "group", r.group, "outcome", r.classification(), "planned", r.planned, "start",
                        r.start, "wireAt", r.wire, "first", r.first, "stop", r.stop, "end", r.end, "input",
                        r.input, "body", r.bytes, "events", r.events, "receipt", r.receipt, "origin",
                        c == null ? null
                                  : obj("provider", c.provider, "at", c.at, "end", c.end, "lag", c.lag, "outcome",
                                          c.outcome));
                trace.write(JSON.toJson(line));
                trace.newLine();
            }
        }

        System.err.printf("%s #%d %s %.2f qps %s%n", str(row, "case"), num(row, "repetition"), str(row, "status"),
                d(row.getAsJsonObject("metrics"), "qps"), row.get("issues"));
    }

    static JsonObject probe(World w, boolean scale, boolean cold) throws Exception {
        double start = now();
        var tries = new JsonArray();
        for (int offset : scale ? List.of(1, 10, 25, 50, 80, 110) : List.of(1)) {
            until(start + offset);
            if (now() - start >= 120)
                break;
            var batch = w.baseline(List.of(Load.one(1, A, SHORT), Load.one(1, B, SHORT)), 0, 1, false, false);
            w.qualified();
            tries.add(obj("after", now() - start, "attempts",
                    batch.rows.stream().map(Attempt::classification).toList(), "proof", batch.proof));
            if (num(batch.proof, "complete") == 2 && now() - start <= 120)
                return obj("attempts", tries);
            if (scale && cold
                    && batch.rows.stream().allMatch(r
                            -> r.complete()
                                    || r.http == 504 && r.mid != null && r.worker == null
                                            && !batch.calls.containsKey(r.cid)))
                return obj("coldTimeout", true, "attempts", tries);
        }

        w.identity.add("failedProbes", tries);
        throw new Failure("model_recovery");
    }

    JsonObject fixed(World w, String name, int rep, int rate, int warm, int span, int ceiling, boolean sdk)
            throws Exception {
        boolean direct = name.startsWith("direct-"), scale = cli.suite.equals("scale");
        var job = new Job(
                rate, warm + span, 0, 0, 1, scale ? 8 : 4, false, w.marker + World.token().substring(0, 12));
        var b = sdk ? w.baseline(List.of(Load.paced(rate / 2., A, SHORT), Load.paced(rate / 2., B, SHORT)), warm,
                        span, false, true)
                    : w.challenge(job, warm, scale ? 256 : 128, direct);
        var row = ManualMetrics.score(w, b, name, rep, rate, ceiling);
        row.addProperty("warmup", warm);
        row.addProperty("client", sdk ? "anthropic" : "java-http");
        if (scale && !direct && rate != 25)
            Scale.observe(w, row, b);
        record(row, b);
        return row;
    }

    int calibrate(World w, boolean scale) throws Exception {
        String suffix = scale ? "-" + w.topology.size() : "";
        var rates = new ArrayList<>(scale ? CONFIRM : RATES);
        rates.addFirst(scale ? 2500 : 1250);
        int ceiling = 0;
        for (int rate : rates) {
            var r = fixed(w, "direct" + suffix + "-" + rate, 1, rate, 2, smoke ? 5 : 20, 0, false);
            if (str(r, "status").equals("achieved")) {
                ceiling = Math.max(rate, ceiling);
                if (rate == rates.getFirst())
                    break;
            }
        }

        for (boolean sdk : List.of(true, false)) {
            var test = fixed(
                    w, (sdk ? "sdk" : "light") + "-control" + suffix, 1, 25, 2, smoke ? 4 : 10, ceiling, sdk);
            check(num(test.getAsJsonObject("metrics"), "complete") > 0, "empty_control");
        }

        w.identity.add("controls", probe(w, scale, false));
        return ceiling;
    }

    void challenge(String one) throws Exception {
        int repetitions = smoke ? 1 : Integer.parseInt(cli.options.getOrDefault("--repetitions", "3"));
        List<JsonObject> plan = new ArrayList<>();
        for (int i = 0; i < repetitions; i++) {
            plan.add(obj("config", "challenge", "rep", i + 1, "rates",
                    one == null ? rotate(RATES, i) : List.of(Integer.parseInt(one.substring(7)))));
            if (one == null && !smoke) {
                plan.add(obj("config", "default-ingress", "rep", i + 1, "rates", List.of(100)));
                plan.add(obj("config", "expanded-candidates", "rep", i + 1, "rates", List.of(500, 1000)));
            }
        }

        write(out.resolve("workload.json"),
                obj("plan", plan, "profile", PROFILES.get(SHORT), "config", CONFIG, "smoke", smoke, "diagnostics",
                        diagnostics));
        int[] ceiling = {0};
        for (var item : plan) {
            String config = str(item, "config");
            int candidates = config.equals("expanded-candidates") ? 64 : 32;
            var ingress = CONFIG.getAsJsonObject("ingress").deepCopy();
            if (config.equals("default-ingress"))
                ingress.keySet().removeIf(k -> !k.startsWith("worker_"));
            var setup = new World.Plan(pair(32, 32, false), ingress, candidates, null, false, diagnostics);
            experiment(setup, item, w -> {
                item.add("precheck", probe(w, false, false));
                w.measure();
                if (item == plan.getFirst())
                    ceiling[0] = calibrate(w, false);
                var probes = new JsonArray();
                item.add("probes", probes);
                for (var x : item.getAsJsonArray("rates")) {
                    String label = config.equals("challenge") ? "stream" : config;
                    fixed(w, label + "-" + x, num(item, "rep"), x.getAsInt(), smoke ? 2 : 15, smoke ? 5 : 30,
                            ceiling[0], false);
                    probes.add(probe(w, false, false));
                }
            });
        }
    }

    void baselineCase(World w, Case c, int rep) throws Exception {
        var loads = c.loads();
        if (c.percent() > 0) {
            var q = results.stream()
                            .filter(r -> str(r, "case").equals("short-" + c.seats()) && yes(r, "valid"))
                            .mapToDouble(r -> d(r.getAsJsonObject("metrics"), "qps"))
                            .sorted()
                            .toArray();
            check(q.length > 0 && q[0] > 0, "missing_reference");
            double median = (q[q.length / 2] + q[(q.length - 1) / 2]) / 2;
            loads = List.of(
                    new Load("normal", A, "short", 0, round(median * c.percent() / 100, 4), "normal", 0, false));
        }

        var b = w.baseline(loads, c.warm(), c.seconds(), c.direct(), false);
        var row = ManualMetrics.score(w, b, c.name(), rep, 0, 0);
        row.add("loads", JSON.toJsonTree(loads));
        row.addProperty("warmup", c.warm());
        row.addProperty("size", c.seats());
        if (c.name().equals("soak")) {
            var windows = new JsonArray();
            for (int i = 0; i < 6; i++) {
                double a = b.start + 300 * i;
                windows.add(obj("metrics", ManualMetrics.stats(b.rows, b, a, a + 300), "resources",
                        w.monitor.measure(a, a + 300, null, 0, 0, true)));
            }
            row.add("fiveMinuteWindows", windows);
            double t = now();
            Thread.sleep(120000);
            row.add("idle", w.monitor.measure(t, t + 120, null, 0, 0, true));
        }

        if (c.recovery())
            recover(w, b, row);
        if (c.mixed())
            row.add("contention", ManualMetrics.contention(b));
        record(row, b);
        check(!c.direct() || str(row, "status").equals("measured"), "fixture_calibration");
    }

    static void recover(World w, Batch b, JsonObject row) throws Exception {
        var waiting = new HashSet<String>();
        for (var r : b.rows)
            if (r.worker != null && r.outcome.matches("cancel|slow_close|stall_close"))
                waiting.add(r.worker);
        var seen = new HashMap<String, Double>();
        var checks = new JsonArray();
        double limit = now() + num(CONFIG.getAsJsonObject("defaults"), "recovery");
        while (true) {
            var probe = w.baseline(List.of(Load.one(w.size(), A, "short")), 0, 1, false, false);
            for (var r : probe.rows)
                if (r.complete() && waiting.contains(r.worker))
                    seen.putIfAbsent(r.worker, r.stop - b.end);
            int ok = num(probe.proof, "complete");
            checks.add(obj("afterSeconds", now() - b.end, "passed", ok));
            if (ok == w.size() && seen.keySet().equals(waiting))
                break;
            if (now() >= limit) {
                row.getAsJsonArray("issues").add("recoveryIncomplete");
                break;
            }
            Thread.sleep(1000);
        }

        row.add("recovery",
                obj("probes", checks, "closedWorkers", waiting.size(), "reusedAfterWindowSeconds",
                        seen.values().stream().sorted().toList()));
        if (Set.of("slow", "stall").contains(str(row, "case"))) {
            var blocked =
                    row.getAsJsonObject("groups").getAsJsonObject("disturbance").getAsJsonObject("writeBlockedMs");
            row.addProperty("backpressureObserved", blocked.has("max") && d(blocked, "max") > 100);
            row.add("receivePressure",
                    obj("queuedBytes", b.rows.stream().filter(r -> r.buffer > 0).map(r -> r.received).toList(),
                            "bufferSizes",
                            b.rows.stream().map(r -> r.buffer).filter(i -> i > 0).distinct().toList()));
        }
    }

    void run() throws Exception {
        String one = cli.options.get("--case");
        if (cli.suite.equals("scale"))
            new Scale(this).run();
        else if (cli.suite.startsWith("challenge"))
            challenge(one);
        else {
            var cases = selection(smoke, one, cli.options.get("--start-at"));
            write(out.resolve("workload.json"), obj("config", CONFIG, "cases", cases, "diagnostics", diagnostics));
            for (int i = 0; i < cases.size();) {
                Case first = cases.get(i);
                int end = i + 1;
                while (end < cases.size() && first.group().equals(cases.get(end).group()))
                    end++;
                var group = cases.subList(i, end);
                experiment(first.plan(diagnostics), obj("first", first.name()), w -> {
                    var probe = w.baseline(List.of(Load.one(2, A, "short")), 0, 1, false, false);
                    check(num(probe.proof, "complete") == 2, "baseline_precheck");
                    w.identity.add("precheck", probe.proof);
                    w.measure();
                    for (var c : group)
                        for (int n = 1; n <= c.reps(); n++)
                            baselineCase(w, c, n);
                });
                i = end;
            }
        }

        var manifest = obj("suite", cli.suite, "cleanup", true, "privacy", true, "worlds", worlds, "windows",
                results.stream().map(Scale::key).toList());
        var hashes = obj();
        for (String file :
                List.of("environment.json", "cases.jsonl", "timeline.jsonl", "worlds.json", "workload.json"))
            hashes.addProperty(file, digest(out.resolve(file)));
        manifest.add("hashes", hashes);
        write(out.resolve("reconciliation.json"), manifest);
        var history = cli.options.get("--history");
        ManualReport.write(out, cli.suite.equals("scale"), history == null ? null : Path.of(history));
    }

    static void report(Path out, boolean plot) throws Exception { ManualReport.write(out, plot, null); }
}
