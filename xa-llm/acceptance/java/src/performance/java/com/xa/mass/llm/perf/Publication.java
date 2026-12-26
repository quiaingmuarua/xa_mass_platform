package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.io.*;
import static com.xa.mass.llm.perf.Data.*;

final class Publication {
    static final List<String> EVIDENCE =
            List.of("cases.jsonl", "timeline.jsonl", "workload.json", "environment.json", "reconciliation.json");
    static final List<String> FILES = List.of("summary.md", "summary.json", "run-record.json", "cases.jsonl",
            "timeline.jsonl", "workload.json", "environment.json", "reconciliation.json");
    static final Pattern PRIVATE = Pattern.compile(
            "(?i)xak_|authorization|bearer |\"(prompt|headers|apiKey|messages|commandLine|credential|cid|mid|sessionId|workerId|messageId|body|tool_result|secret|token)\"\\s*:");
    static JsonObject hashes(Path dir) throws IOException {
        JsonObject hashes = obj();
        for (String name : EVIDENCE)
            hashes.addProperty(name, digest(dir.resolve(name)));
        return hashes;
    }

    static boolean eligible(JsonObject record) {
        return str(record, "event").equals("schedule") && !yes(record, "smoke")
                && Set.of("passed", "miss").contains(str(record, "status"));
    }

    static boolean comparable(JsonObject old, JsonObject current) {
        if (!eligible(old) || !yes(old, "eligible") || !str(old, "engine").equals(Delivery.ENGINE))
            return false;
        for (String k : List.of(
                     "schemaVersion", "workload", "engine", "settingsSha256", "machine", "assignmentBatch", "sdk"))
            if (!Objects.equals(old.get(k), current.get(k)))
                return false;
        for (String k : List.of("workload", "calibrationJarSha256", "parallelThreads"))
            if (!Objects.equals(
                        old.getAsJsonObject("calibration").get(k), current.getAsJsonObject("calibration").get(k)))
                return false;
        return true;
    }

    static JsonObject history(JsonObject current, Path directory) throws IOException {
        var matches = new ArrayList<JsonObject>();
        boolean missing = directory != null
                && (!Files.isDirectory(directory) || Files.exists(directory.resolve("unavailable")));
        if (directory != null && Files.isDirectory(directory))
            try (var paths = Files.list(directory)) {
                for (var path : paths.sorted(Comparator.reverseOrder())
                                        .filter(f -> f.toString().endsWith(".json"))
                                        .toList()) {
                    try {
                        var old = read(path);
                        if (comparable(old, current) && !str(old, "runId").equals(str(current, "runId"))
                                && str(old, "runId").matches("[0-9]+")
                                && old.get("measures") instanceof JsonObject)
                            matches.add(old);
                    } catch (RuntimeException | IOException e) {
                        missing = true;
                    }
                }
            }
        if (matches.size() > 7)
            matches.subList(7, matches.size()).clear();
        var byCase = obj();
        var metrics = current.getAsJsonObject("measures");
        for (String name : metrics.keySet()) {
            if (str(current.getAsJsonObject("experiments"), name.startsWith("short") ? "short" : "tasks")
                            .equals("invalid"))
                continue;
            var prior = matches.stream()
                                .filter(o -> o.getAsJsonObject("measures").get(name) instanceof JsonObject)
                                .limit(7)
                                .toList();
            var changes = obj();
            for (var field : metrics.getAsJsonObject(name).entrySet()) {
                if (!field.getValue().isJsonPrimitive())
                    continue;
                var data =
                        prior.stream()
                                .map(o -> o.getAsJsonObject("measures").getAsJsonObject(name).get(field.getKey()))
                                .filter(x -> x != null && x.isJsonPrimitive() && x.getAsJsonPrimitive().isNumber())
                                .mapToDouble(JsonElement::getAsDouble)
                                .sorted()
                                .toArray();
                if (data.length > 0)
                    changes.addProperty(field.getKey(),
                            field.getValue().getAsDouble()
                                    - (data[(data.length - 1) / 2] + data[data.length / 2]) / 2);
            }
            byCase.add(name, obj("runIds", prior.stream().map(r -> str(r, "runId")).toList(), "changes", changes));
        }

        return obj("available", matches.size(), "incomplete", missing, "byCase", byCase);
    }

    static JsonObject machine(JsonObject env) {
        var m = obj();
        for (String k : List.of("cpu", "arch", "affinity", "limits", "nofile", "java", "image"))
            m.add(k, env.get(k));
        return m;
    }

    static String env(String name, String fallback) { return System.getenv().getOrDefault(name, fallback); }
    static JsonObject record(Path dir, JsonObject spec, List<JsonObject> rows) throws Exception {
        var env = read(dir.resolve("environment.json"));
        var smoke = yes(spec, "smoke");
        check(Delivery.spec(smoke, yes(spec, "interrupt")).equals(spec), "workload_mismatch");
        check(Delivery.ENGINE.equals(str(env, "engine")) && str(env, "cliSha256").matches("[0-9a-f]{64}")
                        && str(env, "commit").matches("[0-9a-f]{40}") && env.get("releases") instanceof JsonObject,
                "build_identity");
        var proof = read(dir.resolve("reconciliation.json"));
        Gate.verifyWorlds(proof, rows, spec);
        var costs = obj();
        for (var item : proof.getAsJsonArray("worlds")) {
            var world = item.getAsJsonObject();
            check(world.getAsJsonObject("budget").get("allowedCPUs").equals(env.get("affinity")), "cpu_affinity");
            costs.add(str(world, "name"), world.get("usage"));
        }
        var decision = Gate.verdict(rows, smoke);
        if (yes(spec, "interrupt"))
            check(Gate.value(rows.getFirst().getAsJsonObject("outcomes"), "interrupted") == 1
                            && str(decision, "branch").equals("down") && num(rows.get(1), "successful") == 10,
                    "fault_control");
        var record = obj("schemaVersion", 2, "workload", Delivery.VERSION, "engine", Delivery.ENGINE, "commit",
                env.get("commit"), "seats", smoke ? 4 : 400, "smoke", smoke, "settingsSha256",
                sha(JSON.toJson(spec)), "machine", machine(env), "inputs", env.get("releases"), "sdk",
                env.get("sdk"), "cliSha256", env.get("cliSha256"), "assignmentBatch", 200, "calibration",
                env.get("calibration"), "evidence", hashes(dir), "usage", costs,
                "budget", spec.getAsJsonObject("tasks").get("budget"));
        decision.entrySet().forEach(e -> record.add(e.getKey(), e.getValue()));
        return record;
    }

    static void publish(Performance perf, JsonObject spec, List<JsonObject> worlds, List<JsonObject> rows)
            throws Exception {
        Path dir = perf.out;
        write(dir.resolve("reconciliation.json"), obj("cleanup", true, "privacy", true, "worlds", worlds));
        var record = record(dir, spec, rows);
        record.addProperty("runId", env("GITHUB_RUN_ID", "local"));
        record.addProperty("attempt", env("GITHUB_RUN_ATTEMPT", "1"));
        record.addProperty("event", env("GITHUB_EVENT_NAME", "local"));
        record.addProperty("eligible", eligible(record));
        write(dir.resolve("run-record.json"), record);
        var summary = record.deepCopy();
        summary.addProperty("windows", rows.size());
        summary.add("history",
                history(record,
                        perf.options.containsKey("--history") ? Path.of(perf.options.get("--history")) : null));
        write(dir.resolve("summary.json"), summary);
        Files.writeString(dir.resolve("summary.md"), markdown(summary, rows));
        System.err.println("Delivery evidence " + str(record, "status") + " " + record.get("issues") + " "
                + record.get("missed"));
    }

    static String cell(JsonElement value) {
        return value == null || value.isJsonNull() ? "—" : String.format(Locale.ROOT, "%.3f", value.getAsDouble());
    }

    static String markdown(JsonObject summary, List<JsonObject> rows) {
        int seats = num(summary, "seats");
        var s = new StringBuilder("# " + (yes(summary, "smoke") ? "Smoke only" : "XA LLM mixed delivery") + " · "
                + str(summary, "status") + "\n\n");
        var profile = Delivery.budgetConfig(str(summary, "budget"));
        s.append("Runtime ").append(num(profile, "runtimeCpus"))
                .append(yes(profile, "shared") ? " CPU quota on shared CPUs" : " dedicated CPUs")
                .append(" / 4 GiB · compile threshold scale ").append(profile.get("compileScale"))
                .append(" · ").append(num(profile, "sessions")).append(" sessions · ")
                .append(num(profile, "outputBytes") / 1024).append(" KiB shared output · ")
                .append(num(profile, "clientIdle")).append(" idle client connections · ")
                .append(seats)
                .append(" seats · assignment batch 200 · ")
                .append(str(summary, "engine"))
                .append("\n\n");
        var experiments = summary.getAsJsonObject("experiments");
        s.append("**Whole tasks ")
                .append(str(experiments, "tasks"))
                .append("** · **Short Stream ")
                .append(str(experiments, "short"))
                .append("**\n\n");
        if (str(summary, "status").equals("invalid"))
            s.append("Invalid measurements are diagnostic only. They cannot establish a capacity ceiling.\n\n");
        if (yes(summary, "smoke"))
            s.append("Smoke runs cannot pass the scheduled capacity gate.\n\n");
        s.append(
                "| Window | Tasks on time / planned | Stops/s | Effective seats | Useful % | Extra first p99 ms | Affinity reuse | Platform cores | Peak MiB | CPU ms/task | Redis ops/task | CPU ms/useful s | Redis ops/useful s | Issues and misses |\n");
        s.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|\n");
        for (var row : rows) {
            var res = row.getAsJsonObject("resources");
            var aff = row.getAsJsonObject("affinity");
            s.append("| ")
                    .append(str(row, "case"))
                    .append(" | ")
                    .append(num(row, "successful"))
                    .append(" / ")
                    .append(num(row, "planned"));
            s.append(String.format(Locale.ROOT, " | %.2f | %.2f | %.2f | ",
                    d(row, "completeInside") / d(row, "seconds"), d(row, "effective"),
                    d(row, "effective") * 100 / seats));
            s.append(cell(row.getAsJsonObject("timing").getAsJsonObject("additionalFirstMs").get("p99")))
                    .append(" | ")
                    .append(Gate.value(aff, "reused"))
                    .append(" / ")
                    .append(num(aff, "observed"))
                    .append(" | ")
                    .append(cell(res.get("platformCores")))
                    .append(" | ")
                    .append(cell(res.get("simultaneousPeakMiB")));
            for (String unit : List.of("perTask", "perEffectiveSecond")) {
                var cost = res.get(unit) instanceof JsonObject o ? o : obj();
                s.append(" | ")
                        .append(cell(cost.get("cpuMs")))
                        .append(" | ")
                        .append(cell(cost.get("redisCommands")));
            }
            s.append(" | ").append(row.get("issues")).append(' ').append(row.get("failures")).append(" |\n");
        }

        s.append(
                "\nA failed task contributes no useful time. Platform costs include failed work. Client and simulated origin costs are separate.\n\n");
        s.append("## Capacity and recovery\n\n");
        for (var r : rows) {
            s.append("- ")
                    .append(str(r, "case"))
                    .append(" delivered ")
                    .append(num(r, "completeInside"))
                    .append(" stops, including ")
                    .append(num(r, "carryIn"))
                    .append(" carried in. ")
                    .append(num(r, "completedAfter"))
                    .append(" successful arrivals finished later. ")
                    .append(num(r, "workerCount"))
                    .append(" Workers were observed. ")
                    .append("Outcomes ")
                    .append(r.get("outcomes"))
                    .append(".\n");
        }

        s.append("\n## Measured cost of the clients and simulated models\n\n");
        s.append(
                "| Window | Load CPU cores | Origin CPU cores | Header send p99 ms | With new TLS | "
                        + "Header p99 with new TLS (ms) | Origin lag p99 ms | HTTP errors without upstream status |\n"
                        + "|---|---:|---:|---:|---:|---:|---:|---|\n");
        for (var row : rows) {
            var roles = row.getAsJsonObject("resources").getAsJsonObject("roles");
            var t = row.getAsJsonObject("timing");
            var tls = t.getAsJsonObject("freshTlsSenderLagMs");
            s.append("| ")
                    .append(str(row, "case"))
                    .append(" | ")
                    .append(cell(roles.getAsJsonObject("load").get("cpuCores")))
                    .append(" | ")
                    .append(cell(roles.getAsJsonObject("origin").get("cpuCores")))
                    .append(" | ")
                    .append(cell(t.getAsJsonObject("senderLagMs").get("p99")))
                    .append(" | ")
                    .append(num(tls, "n"))
                    .append(" | ")
                    .append(cell(tls.get("p99")))
                    .append(" | ")
                    .append(cell(t.getAsJsonObject("originLagMs").get("p99")))
                    .append(" | ")
                    .append(row.get("withoutUpstreamStatus"))
                    .append(" |\n");
        }

        s.append("\nShort Stream completed ")
                .append(num(rows.getLast(), "inside90"))
                .append(" requests planned and finished in the same interval.\n");
        var guards = rows.getLast().getAsJsonObject("integrity").getAsJsonObject("guards");
        s.append("\nShort guard outcomes before scoring ").append(guards.get("before"))
                .append(" and after scoring ").append(guards.get("after")).append(".\n");
        s.append("\n## Persistent usage\n\n")
                .append("Whole deployments including prechecks, guards and idle time. ")
                .append("Usage threads are part of Runtime CPU. PostgreSQL estimates cover live processes at drain.\n\n")
                .append("| Deployment | Seconds | Calls | Completed | Successful tokens | Writer CPU s | ")
                .append("Rollup CPU s | PostgreSQL CPU s | WAL MiB |\n")
                .append("|---|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (var item : summary.getAsJsonObject("usage").entrySet()) {
            var u = item.getValue().getAsJsonObject();
            var cpu = u.getAsJsonObject("threadCpuSeconds");
            s.append("| ").append(item.getKey()).append(" | ").append(cell(u.get("observationSeconds")))
                    .append(" | ").append(u.get("calls")).append(" | ").append(u.get("completed"))
                    .append(" | ").append(u.get("successfulTokens")).append(" | ").append(cell(cpu.get("writer")))
                    .append(" | ").append(cell(cpu.get("rollup"))).append(" | ").append(cell(u.get("postgresCpuSeconds")))
                    .append(String.format(Locale.ROOT, " | %.2f |%n", d(u, "walBytes") / (1 << 20)));
        }
        s.append("\nComparable scheduled records available ")
                .append(num(summary.getAsJsonObject("history"), "available"))
                .append(".\n");
        return s.toString();
    }

    static void timeline(List<JsonObject> rows, List<JsonObject> points) {
        var windows = new HashMap<String, JsonObject>();
        var seen = new HashSet<String>();
        var sums = new HashMap<String, Map<String, Double>>();
        int expected = 0;
        for (var r : rows) {
            String name = str(r, "case");
            check(windows.put(name, r) == null, "duplicate_window");
            expected += num(r, "seconds");
        }

        for (var point : points) {
            String name = str(point, "case");
            int second = num(point, "second");
            check(windows.containsKey(name) && num(point, "rep") == 1 && second >= 1
                            && second <= num(windows.get(name), "seconds") && seen.add(name + "/" + second),
                    "timeline_point");
            var totals = sums.computeIfAbsent(name, k -> new TreeMap<>());
            point.getAsJsonObject("counts").entrySet().forEach(
                    e -> totals.merge(e.getKey(), e.getValue().getAsDouble(), Double::sum));
        }

        check(seen.size() == expected, "missing_seconds");
        var keys = Map.of("planned", "planned", "completed", "completeInside", "successfulCohort", "successful",
                "usefulSeconds", "usefulSeconds", "busySeconds", "busySeconds");
        windows.forEach((name, row)
                                -> keys.forEach((key, field)
                                                        -> check(Math.abs(sums.get(name).getOrDefault(key, 0.)
                                                                         - d(row, field))
                                                                        <= 1e-6,
                                                                "timeline_total")));
    }

    static JsonObject verify(Path dir) throws Exception {
        for (String name : FILES) {
            Path file = dir.resolve(name);
            check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) > 0, "missing_file");
            try (var stream = Files.lines(file)) {
                check(stream.noneMatch(s -> PRIVATE.matcher(s).find()), "private_data");
            }
        }

        var rows = lines(dir.resolve("cases.jsonl"));
        timeline(rows, lines(dir.resolve("timeline.jsonl")));
        var actual = read(dir.resolve("run-record.json"));
        var expected = record(dir, read(dir.resolve("workload.json")), rows);
        for (var k : List.of("runId", "attempt", "event"))
            expected.add(k, actual.get(k));
        expected.addProperty("eligible", eligible(expected));
        check(actual.equals(expected) && str(actual, "commit").equals(env("GITHUB_SHA", str(actual, "commit")))
                        && str(actual, "runId").equals(env("GITHUB_RUN_ID", str(actual, "runId")))
                        && str(actual, "attempt").equals(env("GITHUB_RUN_ATTEMPT", str(actual, "attempt")))
                        && str(actual, "event").equals(env("GITHUB_EVENT_NAME", str(actual, "event"))),
                "run_identity");
        var summary = read(dir.resolve("summary.json"));
        expected.addProperty("windows", rows.size());
        expected.add("history", summary.get("history"));
        check(summary.equals(expected)
                        && Files.readString(dir.resolve("summary.md")).equals(markdown(summary, rows)),
                "summary_mismatch");
        return actual;
    }

    static JsonObject failureRecord() {
        return obj("schemaVersion", 2, "status", "failed", "eligible", false, "commit",
                env("GITHUB_SHA", "unknown"), "runId", env("GITHUB_RUN_ID", "local"), "attempt",
                env("GITHUB_RUN_ATTEMPT", "1"), "event", env("GITHUB_EVENT_NAME", "local"));
    }

    private static JsonObject numbers(JsonObject source, String... names) {
        var out = obj();
        for (String name : names)
            if (source.get(name) instanceof JsonPrimitive value && value.isNumber()
                    && Double.isFinite(value.getAsDouble()))
                out.add(name, value);
        return out;
    }

    // Rebuild a bounded summary on both sides of the private directory. Never pass through free text.
    static JsonObject diagnostics(JsonObject progress) {
        var run = failureRecord();
        String experiment = str(progress, "experiment"), phase = str(progress, "phase");
        String reason = str(progress, "reason");
        check(run.equals(progress.get("run")) && Set.of("tasks", "short").contains(experiment)
                        && Set.of("setup", "precheck", "calibration", "warmup", "main", "up", "down", "overload",
                                "short", "cleanup", "publication").contains(phase),
                "invalid_progress");
        if (!Set.of("incomplete", "wrong_request_id", "wrong_due", "wrong_session", "missing_position",
                    "duplicate_task", "unplanned_position", "continuation").contains(reason))
            reason = "measurement_failed";
        var batch = numbers(progress.getAsJsonObject("batch"), "position", "step", "dueDeltaNs", "offered",
                "taskCount", "withMessage", "provider", "receipts", "complete");
        var windows = new JsonArray();
        for (var element : progress.getAsJsonArray("windows")) {
            var row = element.getAsJsonObject();
            String name = str(row, "case");
            check(windows.size() < 7 && Set.of("main", "up", "down", "overload", "recovery", "short-1",
                    "short-2", "short-3").contains(name), "invalid_progress");
            var result = numbers(row, "planned", "successful", "completeInside", "effective", "additionalFirstP99");
            result.addProperty("case", name);
            windows.add(result);
        }
        var out = obj("run", run, "experiment", experiment, "phase", phase, "reason", reason, "batch", batch,
                "windows", windows);
        if (progress.has("calibration")) {
            var direct = progress.getAsJsonObject("calibration");
            var calibration = numbers(direct, "rate", "offered", "complete");
            for (String name : List.of("senderMs", "lagMs"))
                calibration.add(name, numbers(direct.getAsJsonObject(name), "p99"));
            out.add("calibration", calibration);
        }
        return out;
    }

    private static void stageDiagnostics(Path input, JsonObject summary) {
        var path = input.resolve("progress.json");
        try {
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= 16384) {
                var data = diagnostics(read(path));
                data.remove("run");
                summary.add("diagnostics", data);
            }
        } catch (IOException | RuntimeException ignored) {
            System.err.println("Discarded invalid diagnostic snapshot");
        }
    }

    static void stage(Path input, Path dest) throws Exception {
        Files.createDirectory(dest);
        try {
            check(env("STATUS", "success").equals("success"), "incomplete_job");
            verify(input);
            for (var name : FILES)
                Files.copy(input.resolve(name), dest.resolve(name));
        } catch (Exception e) {
            for (String name : FILES)
                Files.deleteIfExists(dest.resolve(name));
            var failure = failureRecord();
            write(dest.resolve("run-record.json"), failure);
            stageDiagnostics(input, failure);
            write(dest.resolve("summary.json"), failure);
            String message = "Incomplete or unverified experiment. Check the failed job step.\n";
            if (failure.has("diagnostics")) {
                var data = failure.getAsJsonObject("diagnostics");
                message += "\n**" + str(data, "experiment") + " / " + str(data, "phase") + "** · `"
                        + str(data, "reason") + "`\n\nDiagnostic only, excluded from scoring and history.\n";
                if (data.has("calibration"))
                    message += "\n- Calibration `" + data.get("calibration") + "`\n";
                if (!data.getAsJsonObject("batch").isEmpty())
                    message += "\n- Current batch `" + data.get("batch") + "`\n";
                for (var window : data.getAsJsonArray("windows"))
                    message += "\n- Completed window `" + window + "`\n";
            }
            Files.writeString(dest.resolve("summary.md"), message);
            throw e;
        }
    }

    static void gate(Path dir) throws Exception {
        var result = verify(dir);
        check(!yes(result, "smoke") && str(result, "status").equals("passed"), "delivery_gate");
    }
}
