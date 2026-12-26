package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;

final class World implements AutoCloseable {
    record Supply(int seats, List<String> models, boolean local) {
        Supply(int seats, String... models) {
            this(seats, List.of(models), false);
        }
    }

    record Worker(String provider, int ordinal, List<String> models, boolean local) {}
    record Plan(Map<String, Supply> topology, JsonObject ingress, Integer candidates, JsonObject scale,
            boolean mixed, boolean diagnostics) {}
    final Plan plan;
    final Map<String, Worker> workers = new HashMap<>();
    final Map<String, Supply> topology;
    final JsonObject identity;
    final Set<String> messages = new HashSet<>();
    final Path output;
    final String marker = token().substring(0, 16);
    private final Bridge bridge;
    private final List<String> secrets = new ArrayList<>();
    private JsonObject access;
    private Path log, probes;
    private Origins origins;
    private Transport http;
    private Transport.Target admin;
    private Generator generator;
    Resources monitor;
    private int receipts, upstreamResponses, sentWithoutResponse, delivered;
    private long deliveredTokens;
    private boolean started;
    static final Pattern SESSIONS = Pattern.compile("LLM sessions \\{([^}\\n]+)}");
    static final Pattern COUNTER = Pattern.compile("(\\w+)=(\\d+)");
    static String token() { return UUID.randomUUID().toString().replace("-", ""); }

    World(Bridge bridge, Plan plan, Path output, JsonObject identity) {
        this.bridge = bridge;
        this.plan = plan;
        this.output = output;
        this.identity = identity;
        topology = plan.topology;
    }

    int size() { return topology.values().stream().mapToInt(Supply::seats).sum(); }
    void start() throws Exception {
        var configs = obj();
        secrets.add(marker);
        for (var e : topology.entrySet()) {
            var row = JSON.toJsonTree(e.getValue()).getAsJsonObject();
            String key = token() + token().substring(0, 16);
            row.addProperty("key", key);
            secrets.add(key);
            configs.add(e.getKey(), row);
        }

        origins = new Origins(configs);
        Map<String, List<Transport.Target>> targets = new HashMap<>();
        for (var e : topology.entrySet()) {
            var row = configs.getAsJsonObject(e.getKey());
            String url = str(origins.urls, e.getKey());
            row.addProperty("url", url);
            for (String model : e.getValue().models)
                targets.computeIfAbsent(model, k -> new ArrayList<>())
                        .add(new Transport.Target(url, str(row, "key")));
        }

        access = bridge.ask("start",
                obj("marker", marker, "origins", configs, "ingress", plan.ingress, "scale", plan.scale,
                        "loadPid", ProcessHandle.current().pid(), "originPid", origins.pid(),
                        "candidates", plan.candidates, "mixed", plan.mixed, "diagnostics", plan.diagnostics));
        started = true;
        var work = Path.of(str(access, "work"));
        log = work.resolve("server.log");
        probes = work.resolve("probe.log");
        http = new Transport(Path.of(str(access, "ca")), plan.mixed ? num(plan.scale, "clientIdle") : 256);
        String api = str(access, "url") + "/api/v1";
        admin = new Transport.Target(api, str(access, "admin"));
        List<Transport.Target> users = new ArrayList<>();
        for (var key : access.getAsJsonArray("users")) {
            users.add(new Transport.Target(api + "/llm", key.getAsString()));
            secrets.add(key.getAsString());
        }

        for (String k : List.of("admin", "denied", "supplier"))
            secrets.add(str(access, k));
        check(users.size() == (plan.mixed ? 2 : 1), "user_count");
        check(users.stream().map(Transport.Target::key).distinct().count() == users.size()
                        && users.stream().allMatch(u -> u.key().startsWith("xllm_")),
                "personal_credentials");
        http.denied(new Transport.Target(api + "/llm", "invalid-" + token()), 401);
        for (String k : List.of("denied", "supplier"))
            http.denied(new Transport.Target(api + "/llm", str(access, k)), 403);
        generator = new Generator(http, users, targets);
        identity.addProperty("seats", size());
        identity.add("topology", JSON.toJsonTree(topology));
        for (String k : List.of("startup", "startupSeconds", "gateway"))
            identity.add(k, access.get(k));
        if (plan.mixed)
            verifyLaunch();
        qualified();
        if (plan.mixed)
            eligible("eligibleAtStart");
        check(origins.collect(now() + 10).isEmpty(), "startup_inference");
    }

    private void verifyLaunch() throws IOException {
        var pids = access.getAsJsonObject("pids");
        var arguments =
                Arrays.asList(Files.readString(Path.of("/proc/" + num(pids, "runtime") + "/cmdline")).split("\0"));
        verifyArguments(arguments, plan);
        try (var lines = Files.lines(log)) {
            int cpus = availableCpus(lines.limit(64).toList());
            check(cpus == num(plan.scale, "runtimeCpus"), "processor_count");
            identity.addProperty("runtimeCpus", cpus);
        }
        identity.add("runtime", access.get("runtime"));
        identity.addProperty("clientIdle", http.idleConnections);
        identity.add("compileScale", plan.scale.get("compileScale"));
        identity.addProperty("outputBytes", num(plan.scale, "outputBytes"));
        identity.addProperty("assignmentBatch", num(SPEC, "assignmentBatch"));
    }

    static int availableCpus(List<String> startup) {
        var pattern = Pattern.compile("\\[gc,init] CPUs: \\d+ total, (\\d+) available$");
        for (var line : startup) {
            var m = pattern.matcher(line);
            if (m.find()) return Integer.parseInt(m.group(1));
        }
        throw new Failure("missing_processor_count");
    }

    static void verifyArguments(List<String> arguments, Plan plan) {
        var scale = plan.scale();
        var compiler = scale.has("compileScale")
                ? List.of("-XX:CompileThresholdScaling=" + str(scale, "compileScale"))
                : List.of();
        check(arguments.stream()
                        .filter(v -> v.startsWith("-XX:CompileThresholdScaling=")
                                || v.startsWith("-XX:TieredStopAtLevel=") || v.equals("-XX:-TieredCompilation"))
                        .toList().equals(compiler),
                "compiler_scale");
        for (var e :
                Map.of("-XX:ActiveProcessorCount=", str(scale, "runtimeCpus"), "-Xmx", "2g",
                           "--server.tomcat.threads.max=", str(scale, "tomcat"),
                           "--xa.mass.scenarios.llm.usage-enabled=", "true",
                           "--xa.mass.scenarios.llm.max-queued-output-bytes=", str(scale, "outputBytes"),
                           "--xa.mass.kernel-pacer.assignment-batch-limit=", "" + num(SPEC, "assignmentBatch"),
                           "--xa.mass.scenarios.llm.max-active-sessions=", str(scale, "sessions"),
                           "--xa.mass.scenarios.llm.candidate-count=", "" + plan.candidates,
                           "--spring.threads.virtual.enabled=", "true")
                        .entrySet())
            check(arguments.stream()
                            .filter(v -> v.startsWith(e.getKey()))
                            .toList()
                            .equals(List.of(e.getKey() + e.getValue())),
                    "runtime_limits");
    }

    private JsonObject observe(String path, Object body) throws IOException {
        var req =
                Transport.request(admin, "/runtime-view/" + path)
                        .post(Transport.body(JSON.toJson(body).getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                        .build();
        try (var response = http.client.newCall(req).execute()) {
            check(response.code() == 200, "management_status");
            return parse(response.body().string());
        }
    }

    int matches(String path, List<String> ids, String expected) throws IOException {
        int count = 0;
        for (int i = 0; i < ids.size(); i += 100) {
            var batch = ids.subList(i, Math.min(i + 100, ids.size()));
            var values = observe(path, batch).getAsJsonObject("statesByWorkerId");
            check(batch.containsAll(values.keySet()), "unexpected_worker");
            for (var id : batch)
                if (expected.equals(str(values, id)))
                    count++;
        }

        return count;
    }

    void qualified() throws Exception {
        double deadline = now() + (plan.scale == null ? 40 : 60);
        Map<String, Worker> result = new HashMap<>();
        Set<String> slots = new HashSet<>();
        do {
            var rows = observe("worker-groups/chat-workers/workers:preview", Math.min(1000, size()))
                               .getAsJsonArray("workers");
            Set<String> page = new HashSet<>();
            for (var element : rows) {
                var row = element.getAsJsonObject();
                var props = row.getAsJsonObject("workerProperties");
                if (props == null || !props.has("llm.providerId"))
                    continue;
                String name = str(props, "llm.providerId"), id = str(row, "workerId");
                int ordinal = num(props, "llm.replica");
                var supply = topology.get(name);
                check(supply != null && ordinal >= 1 && ordinal <= supply.seats && !id.isBlank() && page.add(id)
                                && str(props, "llm.hostKey")
                                           .equals(supply.local ? "runtime-main" : "capacity-" + name)
                                && str(row, "endpointManagerId")
                                           .equals(supply.local ? "system-builtin" : "runtime-websocket")
                                && JSON.toJsonTree(supply.models)
                                           .equals(JsonParser.parseString(str(props, "chat.models"))),
                        "worker_identity");
                if (!supply.local)
                    check(access.getAsJsonObject("workers")
                                    .getAsJsonArray(name)
                                    .get(ordinal - 1)
                                    .getAsString()
                                    .equals(id),
                            "external_worker");
                var worker = new Worker(name, ordinal, supply.models, supply.local);
                if (result.putIfAbsent(id, worker) == null)
                    check(slots.add(name + "/" + ordinal), "duplicate_slot");
                else
                    check(result.get(id).equals(worker), "worker_changed");
            }
            if (result.size() == size()) {
                var remote = result.keySet().stream().filter(k -> !result.get(k).local).toList();
                if (matches("endpoint-managers/runtime-websocket/workers:network-observe", remote, "connected")
                        == remote.size()) {
                    check(workers.isEmpty() || workers.equals(result), "roster_changed");
                    workers.putAll(result);
                    identity.addProperty("properties", workers.size());
                    return;
                }
            }
            Thread.sleep(150);
        } while (now() < deadline);
        throw new Failure("worker_coverage");
    }

    void eligible(String phase) throws Exception {
        double deadline = now() + 70;
        do {
            int total = matches("worker-groups/chat-workers/workers:scheduling-observe",
                    List.copyOf(workers.keySet()), "hot-score-overdue");
            identity.addProperty(phase, total);
            if (total == size())
                return;
            Thread.sleep(200);
        } while (now() < deadline);
        throw new Failure("workers_not_returned");
    }

    void measure() throws Exception {
        var seal = bridge.ask("unmonitor", obj());
        check(yes(seal, "monitorDisabled"), "monitor_active");
        identity.addProperty("monitorDisabled", true);
        privacy(seal.getAsJsonObject("redis"));
        var pids = access.getAsJsonObject("pids");
        pids.addProperty("load", ProcessHandle.current().pid());
        pids.addProperty("origin", origins.pid());
        int child = 0;
        for (var process : ProcessHandle.of(num(pids, "nginx")).orElseThrow().children().toList())
            pids.addProperty("nginx-child-" + child++, process.pid());
        check(!plan.mixed || child == 0, "ingress_children");
        monitor = new Resources(pids, num(access, "redisPort"), output);
    }

    void privacy(JsonObject redis) {
        check(yes(redis, "positiveControl") && yes(redis, "complete") && d(redis, "hashWrites") > 0,
                "privacy_witness");
        var hits = redis.getAsJsonObject("hitCounts");
        check(hits.keySet().containsAll(topology.keySet()) && hits.has("input") && hits.has("consumer"),
                "missing_markers");
        hits.entrySet().forEach(e -> check(e.getValue().getAsInt() == 0, "redis_disclosure"));
        identity.add("redis", redis);
    }

    private String tail(Path path, long offset) throws IOException {
        try (var reader = Files.newInputStream(path)) {
            reader.skipNBytes(offset);
            return new String(reader.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    static List<JsonObject> sessions(String log) {
        List<JsonObject> rows = new ArrayList<>();
        var matcher = SESSIONS.matcher(log);
        while (matcher.find()) {
            var fields = COUNTER.matcher(matcher.group(1));
            var row = obj();
            while (fields.find())
                row.addProperty(fields.group(1), Long.parseLong(fields.group(2)));
            rows.add(row);
        }

        return rows;
    }

    void drained() throws Exception {
        long offset = Files.size(log);
        double end = now() + 10;
        do {
            Thread.sleep(250);
            var rows = sessions(tail(log, offset));
            if (!rows.isEmpty()) {
                var last = rows.getLast();
                if (num(last, "active") == 0 && num(last, "reservedSlots") == 0) {
                    check(num(last, "queuedBytes") == 0
                                    && num(last, "maxActiveSessions") == num(plan.scale, "sessions"),
                            "session_drain");
                    identity.add("drained", last);
                    return;
                }
            }
        } while (now() < end);
        throw new Failure("drain_timeout");
    }

    interface Send {
        List<Attempt> run(double start) throws Exception;
    }

    Batch batch(double warm, double seconds, boolean direct, Send send) throws Exception {
        long pos = Files.size(log), probe = plan.candidates == null ? 0 : Files.size(probes);
        double start = now() + (plan.mixed ? 1 : .3);
        List<Attempt> attempts = send.run(start);
        var calls = origins.collect(start + warm + seconds + (plan.mixed ? warm : 0) + 90);
        if (plan.mixed)
            drained();
        String output = tail(log, pos);
        check(secrets.stream().noneMatch(output::contains), "log_disclosure");
        String ingress = plan.candidates == null ? "" : tail(probes, probe);
        Batch batch = new Batch(attempts, calls, start, warm, seconds, direct);
        batch.reconcile(this, output, ingress);
        if (plan.mixed && !direct) {
            for (var r : attempts) {
                // Nginx cannot always report upstream status after a client deadline.
                if (r.upstream != null && !r.upstream.equals("-")) upstreamResponses++;
                else if (r.wire != 0 && r.http == 0) sentWithoutResponse++;
                // The controlled origin reports one input token and one output token per delta.
                if (r.complete()) deliveredTokens += 1L + r.profile.count();
            }
            delivered += num(batch.proof, "complete");
        }
        receipts += num(batch.proof, "receipts");
        return batch;
    }

    Batch challenge(Job job, int warm, int cap, boolean direct) throws Exception {
        return batch(warm, job.seconds() - warm, direct, start -> generator.run(job, start, cap, direct, false));
    }

    Batch fixed(Job job, int cap, boolean direct, boolean interrupt) throws Exception {
        return batch(job.guard(), job.seconds() + job.recovery(), direct,
                start -> generator.run(job, start, cap, direct, interrupt));
    }

    Batch baseline(List<Generator.Load> loads, int warm, int seconds, boolean direct, boolean sdk)
            throws Exception {
        String nonce = marker + token().substring(0, 12);
        return batch(warm, seconds, direct,
                start -> generator.baseline(loads, start, start + warm + seconds, nonce, direct, sdk));
    }

    JsonObject budget() throws Exception { return bridge.ask("budget", obj()); }
    void finish() throws Exception {
        qualified();
        if (plan.mixed)
            eligible("eligibleAfterDrain");
        if (monitor != null) {
            monitor.close();
            monitor = null;
        }

        if (plan.mixed) {
            identity.addProperty("upstreamResponses", upstreamResponses);
            identity.addProperty("sentWithoutResponse", sentWithoutResponse);
            identity.addProperty("clientStops", delivered);
            identity.addProperty("clientTokens", deliveredTokens);
            identity.add("usage", bridge.ask("usage", obj()));
        }
        var seal = bridge.ask("close", obj());
        started = false;
        check(yes(seal, "cleanup"), "world_cleanup");
        privacy(seal.getAsJsonObject("redis"));
        identity.add("budget", seal.get("budget"));
        identity.addProperty("clockErrorMs", origins.uncertainty * 1000);
        check(origins.collect(now() + 10).isEmpty(), "late_origin");
        long n = 0;
        try (var lines = Files.lines(log)) {
            for (var line : (Iterable<String>) lines::iterator) {
                check(secrets.stream().noneMatch(line::contains), "shutdown_disclosure");
                if (Batch.RECEIPT.matcher(line).find())
                    n++;
            }
        }

        check(n == receipts, "late_receipts");
        identity.addProperty("verifiedReceipts", n);
        identity.addProperty("cleanup", true);
    }
    @Override
    public void close() throws Exception {
        try {
            if (monitor != null)
                monitor.close();
        } finally {
            try {
                if (started)
                    bridge.ask("close", obj());
            } finally {
                if (generator != null)
                    generator.close();
                if (http != null)
                    http.close();
                if (origins != null)
                    origins.close();
            }
        }
    }
}
