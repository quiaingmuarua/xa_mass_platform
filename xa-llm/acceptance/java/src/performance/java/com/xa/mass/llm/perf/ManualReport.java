package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;
import static com.xa.mass.llm.perf.Data.*;

/** Offline reporting never submits a request or upgrades a partial repetition. */
final class ManualReport {
    static JsonObject summarize(List<JsonObject> group) {
        var valid = group.stream().filter(r -> yes(r, "valid")).toList();
        double[] q = valid.stream().mapToDouble(r -> d(r.getAsJsonObject("metrics"), "qps")).sorted().toArray();
        return obj("attempted", group.size(), "valid", q.length, "statuses",
                group.stream().map(r -> str(r, "status")).toList(), "stable",
                group.size() == 3 && group.stream().allMatch(r -> str(r, "status").equals("achieved")),
                "medianQps", q.length < 2 ? null : (q[q.length / 2] + q[(q.length - 1) / 2]) / 2);
    }

    static void validate(Path path, List<JsonObject> rows) throws Exception {
        var proof = read(path.resolve("reconciliation.json"));
        check(yes(proof, "cleanup") && yes(proof, "privacy")
                        && JSON.toJsonTree(rows.stream().map(Scale::key).toList()).equals(proof.get("windows")),
                "missing_manual_window");
        var hashes = proof.getAsJsonObject("hashes");
        for (String file :
                List.of("environment.json", "cases.jsonl", "timeline.jsonl", "worlds.json", "workload.json"))
            check(digest(path.resolve(file)).equals(str(hashes, file)), "manual_digest");
        var spec = read(path.resolve("workload.json"));
        var expected = new HashSet<String>();
        if (spec.has("cases")) {
            for (var e : spec.getAsJsonArray("cases")) {
                var c = e.getAsJsonObject();
                for (int i = 1; i <= num(c, "reps"); i++)
                    expected.add(str(c, "name") + "/" + i);
            }
        } else if (spec.has("plan")) {
            expected.addAll(List.of("direct-1250/1", "sdk-control/1", "light-control/1"));
            if (!str(rows.getFirst(), "status").equals("achieved"))
                for (int rate : ManualPlan.RATES)
                    expected.add("direct-" + rate + "/1");
            for (var e : spec.getAsJsonArray("plan")) {
                var c = e.getAsJsonObject();
                String name = str(c, "config");
                for (var rate : c.getAsJsonArray("rates"))
                    expected.add((name.equals("challenge") ? "stream" : name) + "-" + rate + "/" + num(c, "rep"));
            }
        } else {
            var phase = str(spec, "phase");
            if (!phase.equals("confirmation"))
                ManualPlan.scan(phase).forEach(
                        (k, v) -> v.forEach(r -> expected.add("scan-" + k + "-" + r + "/1")));
            if (phase.equals("full") || phase.equals("confirmation")) {
                var selected =
                        JsonParser.parseString(Files.readString(path.resolve("selection.json"))).getAsJsonArray();
                for (var point : selected)
                    for (int rate : ManualPlan.CONFIRM)
                        for (int i = 1; i <= 3; i++)
                            expected.add("confirmation-" + point.getAsString() + "-" + rate + "/" + i);
            }
            for (var r : rows)
                if (!r.has("phase"))
                    expected.add(Scale.key(r));
        }

        for (var row : rows)
            check(expected.remove(Scale.key(row)), "unplanned_manual_window");
        check(expected.isEmpty(), "missing_manual_window");
    }

    static JsonObject measures(List<JsonObject> rows) {
        var result = obj();
        for (String key : List.of("qps", "attainment", "cohortSuccess", "rejectRate", "timeoutRate", "e2eMs",
                     "cpuMillisPerSuccess", "redisPerSuccess")) {
            double[] a = rows.stream()
                                 .filter(r -> yes(r, "valid"))
                                 .map(r -> {
                                     var m = r.getAsJsonObject("metrics");
                                     if (key.equals("e2eMs"))
                                         return m.getAsJsonObject(key).get("p99");
                                     return (m.has(key) ? m : r.getAsJsonObject("costs")).get(key);
                                 })
                                 .filter(v -> v != null && !v.isJsonNull())
                                 .mapToDouble(JsonElement::getAsDouble)
                                 .sorted()
                                 .toArray();
            result.add(key,
                    obj("n", a.length, "min", a.length > 0 ? a[0] : null, "max",
                            a.length > 0 ? a[a.length - 1] : null, "median",
                            a.length >= 2 ? (a[a.length / 2] + a[(a.length - 1) / 2]) / 2 : null));
        }

        return result;
    }

    static void write(Path path, boolean plot, Path history) throws Exception {
        var rows = lines(path.resolve("cases.jsonl"));
        check(!rows.isEmpty(), "empty_campaign");
        validate(path, rows);
        for (var w : JsonParser.parseString(Files.readString(path.resolve("worlds.json"))).getAsJsonArray()) {
            var world = w.getAsJsonObject();
            Gate.deployment(world);
            check(str(world, "step").equals("complete"), "partial_world");
            if (world.has("rates"))
                check(world.getAsJsonArray("probes").size() == world.getAsJsonArray("rates").size(),
                        "missing_probe");
        }

        var timeline = new HashMap<String, Set<Integer>>();
        for (var t : lines(path.resolve("timeline.jsonl"))) {
            var ids = timeline.computeIfAbsent(str(t, "case") + "/" + num(t, "rep"), k -> new HashSet<>());
            check(ids.add(num(t, "second")), "duplicate_second");
        }

        var summary = obj();
        var markdown = new StringBuilder(
                "# Streaming Performance\n\n| Case | Repetition | Result | Completed / planned | QPS | p99 ms | CPU ms/success | Redis/success | Issues |\n|---|---:|---|---:|---:|---:|---:|---:|---|\n");
        for (var r : rows) {
            var seconds = timeline.remove(Scale.key(r));
            int n = num(r, "seconds");
            check(seconds != null && seconds.size() == n && seconds.stream().allMatch(i -> i > 0 && i <= n)
                            && r.getAsJsonObject("reconciliation").getAsJsonObject("errors").isEmpty(),
                    "manual_evidence");
            var m = r.getAsJsonObject("metrics");
            var cost = r.getAsJsonObject("costs");
            markdown.append("| ")
                    .append(str(r, "case"))
                    .append(" | ")
                    .append(num(r, "repetition"))
                    .append(" | ")
                    .append(str(r, "status"))
                    .append(" | ")
                    .append(num(m, "complete"))
                    .append(" / ")
                    .append(num(m, "planned"))
                    .append(" | ")
                    .append(str(m, "qps"))
                    .append(" | ")
                    .append(str(m.getAsJsonObject("latencyMs"), "p99"))
                    .append(" | ")
                    .append(str(cost, "cpuMillisPerSuccess"))
                    .append(" | ")
                    .append(str(cost, "redisPerSuccess"))
                    .append(" | ")
                    .append(r.get("issues"))
                    .append(" |\n");
        }

        check(timeline.isEmpty(), "unknown_case");
        markdown.append(
                "\n## Repeated windows\n\nMedian needs two valid repetitions. Stable attainment needs three achieved windows.\n\n");
        rows.stream()
                .collect(Collectors.groupingBy(r -> str(r, "case"), TreeMap::new, Collectors.toList()))
                .forEach((name, group) -> {
                    var aggregate = summarize(group);
                    aggregate.add("measures", measures(group));
                    summary.add(name, aggregate);
                    if (group.size() > 1)
                        markdown.append("- ")
                                .append(name)
                                .append(" · ")
                                .append(num(aggregate, "valid"))
                                .append(" valid · median QPS ")
                                .append(aggregate.get("medianQps"))
                                .append(" · stable ")
                                .append(yes(aggregate, "stable"))
                                .append('\n');
                });
        var env = read(path.resolve("environment.json"));
        var spec = read(path.resolve("workload.json"));
        var projection = obj("cases", summary, "windows", rows.size());
        if (spec.has("plan")) {
            var scores = obj();
            for (var entry : summary.entrySet()) {
                var aggregate = entry.getValue().getAsJsonObject();
                if (num(aggregate, "valid") < 2)
                    continue;
                var medians = obj();
                aggregate.getAsJsonObject("measures")
                        .entrySet()
                        .forEach(e -> medians.add(e.getKey(), e.getValue().getAsJsonObject().get("median")));
                scores.add(entry.getKey(), medians);
            }
            var record = obj("event", Publication.env("GITHUB_EVENT_NAME", "local"), "eligible", false, "status",
                    "manual", "engine", Delivery.ENGINE, "workload", Workload.SHORT, "schemaVersion", 2,
                    "settingsSha256", sha(JSON.toJson(spec)), "machine", Publication.machine(env), "calibration",
                    env.get("calibration"), "sdk", env.get("sdk"), "commit", env.get("commit"), "runId",
                    Publication.env("GITHUB_RUN_ID", "local"), "experiments", obj(), "measures", scores);
            if (history != null || !Files.exists(path.resolve("run-record.json"))) {
                Data.write(path.resolve("run-record.json"), record);
                Data.write(path.resolve("comparison.json"), Publication.history(record, history));
            }
            projection.add("history", read(path.resolve("comparison.json")));
            projection.addProperty("directCeiling",
                    rows.stream()
                            .filter(r -> yes(r, "direct") && str(r, "status").equals("achieved"))
                            .mapToInt(r -> num(r, "target"))
                            .max()
                            .orElse(0));
        }

        Data.write(path.resolve("summary.json"), projection);
        Files.writeString(path.resolve("summary.md"), markdown);
        if (plot) {
            var scan = rows.stream().filter(r -> str(r, "phase").equals("scan")).toList();
            if (scan.isEmpty())
                scan = rows.stream().filter(r -> str(r, "phase").equals("confirmation")).toList();
            check(!scan.isEmpty(), "no_scale_rows");
            chart(path, "admission", "Session reservation peak", scan,
                    r -> r.getAsJsonObject("sessionBatch").get("peak"));
            chart(path, "supply", "Verified QPS", scan, r -> r.getAsJsonObject("metrics").get("verifiedQps"));
            chart(path, "efficiency", "Runtime + Hosts CPU ms / completed call", scan,
                    r -> r.getAsJsonObject("costs").get("cpuMillisPerSuccess"));
        }
    }

    private static void chart(Path path, String file, String title, List<JsonObject> rows,
            java.util.function.Function<JsonObject, JsonElement> field) throws Exception {
        double max = rows.stream()
                             .filter(r -> yes(r, "valid"))
                             .map(field)
                             .filter(v -> v != null && !v.isJsonNull())
                             .mapToDouble(JsonElement::getAsDouble)
                             .max()
                             .orElse(1);
        var svg = new StringBuilder("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"900\" height=\""
                + (rows.size() * 26 + 80)
                + "\" font-family=\"sans-serif\" font-size=\"14\"><rect width=\"100%\" height=\"100%\" fill=\"white\"/><text x=\"20\" y=\"28\" font-weight=\"bold\">"
                + title + "</text>");
        int y = 62;
        for (var row : rows) {
            String point = str(row, "point");
            check(ManualPlan.scan("full").containsKey(point), "unknown_point");
            svg.append("<text x=\"20\" y=\"")
                    .append(y)
                    .append("\">")
                    .append(point)
                    .append(" · ")
                    .append(num(row, "target"))
                    .append("/s · #")
                    .append(num(row, "repetition"))
                    .append("</text>");
            var v = field.apply(row);
            boolean valid = yes(row, "valid") && v != null && !v.isJsonNull();
            if (valid)
                svg.append("<rect x=\"185\" y=\"")
                        .append(y - 13)
                        .append("\" width=\"")
                        .append(Math.round(v.getAsDouble() / Math.max(.001, max) * 580))
                        .append("\" height=\"16\" fill=\"#087c78\"/>");
            svg.append("<text x=\"790\" y=\"")
                    .append(y)
                    .append("\">")
                    .append(valid ? round(v.getAsDouble(), 3) : "unavailable")
                    .append("</text>");
            y += 26;
        }

        Files.writeString(path.resolve(file + ".svg"), svg.append("</svg>\n"));
    }
}
