package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.nio.file.Files;
import java.util.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;
import static com.xa.mass.llm.perf.Metrics.*;

final class Delivery {
    static final String VERSION = str(SPEC, "version");
    static final String ENGINE = "java-http1-v1";
    final Performance perf;
    final boolean smoke, interrupt;
    final List<JsonObject> cases = new ArrayList<>(), worlds = new ArrayList<>();
    private String phase = "setup";
    JsonObject current = obj();

    Delivery(Performance perf) {
        this.perf = perf;
        smoke = perf.suite.startsWith("delivery-smoke");
        interrupt = perf.suite.equals("delivery-smoke-down");
    }

    static JsonObject budgetConfig(String name) {
        return CONFIG.getAsJsonObject("deliveryBudgets").getAsJsonObject(name);
    }

    static World.Plan plan(boolean smoke, String budget) {
        int n = smoke ? 1 : 100;
        var supply = new LinkedHashMap<String, World.Supply>();
        supply.put("local-01", new World.Supply(n, List.of(A), true));
        supply.put("local-02", new World.Supply(n, List.of(A), true));
        supply.put("remote", new World.Supply(n * 2, A));
        var ingress = CONFIG.getAsJsonObject("ingress").deepCopy();
        ingress.addProperty("worker_connection_limit", 512);
        ingress.addProperty("worker_total_connection_limit", 1024);
        ingress.addProperty("worker_connections", 8192);
        var scale = budgetConfig(budget).deepCopy();
        if (!scale.has("clientIdle")) scale.addProperty("clientIdle", 256);
        scale.addProperty("virtualThreads", true);
        scale.addProperty("batch", num(SPEC, "assignmentBatch"));
        var runtime = SPEC.getAsJsonObject("runtime");
        scale.addProperty("tomcat", num(runtime, "tomcat"));
        return new World.Plan(supply, ingress, smoke ? 4 : num(runtime, "candidates"), scale, true, false);
    }

    static JsonObject templates() {
        JsonObject sizes = obj();
        String task = "a".repeat(64);
        for (int k = 0; k < 3; k++) {
            var messages = new JsonArray();
            messages.add(initial(task, k));
            List<Integer> lengths = new ArrayList<>();
            for (int i = 0; i < rounds(k); i++) {
                String id = task + "." + k + "." + i + ".1";
                Profile p = profile(id);
                verifyHistory(id, messages);
                lengths.add(request(id, A, messages, p).length);
                history(messages, p.answer(id));
                if (k == 0) {
                    var other = "b".repeat(64);
                    var follow = task + "/" + other + ".0.0.1";
                    messages.add(initial(other, 0));
                    verifyHistory(follow, messages);
                    lengths.add(request(follow, A, messages, profile(follow)).length);
                }
            }
            sizes.add(str(template(k), "name"), JSON.toJsonTree(lengths));
        }

        return sizes;
    }

    static JsonObject spec(boolean smoke, boolean interrupt) {
        return spec(smoke, interrupt, str(SPEC, "budget"));
    }

    static JsonObject spec(boolean smoke, boolean interrupt, String budget) {
        check(!interrupt || smoke, "fault_in_measurement");
        var config = plan(smoke, budget);
        var tasks = SPEC.deepCopy();
        tasks.addProperty("budget", budget);
        return obj("version", VERSION, "engine", ENGINE, "smoke", smoke, "interrupt", interrupt, "tasks", tasks,
                "topology", config.topology(), "sessions", num(config.scale(), "sessions"), "candidates", config.candidates(),
                "outputBytes", num(config.scale(), "outputBytes"), "shared", yes(config.scale(), "shared"),
                "tomcat", num(config.scale(), "tomcat"), "usageEnabled", true,
                "assignmentBatch", num(SPEC, "assignmentBatch"), "virtualThreads", true, "leaseMs",
                num(tasks.getAsJsonObject("runtime"), "leaseMs"),
                "requestTemplateBytes", templates(), "ingress", config.ingress(), "rateProfiles",
                CONFIG.get("profiles"), "seed", SEED, "clientShards", 4, "perShard", 256, "clientProcesses", 1,
                "compileScale", config.scale().get("compileScale"), "originProcesses", 1,
                "clientIdle", num(config.scale(), "clientIdle"), "timeBase", "monotonic-calibrated-v1", "transport", "OkHttp/4.12.0",
                "resourceLimits",
                obj("runtime", List.of(num(config.scale(), "runtimeCpus"), 4096), "host", List.of(2, 2048), "nginx", List.of(1, 512)));
    }

    static List<String> quality(JsonObject row, boolean smoke) {
        var errors = new ArrayList<String>();
        String name = str(row, "case");
        if (name.startsWith("short-")) {
            int goal = (smoke ? 10 : 1000) * num(row, "seconds");
            if (num(row, "inside90") < 3 * goal)
                errors.add("shortCarry");
            if (num(row, "completeInside") < goal)
                errors.add("shortQps");
        } else if (!name.equals("overload")) {
            if (name.equals("recovery")
                    && !row.getAsJsonObject("paths").keySet().equals(Set.of("local", "remote")))
                errors.add("recoveryPaths");
            if (num(row, "successful") * 1000L < num(row, "planned") * 999L)
                errors.add("taskSuccess");
            if (row.get("additionalFirstP99").isJsonNull() || d(row, "additionalFirstP99") > .5)
                errors.add("firstDelta");
            if (name.equals("main") && !smoke && d(row, "usefulSeconds") < 204000)
                errors.add("capacity");
        }

        return errors;
    }

    static String branch(JsonObject row, boolean smoke) {
        if (!row.getAsJsonArray("issues").isEmpty())
            return null;
        return quality(row, smoke).isEmpty() ? "up" : "down";
    }

    static boolean calibrated(JsonObject direct) {
        var lag = direct.getAsJsonObject("lagMs");
        var sender = direct.getAsJsonObject("senderMs");
        return num(direct, "offered") == num(direct, "complete") && lag.has("p99") && sender.has("p99")
                && d(lag, "p99") <= 100 && d(sender, "p99") <= 100;
    }

    // Persist only between batches. Keep the aggregate, never the request or response ledger.
    void checkpoint(String phase) {
        this.phase = phase;
        current = obj();
        snapshot(null);
    }

    void snapshot(Exception failure) {
        try {
            var world = worlds.isEmpty() ? obj() : worlds.getLast();
            var reason = failure == null ? "incomplete"
                    : failure instanceof Failure ? failure.getMessage() : "measurement_failed";
            var windows = new JsonArray();
            cases.forEach(windows::add);
            var progress = obj("run", Publication.failureRecord(), "experiment", str(world, "name"), "phase",
                    phase, "reason", reason, "batch", current, "windows", windows);
            if (world.has("direct"))
                progress.add("calibration", world.get("direct"));
            write(perf.out.resolve("progress.json"), Publication.diagnostics(progress));
        } catch (Exception ignored) {
            System.err.println("Diagnostic snapshot unavailable");
        }
    }

    Batch batch(World w, String phase, int rate, int span, int guard, int recovery, int speed, boolean multi,
            boolean direct, boolean fault) throws Exception {
        checkpoint(phase);
        var job = new Job(rate, span, guard, recovery, speed, 4, multi, w.marker + "-" + System.nanoTime());
        var batch = w.fixed(job, 256, direct, fault);
        current = batch.proof;
        batch.verifyPlan(job);
        return batch;
    }

    JsonObject preflight(World w, boolean multi) throws Exception {
        var pre = batch(w, "precheck", smoke ? 1 : 5, 10, 0, 0, 10, true, false, false);
        check(smoke || pre.proof.getAsJsonObject("paths").keySet().equals(Set.of("local", "remote")),
                "cold_paths");
        w.identity.add("precheck", pre.proof);
        w.measure();
        if (!smoke)
            Thread.sleep(30000);
        int rate = multi ? (smoke ? 1 : 40) : (smoke ? 50 : num(SPEC.getAsJsonObject("short"), "calibration"));
        var control = batch(w, "calibration", rate, smoke ? 5 : multi ? 45 : 20, 0, 0, smoke ? 10 : 1, multi,
                true, false);
        var proof = control.proof;
        proof.addProperty("rate", rate);
        proof.add("senderMs", ms(lag(control.rows)));
        proof.add("lagMs", ms(control.calls.values().stream().mapToDouble(r -> r.lag)));
        w.identity.add("direct", proof);
        w.identity.addProperty("calibrated", calibrated(proof));
        System.err.println("Direct calibration " + str(w.identity, "name") + " " + JSON.toJson(proof));
        double idle = now();
        Thread.sleep(smoke ? 5000 : 20000);
        return w.monitor.measure(idle, now(), null, 0, 0, true);
    }

    JsonObject measure(World w, String name, JsonObject idle) throws Exception {
        boolean overload = name.equals("overload"), shorts = name.equals("short");
        var shortSpec = SPEC.getAsJsonObject("short");
        int rate = shorts ? (smoke ? 15 : num(shortSpec, "rate"))
                : smoke   ? Map.of("main", 1, "up", 2, "down", 1, "overload", 10).get(name)
                          : num(SPEC.getAsJsonObject("rates"), name);
        int span = shorts  ? (smoke ? 15 : num(shortSpec, "seconds"))
                : overload ? (smoke ? 5 : 60)
                : smoke    ? 10
                           : num(SPEC, "seconds");
        int guard = overload ? 0
                : shorts     ? (smoke ? 3 : num(shortSpec, "warmup"))
                : smoke      ? 5
                             : num(SPEC, "guard");
        int speed = smoke ? 10 : 1;
        boolean fault = interrupt && name.equals("main");
        System.err.printf("Measuring %s at %d/s for %ds%n", name, rate, span);
        var batch = batch(w, name, rate, span, guard, overload ? (smoke ? 10 : 180) : 0, speed, !shorts,
                false, fault);
        double start = batch.start, end = start + span;
        if (guard > 0) {
            Map<String, Integer> before = new TreeMap<>(), after = new TreeMap<>();
            for (var r : batch.rows)
                if (!inside(r.due, start, end))
                    count(r.due < start ? before : after, r.classification());
            batch.proof.add("guards", obj("before", before, "after", after));
        }

        int total = shorts ? 3 : overload ? 2 : 1;
        for (int i = 0; i < total; i++) {
            String label = shorts ? "short-" + (i + 1) : i == 1 ? "recovery" : name;
            double a = shorts ? start + i * span / 3 : i == 1 ? end + (smoke ? 5 : 60) : start;
            double b = shorts ? a + span / 3 : i == 1 ? batch.end : end;
            var row = evaluate(w, batch, label, a, b,
                    shorts ? Double.POSITIVE_INFINITY : d(SPEC, "taskDeadline") / speed, idle,
                    yes(w.identity, "calibrated"));
            if (fault)
                check(num(row.getAsJsonObject("outcomes"), "interrupted") == 1, "missed_interruption");
            if (shorts) {
                row.addProperty("inside90",
                        batch.rows.stream()
                                .filter(r -> r.complete() && inside(r.due, start, end) && r.stop < end)
                                .count());
                row.addProperty("warmCarry90",
                        batch.rows.stream()
                                .filter(r -> r.complete() && r.due < start && inside(r.stop, start, end))
                                .count());
            }
            row.add("budget", w.budget());
            row.add("failures", JSON.toJsonTree(quality(row, smoke)));
            cases.add(row);
            append(perf.out.resolve("cases.jsonl"), row);
            System.err.printf("%s %d/%d effective %.2f issues %s failures %s%n", label, num(row, "successful"),
                    num(row, "planned"), d(row, "effective"), row.get("issues"), row.get("failures"));
        }

        return cases.getLast();
    }

    void run() throws Exception {
        try {
            execute();
        } catch (Exception failure) {
            snapshot(failure);
            var file = perf.out.resolve("diagnostic.json");
            if (perf.shortDiagnostic && !Files.exists(file))
                write(file, obj("status", "failed", "budget", perf.budget, "eligible", false));
            throw failure;
        }
    }

    private void execute() throws Exception {
        var spec = spec(smoke, interrupt, perf.budget);
        if (perf.shortDiagnostic)
            spec.addProperty("diagnosticOnly", true);
        write(perf.out.resolve("workload.json"), spec);
        for (boolean multi : perf.shortDiagnostic ? List.of(false) : List.of(true, false)) {
            var identity = obj("name", multi ? "tasks" : "short");
            worlds.add(identity);
            checkpoint("setup");
            try (var w = new World(perf.bridge, plan(smoke, perf.budget), perf.out, identity)) {
                w.start();
                var idle = preflight(w, multi);
                identity.add("idle", idle);
                if (perf.shortDiagnostic && !yes(identity, "calibrated")) {
                    w.finish();
                    Gate.verifyUsage(identity, num(identity.getAsJsonObject("precheck"), "complete"));
                    write(perf.out.resolve("diagnostic.json"), obj("status", "invalid", "reason", "directCalibration",
                            "eligible", false, "budget", perf.budget, "control", identity.get("direct")));
                    throw new Failure("direct_calibration");
                }
                if (multi) {
                    if (!smoke)
                        identity.add("warmup", batch(w, "warmup", 10, 20, 0, 0, 1, true, false, false).proof);
                    var main = measure(w, "main", idle);
                    var direction = branch(main, smoke);
                    if (direction != null) {
                        measure(w, direction, idle);
                        measure(w, "overload", idle);
                    }
                } else
                    measure(w, "short", idle);
                checkpoint("cleanup");
                w.finish();
            } finally {
                write(perf.out.resolve("worlds.json"), worlds);
            }
        }

        checkpoint("publication");
        if (perf.shortDiagnostic) {
            // Never emit the two-world publication or a historical run record.
            Gate.verifyWorld(worlds.getFirst(), cases, spec, true);
            check(worlds.getFirst().getAsJsonObject("budget").get("allowedCPUs")
                            .equals(perf.environment.get("affinity")), "cpu_affinity");
            var report = Gate.verdict(cases, false, true);
            report.add("usage", worlds.getFirst().get("usage"));
            report.addProperty("eligible", false);
            report.addProperty("budget", perf.budget);
            write(perf.out.resolve("diagnostic.json"), report);
            System.err.println("Short diagnostic only: " + report.get("status") + " " + report.get("missed"));
            check(str(report, "status").equals("passed"), "short_diagnostic");
        } else {
            Publication.publish(perf, spec, worlds, cases);
        }
    }
}
