package com.xa.mass.distribution.canary;

import com.xa.mass.client.Identity;
import com.xa.mass.client.Rpc;
import com.xa.mass.client.RuntimeApiException;
import com.xa.mass.client.RuntimeClient;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.xa.mass.distribution.canary.CanaryData.*;

/** Calls an already provisioned staging deployment with separate observation and task credentials. */
public final class StagingCanary {
    static final String GROUP = "staging-java-workers";
    static final String PERSISTENT_GROUP = "persistent-workers";
    private static final DateTimeFormatter TAG = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmm'Z'").withZone(ZoneOffset.UTC);
    private final long started = System.nanoTime();
    final Map<String,Object> report = new LinkedHashMap<>();
    final Map<String,Object> checks = new LinkedHashMap<>();

    StagingCanary() {
        report.put("passed", false);
        report.put("mode", "hourly");
        report.put("checks", checks);
        report.put("lastCompletedPhase", "none");
        phase("configuration");
    }

    public static void main(String[] args) throws Exception {
        var canary = new StagingCanary();
        Path output = Path.of("distribution/server/build/staging-canary");
        try {
            var options = Options.arguments(args);
            output = Path.of(options.getOrDefault("output", output.toString()));
            var configPath = Path.of(options.getOrDefault("config", "distribution/server/staging-canary.properties"));
            var config = Config.read(configPath);
            canary.report.put("configSha256", HexFormat.of().formatHex(digest("SHA-256").digest(Files.readAllBytes(configPath))));
            var source = StagingCanary.class.getProtectionDomain().getCodeSource();
            var callerPath = Path.of(source.getLocation().toURI());
            if (Files.isRegularFile(callerPath)) {
                canary.report.put("callerJarSha256", HexFormat.of().formatHex(digest("SHA-256").digest(Files.readAllBytes(callerPath))));
            }
            canary.report.put("callerCommit", System.getenv("GITHUB_SHA"));
            canary.report.put("deploymentRelease", System.getenv("INSTALLED_RELEASE_TAG"));
            canary.report.put("deploymentCommit", System.getenv("INSTALLED_RELEASE_COMMIT"));
            String url = System.getenv("RUNTIME_API_URL");
            String taskId = System.getenv("STAGING_CANARY_RPC_TASK_ID");
            require(url != null && taskId != null && !taskId.isBlank(), "Runtime URL and pre-provisioned RPC task ID are required");
            String roster = System.getenv("STAGING_CANARY_COHORTS");
            require(roster != null && !roster.isBlank(), "Missing reviewed staging Worker cohorts");
            var cohorts = object(JSON.fromJson(roster, Map.class));
            canary.report.put("cohortsSha256", sha256(roster));
            try (var client = new RuntimeClient(URI.create(url), System.getenv("STAGING_CANARY_ACCESS_KEY"));
                 var observer = new RuntimeClient(URI.create(url), System.getenv("STAGING_CANARY_OBSERVER_KEY"))) {
                canary.report.put("runtimeUrl", url);
                canary.run(client, observer, cohorts, taskId, config, Options.from(options), Instant.now());
            }
        } catch (Exception failure) {
            canary.fail(failure);
        }
        canary.report.put("elapsedSeconds", seconds(canary.started));
        Files.createDirectories(output);
        String json = JSON.toJson(canary.report);
        Files.writeString(output.resolve("summary.json"), json + "\n");
        Files.writeString(output.resolve("summary.md"), canary.markdown(json));
        System.out.println(json);
        if (!Boolean.TRUE.equals(canary.report.get("passed"))) System.exit(1);
    }

    record Config(String rpcProject, String rpcOwner, String rpcGroup, String rpcPool, String rpcEvent,
                  String rpcSelector, String registrationHashDomain) {
        Config {
            require(rpcProject != null && !rpcProject.isBlank() && !"default".equals(rpcProject),
                    "RPC channel requires an explicit non-default Project");
            require(Set.of("app-checks/v1", "batch-checks/v1").contains(registrationHashDomain),
                    "Unknown Worker registration domain");
            require(GROUP.equals(rpcGroup) && RegistrationCanary.POOL.equals(rpcPool)
                    && RegistrationCanary.EVENT.equals(rpcEvent) && RegistrationCanary.SELECTOR.equals(rpcSelector),
                    "TargetPool RPC requires staging-java-workers, staging-batch-target, registration event and target selector");
        }
        static Config read(Path path) throws Exception {
            var values = new Properties();
            try (var input = Files.newBufferedReader(path)) { values.load(input); }
            for (String key : List.of("rpcProject","rpcOwner","rpcGroup","rpcPool","rpcEvent","rpcSelector","registrationHashDomain"))
                require(!values.getProperty(key, "").isBlank(), "Missing deployment expectation " + key);
            return new Config(values.getProperty("rpcProject"), values.getProperty("rpcOwner"),
                    values.getProperty("rpcGroup"), values.getProperty("rpcPool"),
                    values.getProperty("rpcEvent"), values.getProperty("rpcSelector"),
                    values.getProperty("registrationHashDomain"));
        }
    }

    record Options(int seeds, int rpcItems, int rpcRounds, int minPersistent, int minStaging) {
        static Map<String,String> arguments(String[] args) {
            var result = new LinkedHashMap<String,String>();
            var keys = Set.of("config","output","batch-checks-seeds","rpc-items","rpc-rounds","min-persistent-hot","min-staging-java-hot");
            for (int i = 0; i < args.length; i += 2) {
                require(i + 1 < args.length && args[i].startsWith("--") && keys.contains(args[i].substring(2)),
                        "Invalid Canary option");
                require(result.putIfAbsent(args[i].substring(2), args[i + 1]) == null, "Duplicate Canary option");
            }
            return result;
        }
        static Options from(Map<String,String> options) {
            return new Options(bounded(options,"batch-checks-seeds",1000,1,10000),
                    bounded(options,"rpc-items",100,1,100), bounded(options,"rpc-rounds",3,1,20),
                    bounded(options,"min-persistent-hot",950,0,1000), bounded(options,"min-staging-java-hot",190,0,1000));
        }
        private static int bounded(Map<String,String> opts,String key,int fallback,int min,int max) {
            int value = Integer.parseInt(opts.getOrDefault(key, Integer.toString(fallback)));
            require(value >= min && value <= max, "Invalid range for " + key);
            return value;
        }
    }

    void run(RuntimeClient client, RuntimeClient observer, Map<?,?> cohorts,
             String rpcId, Config config, Options opts, Instant now) throws Exception {
        String tag = TAG.format(now);
        report.put("runTag", tag);
        phase("identity");
        Identity me = client.me();
        report.put("caller", Map.of("userId", me.userId(), "role", me.roleId(), "projectIds", me.projectIds(),
                "taskScope", me.taskScope(), "projectScope", me.projectScope()));
        require(me.permissions().containsAll(List.of("platform.use", "batch-checks.tasks"))
                        && !me.permissions().contains("platform.manage") && !me.permissions().contains("runtime.view")
                        && me.userId().equals(config.rpcOwner())
                        && me.taskScope().equals("own") && me.projectScope().equals("assigned")
                        && me.projectIds().containsAll(List.of(config.rpcProject(), "batch-checks")),
                "Expected the configured operator, own/assigned scopes and both project grants");
        Identity reader = observer.me();
        require(!me.userId().equals(reader.userId()) && !reader.workerProvider()
                        && reader.projectIds().isEmpty() && reader.workerGroupIds().isEmpty()
                        && reader.taskScope().equals("own") && reader.projectScope().equals("assigned")
                        && Set.copyOf(reader.permissions()).equals(Set.of("runtime.view", "console.view")),
                "Expected a separate read-only fleet observer without grants");
        report.put("observerUserId", reader.userId());
        complete();

        phase("fleet");
        var fleet = new LinkedHashMap<String,Object>();
        checks.put("fleet", fleet);
        fleet.put("passed", false);
        fleet.put("minPersistentHot", opts.minPersistent());
        fleet.put("minStagingJavaHot", opts.minStaging());
        if (opts.minPersistent() > 0) {
            Fleet persistent = observe(observer, PERSISTENT_GROUP, Map.of());
            fleet.put(PERSISTENT_GROUP, persistent.counts());
            require(persistent.hot().size() >= opts.minPersistent(), "persistent-workers activeHot below configured minimum");
        }
        Fleet staging = observe(observer, GROUP, cohorts);
        fleet.put("targetEvidence", "reviewed-cohorts-live-identities");
        fleet.put(GROUP, staging.counts());
        require(staging.hot().size() >= opts.minStaging(), "staging-java-workers connected and activeHot below configured minimum");
        var batchTarget = RegistrationCanary.hourlyTarget(now);
        var rpcTarget = batchTarget.opposite();
        var batchCohort = RegistrationCanary.cohort(staging, batchTarget);
        var rpcCohort = RegistrationCanary.cohort(staging, rpcTarget);
        fleet.put("passed", true);
        complete();

        phase("rpc-channel");
        var rpc = new LinkedHashMap<String,Object>();
        rpc.put("passed", false);
        rpc.put("taskId", rpcId);
        rpc.put("projectId", config.rpcProject());
        rpc.put("pool", config.rpcPool());
        checks.put("rpc", rpc);
        verifyChannel(client.operations().projectTask(config.rpcProject(), rpcId), rpcId, config);
        rpc.put("ownerUserId", config.rpcOwner());
        rpc.put("workerGroupId", config.rpcGroup());
        rpc.put("target", Map.of("country", rpcTarget.country(), "networkType", rpcTarget.network()));
        rpc.put("eligibleWorkers", rpcCohort.allowed().size());
        rpc.put("ineligibleWorkers", rpcCohort.decoys().size());
        rpc.put("registrationHashDomain", config.registrationHashDomain());
        complete();
        var latencies = new ArrayList<Double>();
        var rpcExecutors = new HashSet<String>();
        rpc.put("roundLatenciesMillis", latencies);
        long rpcStart = System.nanoTime();
        for (int round = 1; round <= opts.rpcRounds(); round++) {
            phase("rpc-round-" + round);
            var items = new ArrayList<Rpc.Item>();
            var seeds = new LinkedHashMap<String,String>();
            String roundSalt = HexFormat.of().formatHex(framedHash("staging-canary/rpc/v1/salt", tag, Integer.toString(round)));
            List<String> numbers = RegistrationCanary.seeds("rpc-" + tag + "-" + round, opts.rpcItems());
            for (int i = 0; i < opts.rpcItems(); i++) {
                String id = "canary-" + tag + "-" + round + "-" + i + "-" + UUID.randomUUID();
                String number = numbers.get(i);
                seeds.put(id, number);
                items.add(new Rpc.Item(id, config.rpcEvent(),
                        RegistrationCanary.registrationPayload(number, roundSalt),
                        Map.of("executorName", config.rpcSelector(), "input", rpcTarget.filter())));
            }
            rpc.put("messageIds", List.copyOf(seeds.keySet()));
            long roundStart = System.nanoTime();
            var results = client.rpc().call(rpcId, items, Duration.ofSeconds(30), Duration.ofSeconds(45));
            latencies.add((System.nanoTime() - roundStart) / 1_000_000.0);
            if (results.values().stream().anyMatch(result -> "not_observed".equals(result.status()))) {
                report.put("outcomeUnconfirmed", true);
            }
            for (var seed : seeds.entrySet()) {
                rpcExecutors.add(verifyRpc(results.get(seed.getKey()), seed.getValue(),
                        rpcCohort.allowed(), roundSalt, config.registrationHashDomain()));
            }
            rpc.remove("messageIds");
            rpc.put("verified", round * opts.rpcItems());
            rpc.put("actualExecutors", rpcExecutors.size());
            complete();
        }
        rpc.put("rounds", opts.rpcRounds());
        rpc.put("itemsPerRound", opts.rpcItems());
        rpc.put("items", opts.rpcItems() * opts.rpcRounds());
        rpc.put("latencyMillis", (System.nanoTime() - rpcStart) / 1_000_000.0);
        rpc.put("maxRoundLatencyMillis", latencies.stream().mapToDouble(Double::doubleValue).max().orElseThrow());
        rpc.put("passed", true);
        new RegistrationCanary(client, this).run(config, opts.seeds(), batchTarget, batchCohort);
        report.put("passed", true);
    }

    static void verifyChannel(Map<String,Object> detail, String id, Config config) {
        var task = object(detail.get("task"));
        var meta = object(task.get("metadata"));
        require(id.equals(detail.get("taskId")) && id.equals(task.get("taskId"))
                && config.rpcProject().equals(task.get("projectId")) && config.rpcOwner().equals(meta.get("userId"))
                && config.rpcGroup().equals(task.get("workerGroupId")) && "raw".equals(meta.get("server.inputOwner"))
                && "PARK_WHEN_IDLE".equals(task.get("idleDisposition")), "RPC channel ownership or disposition mismatch");
        verifyTargetPoolRefill(task.get("refill"), config.rpcPool());
    }

    static void verifyTargetPoolRefill(Object refillValue, String expectedPool) {
        require(refillValue instanceof List<?>, "RPC channel missing TargetPool refill");
        var targets = new HashSet<Map<?,?>>();
        for (Object row : rows(refillValue)) {
            var entry = object(row);
            require(expectedPool.equals(entry.get("poolName")), "RPC channel refill does not match expected TargetPool");
            require(number(entry, "count") > 0, "RPC channel refill count must be positive");
            var target = object(entry.get("target"));
            require(!target.isEmpty(), "RPC channel refill must pin explicit target dimensions");
            targets.add(target);
        }
        var expectedTargets = RegistrationCanary.ALL_TARGETS.stream()
                .<Map<?,?>>map(RegistrationCanary.Target::filter).collect(Collectors.toSet());
        require(targets.equals(expectedTargets), "RPC channel refill must cover both restricted staging targets");
    }

    static String verifyRpc(Rpc.Result result, String seed, Set<String> allowed, String salt, String domain) {
        require(result != null && "succeeded".equals(result.status()), "RPC item was not confirmed successful");
        var payload = object(JSON.fromJson(result.opaqueResultPayload(), Object.class));
        RegistrationCanary.verifyResult(payload, seed, allowed, salt, domain);
        return string(payload, "workerId");
    }

    record Fleet(Map<String,String> cohortById, Set<String> hot, Map<String,Long> counts) {}

    static String sha256(String value) {
        return HexFormat.of().formatHex(digest("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    // Runtime View intentionally hides arbitrary Worker properties from read-only accounts.
    // Join by exact ID and reject drift before any RPC submission or charge.
    static Map<String,String> bindCohorts(List<?> workers, Map<?,?> cohorts) {
        require(!workers.isEmpty() && workers.size() == cohorts.size(), "Staging Worker inventory size changed");
        var bound = new LinkedHashMap<String,String>();
        for (var row : workers) {
            var worker = object(row);
            require(GROUP.equals(worker.get("workerGroupId")), "Worker from wrong Group in target sample");
            String id = string(worker, "workerId");
            var label = cohorts.get(sha256(id));
            require(label instanceof String && Set.of("CN/wifi","US/5g","other").contains(label),
                    "Staging Worker absent or misconfigured");
            require(bound.put(id, (String) label) == null, "Duplicate staging Worker");
            if (worker.get("workerProperties") instanceof Map<?,?> properties
                    && (properties.containsKey("country") || properties.containsKey("networkType"))) {
                String actual = string(properties, "country") + "/" + string(properties, "networkType");
                require(label.equals(Set.of("CN/wifi","US/5g").contains(actual) ? actual : "other"),
                        "Staging Worker properties disagree with reviewed cohort");
            }
        }
        return bound;
    }

    private static Fleet observe(RuntimeClient client, String group, Map<?,?> cohorts) {
        var preview = client.operations().runtimeWorkerPreview(group, 1000);
        var workers = rows(preview.get("workers"));
        var ids = new ArrayList<String>();
        var hot = new HashSet<String>();
        for (var worker : workers) ids.add(string(object(worker), "workerId"));
        require(new HashSet<>(ids).size() == ids.size(), "Duplicate Worker in fleet sample");
        boolean staging = GROUP.equals(group);
        var bound = staging ? bindCohorts(workers, cohorts) : Map.<String,String>of();
        var counts = new LinkedHashMap<String,Long>();
        counts.put("total", number(preview, "sampledCount"));
        counts.put("unreadable", number(preview, "unreadableCount"));
        String endpoint = null;
        if (staging) {
            require(counts.get("total") == ids.size() && counts.get("unreadable") == 0, "Incomplete staging preview");
            endpoint = string(object(workers.getFirst()), "endpointManagerId");
            for (var worker : workers)
                require(endpoint.equals(object(worker).get("endpointManagerId")), "Mixed staging endpoint managers");
            counts.put("connected", 0L);
        }
        for (String label : List.of("activeHot", "paused", "recovery", "cold", "missing")) counts.put(label, 0L);
        for (int start = 0; start < ids.size(); start += 100) {
            var batch = ids.subList(start, Math.min(start + 100, ids.size()));
            var states = object(client.operations().observeScheduling(group, batch).get("statesByWorkerId"));
            var network = staging ? object(client.operations().observeNetwork(endpoint, batch, Duration.ofSeconds(10))
                    .get("statesByWorkerId")) : Map.of();
            if (staging) require(network.keySet().equals(Set.copyOf(batch)), "Incomplete staging network observation");
            for (String id : batch) {
                boolean connected = !staging || "connected".equals(network.get(id));
                if (staging && connected) counts.merge("connected", 1L, Long::sum);
                String state = String.valueOf(states.get(id));
                if (Set.of("held-hot", "hot-score-overdue").contains(state)) {
                    if (connected) hot.add(id);
                    state = "activeHot";
                } else if (!Set.of("paused", "recovery", "cold").contains(state)) state = "missing";
                counts.merge(state, 1L, Long::sum);
            }
        }
        if (staging) counts.put("connectedHot", (long) hot.size());
        return new Fleet(bound, hot, counts);
    }

    void phase(String phase) { report.put("phase", phase); }
    void complete() { report.put("lastCompletedPhase", report.get("phase")); }
    static double seconds(long start) { return Math.round((System.nanoTime() - start) / 10_000_000.0) / 100.0; }

    private String markdown(String json) {
        var summary = new StringBuilder("## Staging Hourly Canary — ")
                .append(Boolean.TRUE.equals(report.get("passed")) ? "PASS" : "FAIL")
                .append("\n\nLast completed phase: `").append(report.get("lastCompletedPhase")).append("`\n");
        if (report.containsKey("failure"))
            summary.append("\nStopped during `").append(report.get("phase")).append("`: ").append(report.get("failure")).append("\n");
        if (checks.get("fleet") instanceof Map<?,?> fleet) {
            summary.append("\nTarget evidence: reviewed cohorts, live Worker IDs, network and scheduling. ")
                    .append("Re-sample after any profile change.\n");
            for (var entry : fleet.entrySet()) {
                if (entry.getValue() instanceof Map<?,?> counts)
                    summary.append("\n- ").append(entry.getKey()).append(": ").append(counts.get("activeHot"))
                            .append("/").append(counts.get("total")).append(" activeHot");
            }
        }
        if (checks.get("rpc") instanceof Map<?,?> rpc) {
            summary.append("\n- RPC `").append(rpc.get("taskId")).append("`");
            if (rpc.get("target") instanceof Map<?,?> target) {
                summary.append(" (").append(rpc.get("pool")).append(" ")
                        .append(target.get("country")).append("/").append(target.get("networkType")).append(")");
            }
            summary.append(": ").append(rpc.containsKey("verified") ? rpc.get("verified") : 0)
                    .append(" targeted results verified from ")
                    .append(rpc.containsKey("actualExecutors") ? rpc.get("actualExecutors") : 0)
                    .append(" executors");
        }
        if (checks.get("batchChecks") instanceof Map<?,?> batch) {
            summary.append("\n- Batch Checks");
            if (batch.get("target") instanceof Map<?,?> target)
                summary.append(" ").append(target.get("country")).append("/").append(target.get("networkType"));
            if (batch.containsKey("taskId")) summary.append(", task `").append(batch.get("taskId")).append("`");
            if (batch.containsKey("rawResultsVerified"))
                summary.append(", ").append(batch.get("rawResultsVerified")).append(" raw results verified")
                        .append(" from ").append(batch.get("actualExecutors")).append(" executors");
            if (batch.containsKey("creditsCharged")) summary.append(", ").append(batch.get("creditsCharged")).append(" points charged");
        }
        return summary.append("\n\n<details><summary>Timings, counts and reconciliation IDs</summary>\n\n```json\n")
                .append(json).append("\n```\n</details>\n").toString();
    }

    void fail(Exception failure) {
        report.put("failureType", failure.getClass().getSimpleName());
        if (failure instanceof RuntimeApiException api) {
            report.put("httpStatus", api.status());
            report.put("errorCode", api.code());
            report.put("responseRequestId", api.requestId());
            report.put("responseTaskId", api.taskId());
            report.put("outcomeUnconfirmed", api.outcomeUnconfirmed());
        }
        report.put("failure", failure instanceof VerdictFailure ? failure.getMessage()
                : "Failed during " + report.get("phase"));
    }
}
