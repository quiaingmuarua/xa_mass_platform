package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.util.*;
import static com.xa.mass.llm.perf.Data.*;

final class Gate {
    static int total(JsonObject row, String key) {
        return row.getAsJsonObject(key)
                .entrySet()
                .stream()
                .mapToInt(e -> {
                    var n = e.getValue().getAsInt();
                    check(n >= 0, "negative_count");
                    return n;
                })
                .sum();
    }

    static int value(JsonObject o, String key) { return o.has(key) ? num(o, key) : 0; }
    static void counts(JsonObject r, boolean smoke) {
        String name = str(r, "case");
        boolean shortWindow = name.startsWith("short-");
        int planned = num(r, "planned"), successful = num(r, "successful"), calls = num(r, "plannedCalls");
        int seconds = num(r, "seconds");
        check(num(r, "rep") == 1 && r.getAsJsonObject("integrity").getAsJsonObject("errors").isEmpty()
                        && JSON.toJsonTree(Delivery.quality(r, smoke)).equals(r.get("failures")),
                "incorrect_quality");
        check(total(r, "taskOutcomes") == planned
                        && value(r.getAsJsonObject("taskOutcomes"), "complete") == successful
                        && total(r, "paths") == value(r.getAsJsonObject("outcomes"), "complete")
                        && calls == total(r, "outcomes")
                        && calls == num(r, "sent") + num(r, "blocked") + num(r, "unsent")
                        && value(r.getAsJsonObject("outcomes"), "blocked") == num(r, "blocked")
                        && successful <= planned
                        && successful - num(r, "completedAfter") + num(r, "carryIn") == num(r, "completeInside")
                        && d(r, "usefulSeconds") <= d(r, "busySeconds") + 1e-6 && d(r, "usefulSeconds") >= 0
                        && Math.abs(d(r, "effective") * seconds - d(r, "usefulSeconds")) <= 1e-6
                        && Math.abs(d(r, "busy") * seconds - d(r, "busySeconds")) <= 1e-6,
                "accounting");
        int n = smoke ? switch (name) {
            case "main","down"->10;case "up"->20;case "overload"->50;case "recovery"->5;default->75;
        }:
                switch (name) {
            case "main"->18000;case "up"->19200;case "down"->15000;
            case "overload"->2400;case "recovery"->1200;default->30300;
        };
        int expected=smoke?(shortWindow||name.equals("overload")||name.equals("recovery")?5:10)
                :shortWindow?30:name.equals("overload")?60:name.equals("recovery")?120:600;
                check(planned == n && seconds == expected && calls == (shortWindow ? 1 : 3) * n, "wrong_workload");
                if (Set.of("main", "up", "down", "short-1").contains(name)) {
                    var integrity = r.getAsJsonObject("integrity");
                    var guards = integrity.getAsJsonObject("guards");
                    int guard = total(guards, "before");
                    check(guard == total(guards, "after")
                                    && guard * 2 + calls * (shortWindow ? 3 : 1) == num(integrity, "offered"),
                            "guard_counts");
                }
                }
                static String status(boolean invalid, boolean missed) {
                    return invalid ? "invalid" : missed ? "miss" : "passed";
                }
                static JsonObject verdict(List<JsonObject> rows, boolean smoke) {
                    check(!rows.isEmpty(), "missing_main");
                    String direction = Delivery.branch(rows.getFirst(), smoke);
                    var names = new ArrayList<>(List.of("main"));
                    if (direction != null)
                        names.addAll(List.of(direction, "overload", "recovery"));
                    names.addAll(List.of("short-1", "short-2", "short-3"));
                    check(rows.stream().map(r -> str(r, "case")).toList().equals(names), "window_order");
                    var shorts = rows.subList(rows.size() - 3, rows.size());
                    int inside = num(shorts.getFirst(), "inside90"), warm = num(shorts.getFirst(), "warmCarry90");
                    check(shorts.stream().allMatch(
                                  r -> num(r, "inside90") == inside && num(r, "warmCarry90") == warm)
                                    && inside + warm
                                            == shorts.stream().mapToInt(r -> num(r, "completeInside")).sum()
                                    && warm >= num(shorts.getFirst(), "carryIn"),
                            "carry_or_drain");
                    var issues = new ArrayList<String>();
                    var misses = new ArrayList<String>();
                    var experiments = obj();
                    var measures = obj();
                    for (String phase : List.of("tasks", "short")) {
                        int firstIssue = issues.size(), firstMiss = misses.size();
                        for (var r : rows) {
                            String name = str(r, "case");
                            if (name.startsWith("short-") != phase.equals("short"))
                                continue;
                            counts(r, smoke);
                            r.getAsJsonArray("issues").forEach(e -> issues.add(name + "/" + e.getAsString()));
                            if (!name.equals("up") && !name.equals("down"))
                                r.getAsJsonArray("failures")
                                        .forEach(e -> misses.add(name + "/" + e.getAsString()));
                            var resources = r.getAsJsonObject("resources");
                            var metrics = obj("effective", r.get("effective"), "successRate",
                                    d(r, "successful") / d(r, "planned"), "verifiedPerSecond",
                                    d(r, "completeInside") / d(r, "seconds"), "extraFirstP99Ms",
                                    r.getAsJsonObject("timing").getAsJsonObject("additionalFirstMs").get("p99"),
                                    "runtimeCores",
                                    resources.getAsJsonObject("roles").getAsJsonObject("runtime").get("cpuCores"),
                                    "platformCores", resources.get("platformCores"), "peakMiB",
                                    resources.get("simultaneousPeakMiB"));
                            if (resources.get("perTask") instanceof JsonObject unit)
                                unit.entrySet().forEach(e -> metrics.add(e.getKey(), e.getValue()));
                            measures.add(name, metrics);
                        }
                        experiments.addProperty(
                                phase, status(issues.size() > firstIssue, misses.size() > firstMiss));
                    }
                    return obj("status", status(!issues.isEmpty(), !misses.isEmpty()), "experiments", experiments,
                            "branch", direction, "issues", issues, "missed", misses, "measures", measures);
                }
                static void deployment(JsonObject world) {
                    var redis = world.getAsJsonObject("redis");
                    var markers = redis.getAsJsonObject("hitCounts");
                    check(yes(world, "monitorDisabled") && yes(world, "cleanup") && yes(redis, "complete")
                                    && yes(redis, "positiveControl") && d(redis, "hashWrites") > 0
                                    && markers.has("consumer") && markers.has("input")
                                    && markers.keySet().containsAll(world.getAsJsonObject("topology").keySet())
                                    && total(redis, "hitCounts") == 0
                                    && num(world, "properties") == num(world, "seats"),
                            "deployment_seal");
                }
                static void verifyWorlds(JsonObject proof, List<JsonObject> rows, JsonObject spec) {
                    check(yes(proof, "cleanup") && yes(proof, "privacy"), "seal");
                    var worlds = proof.getAsJsonArray("worlds");
                    check(worlds.size() == 2, "world_count");
                    boolean smoke = yes(spec, "smoke");
                    for (int i = 0; i < 2; i++) {
                        var w = worlds.get(i).getAsJsonObject();
                        deployment(w);
                        check(w.getAsJsonObject("redis").getAsJsonObject("hitCounts").keySet().containsAll(
                                        List.of("personal", "peer1", "peerKey", "provider")),
                                "credential_coverage");
                        check(spec.get("topology").equals(w.get("topology")) && d(w, "clockErrorMs") < 1,
                                "supply");
                        var budget = w.getAsJsonObject("budget");
                        for (String role : List.of("runtime", "nginx", "host", "redis")) {
                            var finalCounters = budget.getAsJsonObject("final").getAsJsonObject(role);
                            check(finalCounters != null && d(finalCounters, "oom") == 0
                                            && d(finalCounters, "swapBytes") == 0,
                                    "budget_exhausted");
                        }
                        var cpus = budget.getAsJsonArray("runtimeCPUs");
                        var helpers = budget.getAsJsonArray("helperCPUs");
                        for (var v : spec.getAsJsonObject("ingress").entrySet())
                            check(v.getValue().equals(w.getAsJsonObject("gateway").get(v.getKey())),
                                    "ingress_setting");
                        var drained = w.getAsJsonObject("drained");
                        int n = smoke ? 4 : 400;
                        check(str(w, "name").equals(i == 0 ? "tasks" : "short") && num(w, "seats") == n
                                        && num(w, "assignmentBatch") == 200 && num(w, "eligibleAtStart") == n
                                        && num(w, "eligibleAfterDrain") == n && num(drained, "reservedSlots") == 0
                                        && num(drained, "active") == 0 && num(drained, "queuedBytes") == 0
                                        && budget.get("limits").equals(spec.get("resourceLimits"))
                                        && cpus.size() == 2 && helpers.size() >= 2
                                        && !cpus.get(0).equals(cpus.get(1)) && !helpers.contains(cpus.get(0))
                                        && !helpers.contains(cpus.get(1)) && num(budget, "redisMiB") == 1024
                                        && yes(w, "monitorDisabled") && yes(w, "cleanup"),
                                "world_limits");
                        var direct = w.getAsJsonObject("direct");
                        check(yes(w, "calibrated") == Delivery.calibrated(direct), "control_mismatch");
                        check(num(w.getAsJsonObject("precheck"), "offered") == (smoke ? 30 : 150)
                                        && num(w.getAsJsonObject("idle"), "samples") >= (smoke ? 4 : 16),
                                "precheck_counts");
                        if (!smoke && i == 0)
                            check(num(w.getAsJsonObject("warmup"), "offered") == 600, "warmup");
                        if (smoke)
                            check(num(direct, "offered") == (i == 0 ? 15 : 250), "smoke_calibration");
                        if (!smoke)
                            check(num(direct, "rate") == (i == 0 ? 40 : 1250)
                                            && num(direct, "offered") == (i == 0 ? 5400 : 25000)
                                            && w.getAsJsonObject("precheck")
                                                       .getAsJsonObject("paths")
                                                       .keySet()
                                                       .equals(Set.of("local", "remote")),
                                    "preflight");
                        for (var r : rows)
                            if (str(r, "case").startsWith("short-") == (i == 1)) {
                                check(r.getAsJsonArray("issues").contains(new JsonPrimitive("directCalibration"))
                                                != Delivery.calibrated(direct),
                                        "direct_calibration");
                                var measurement = r.getAsJsonObject("resources");
                                check(num(measurement, "samples") >= .8 * num(r, "seconds")
                                                && d(measurement, "maxGap") <= 3,
                                        "sample_coverage");
                                check(measurement.getAsJsonObject("roles").keySet().containsAll(Set.of(
                                              "load", "origin", "runtime", "nginx", "redis", "host-remote")),
                                        "resource_roles");
                            }
                    }
                }
        }
