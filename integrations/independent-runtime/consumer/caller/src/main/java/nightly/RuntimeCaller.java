package nightly;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.xa.mass.client.Rpc;
import com.xa.mass.client.RuntimeApiException;
import com.xa.mass.client.RuntimeClient;
import com.xa.mass.client.RuntimeOperations;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static java.util.Map.entry;

/** A business caller using the published Runtime SDK and its own invoice contract. */
public final class RuntimeCaller {
    private static final String EVENT = "extension.worker.invoice.total";
    private static final String SELECTOR = "worker.invoice.target";
    private final String owner = env("CONSUMER");
    private final String provider = env("PROVIDER");
    private final String runId = env("RUN_ID");
    private static final List<String> COHORTS = List.of("blue", "amber");
    private static final Gson JSON = new Gson();
    private final URI url = URI.create(env("URL"));
    private final String group = env("GROUP");
    private final String project = env("PROJECT");
    private final String pool = env("POOL");
    private final Path channelFile = Path.of(env("CHANNEL_FILE"));
    private final Path keyFile = Path.of(env("OPERATOR_KEY_FILE"));
    private final List<RouteCheck> routeChecks = new ArrayList<>();
    private String operation = "bootstrap";
    private String channelTaskId;
    private String messageId;

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected a caller operation");
        if (Set.of("configure-registration", "inspect-registration").contains(args[0])) {
            RegistrationSetup.configure(args[0].equals("inspect-registration"));
            return;
        }
        if (args[0].startsWith("batch-") || args[0].equals("fleet-ready")) {
            RegistrationAcceptance.run(args[0]);
            return;
        }
        var caller = new RuntimeCaller();
        require(!caller.owner.equals(caller.provider), "Consumer and Provider must be separate users");
        try {
            switch (args[0]) {
                case "provision" -> caller.provision();
                case "bind" -> caller.bindPool(Path.of(env("WITNESS_DIR")));
                case "execute" -> caller.execute(Path.of(env("WITNESS_DIR")));
                default -> throw new IllegalArgumentException("Unknown command");
            }
        } catch (Exception failure) {
            var diagnostic = new LinkedHashMap<String, Object>();
            diagnostic.put("stage", args[0]);
            diagnostic.put("operation", caller.operation);
            diagnostic.put("completedChecks", caller.routeChecks.size());
            if (caller.channelTaskId != null) diagnostic.put("channelTaskId", caller.channelTaskId);
            if (caller.messageId != null) diagnostic.put("messageId", caller.messageId);
            if (failure instanceof RuntimeApiException api) {
                diagnostic.put("httpStatus", api.status());
                if (api.code() != null) diagnostic.put("code", api.code());
            }
            System.err.println("NIGHTLY_DIAGNOSTIC " + JSON.toJson(diagnostic));
            throw failure;
        }
    }

    private void provision() throws Exception {
        try (var admin = new RuntimeClient(url, env("ADMIN_KEY"))) {
            operation = "admin-identity";
            var identity = admin.me();
            require(identity.permissions().contains("platform.manage") && identity.userId().equals("1000"), "Expected fixture administrator");
            var ops = admin.operations();
            operation = "group-register";
            var registered = ops.registerWorkerGroup(group, Map.of(), List.of(EVENT));
            require(group.equals(registered.get("workerGroupId")) && "registered".equals(registered.get("status")),
                    "Expected a newly registered Worker Group");

            operation = "project-create";
            var createdProject = ops.createProject(project, List.of(), targetedBindings());
            require(project.equals(createdProject.get("projectId")) && List.of().equals(createdProject.get("poolBindings"))
                    && targetedBindings().equals(createdProject.get("targetedBindings")), "Unexpected initial Project bindings");
            operation = "operator-create";
            var user = ops.createUser(owner, "Invoice consumer", "operator", List.of(project));
            require(owner.equals(user.get("userId")) && "operator".equals(user.get("role"))
                    && Boolean.FALSE.equals(user.get("workerProvider"))
                    && List.of(project).equals(user.get("projectIds")) && Boolean.FALSE.equals(user.get("hasAccessKey")),
                    "Unexpected initial operator grants or key");
            operation = "provider-create";
            ops.createUser(provider, "Invoice provider", "supplier", List.of());
            var supplier = ops.replaceWorkerGroups(provider, List.of(group));
            require(provider.equals(supplier.get("userId")) && List.of(group).equals(supplier.get("workerGroupIds"))
                    && List.of().equals(supplier.get("projectIds")), "Unexpected Provider grants");
            operation = "key-issue";
            storeKey(keyFile, ops.issueAccessKey(owner));
            storeKey(Path.of(env("PROVIDER_KEY_FILE")), ops.issueAccessKey(provider));
            if ("true".equals(System.getenv("XA_NIGHTLY_CROSS_PLATFORM"))) {
                String operator = env("BATCH_OWNER");
                ops.createUser(operator, "Batch Checks consumer", "operator", List.of("batch-checks"));
                storeKey(Path.of(env("BATCH_KEY_FILE")), ops.issueAccessKey(operator));
                ops.adjustCredits(operator, java.util.UUID.randomUUID().toString(), 10000L, "Isolated Batch Checks acceptance");
                ops.createUser("1004", "Fleet observer", "fleet-reader", List.of());
                storeKey(Path.of(env("FLEET_KEY_FILE")), ops.issueAccessKey("1004"));
            }
        }
    }

    private List<Map<String, Object>> targetedBindings() {
        return List.of(Map.of("workerGroupIds", List.of(group), "functions", List.of()));
    }

    private void bindPool(Path witnesses) throws Exception {
        operation = "worker-readiness";
        try (var admin = new RuntimeClient(url, env("ADMIN_KEY"))) {
            var ops = admin.operations();
            // The provisioning identity can observe the unbound Group. The consumer cannot.
            var workers = awaitWorkers(ops, witnesses);
            operation = "pool-create";
            var dimension = Map.of("name", "cohort", "propertyKey", "cohort", "source", "worker", "required", true);
            var spec = Map.of("dimensions", List.of(dimension));
            var createdPool = ops.createPool(pool, "TARGET", SELECTOR, List.of(group), spec);
            require(pool.equals(createdPool.get("poolName")) && "TARGET".equals(createdPool.get("type"))
                    && SELECTOR.equals(createdPool.get("functionName")) && List.of(group).equals(createdPool.get("workerGroupIds"))
                    && spec.equals(createdPool.get("spec")), "Unexpected Pool definition");
            var rpc = admin.rpc();
            var supply = refill();
            operation = "unbound-pool-denial";
            var denied = expectRejected(400, 12001, () -> rpc.prepare(project, group, owner, supply));
            operation = "project-update";
            var bindings = List.of(Map.of("poolName", pool, "workerGroupIds", List.of(group), "allPoolGroups", false));
            var updated = ops.updateProject(project, bindings, targetedBindings());
            require(project.equals(updated.get("projectId")) && bindings.equals(updated.get("poolBindings"))
                    && targetedBindings().equals(updated.get("targetedBindings")), "Updated Project bindings differ");
            operation = "channel-prepare";
            String channel = rpc.prepare(project, group, owner, supply);
            require(channel.matches("rpc-[0-9a-f]{32}"), "Invalid minted channel ID");
            channelTaskId = channel;
            Files.writeString(channelFile, channel, StandardOpenOption.CREATE_NEW);
            System.out.println(JSON.toJson(Map.of("passed", true, "projectId", project, "poolName", pool,
                    "hotWorkerIdsBeforeBinding", workers, "prepareBeforeBindingStatus", denied.status(),
                    "prepareBeforeBindingCode", denied.code(), "channelTaskId", channel)));
        }
    }

    private void execute(Path witnesses) throws Exception {
        String channel = Files.readString(channelFile).strip();
        require(channel.matches("rpc-[0-9a-f]{32}"), "Invalid channel file");
        channelTaskId = channel;
        try (var operator = new RuntimeClient(url, Files.readString(keyFile).strip())) {
            operation = "operator-identity";
            var identity = operator.me();
            require(identity.userId().equals(owner) && identity.permissions().contains("platform.use") && !identity.permissions().contains("platform.manage") && !identity.workerProvider()
                    && identity.taskScope().equals("own") && identity.projectScope().equals("assigned")
                    && identity.projectIds().equals(List.of(project)), "Unexpected operator identity or grants");
            var ops = operator.operations();
            operation = "channel-read";
            var detail = ops.projectTask(project, channel);
            require(detail.get("task") instanceof Map<?, ?> task && channel.equals(task.get("taskId"))
                    && project.equals(task.get("projectId")) && group.equals(task.get("workerGroupId"))
                    && "PARK_WHEN_IDLE".equals(task.get("idleDisposition"))
                    && task.get("metadata") instanceof Map<?, ?> metadata && owner.equals(metadata.get("userId"))
                    && "raw".equals(metadata.get("server.inputOwner"))
                    && task.get("refill") instanceof List<?> saved && saved.size() == COHORTS.size()
                    && Set.copyOf(saved).equals(Set.copyOf(refill())), "Unexpected channel ownership or stored supply");
            operation = "admin-denial";
            expectRejected(403, 12013, () -> ops.registerWorkerGroup(group, Map.of(), List.of(EVENT)));
            operation = "worker-readiness";
            String beforeBinding = System.getenv("XA_NIGHTLY_WORKERS_BEFORE_BINDING");
            Map<String, String> workers;
            if (beforeBinding != null) {
                workers = JSON.fromJson(beforeBinding, new TypeToken<Map<String, String>>() {});
            } else if (System.getenv("XA_NIGHTLY_FLEET_KEY_FILE") != null) {
                try (var observer = RegistrationAcceptance.connect("FLEET_KEY_FILE")) {
                    workers = awaitWorkers(observer.operations(), witnesses);
                }
            } else {
                workers = awaitWorkers(ops, witnesses);
            }
            var rpc = operator.rpc();
            operation = "selector-denial";
            var bypass = new Rpc.Item("rejected-" + runId, EVENT, Map.of("nonce", "rejected-" + runId, "amounts", List.of(1)),
                    Map.of("executorName", "workerId", "input", workers.get("blue")));
            messageId = bypass.messageId();
            expectRejected(400, 12001, () -> rpc.call(channel, List.of(bypass), Duration.ofSeconds(1)));

            var blue = new Invoice("blue", runId + "-blue", List.of(1099, 501, -125), 1475, false);
            var amber = new Invoice("amber", runId + "-amber", List.of(610, 1200), 1810, false);
            operation = "invoice-call";
            messageId = null;
            var results = rpc.call(channel, List.of(blue.item(), amber.item()), Duration.ofSeconds(30));
            operation = "invoice-verify";
            for (var invoice : List.of(blue, amber)) {
                messageId = invoice.messageId();
                routeChecks.add(invoice.verify(results.get(messageId), workers.get(invoice.cohort()), witnesses));
            }

            var delayed = new Invoice("blue", runId + "-delayed", List.of(25, 75, 100), 200, true);
            operation = "delayed-call";
            messageId = delayed.messageId();
            var first = rpc.call(channel, List.of(delayed.item()), Duration.ofMillis(1)).get(delayed.messageId());
            require("not_observed".equals(first.status()), "Expected the delayed invoice to remain pending");
            delayed.awaitHandlerEntry(witnesses, workers.get(delayed.cohort()));
            var held = rpc.take(channel, List.of(messageId)).get(messageId);
            boolean pendingWhileHandlerHeld = "not_observed".equals(held.status());
            require(pendingWhileHandlerHeld, "A Result became available while its Handler was waiting");
            Files.createFile(witnesses.resolve("release-delayed"));
            operation = "delayed-take";
            routeChecks.add(delayed.verify(awaitResult(rpc, channel, messageId), workers.get(delayed.cohort()), witnesses));
            operation = "consumption-check";
            var afterTake = rpc.take(channel, List.of(delayed.messageId())).get(delayed.messageId());
            require("not_observed".equals(afterTake.status()), "Expected consumed invoice Result to be absent");
            operation = "exclusive-executions";
            messageId = bypass.messageId();
            var rejectedState = ops.itemStates(channel, List.of(messageId));
            require(rejectedState.containsKey(messageId) && rejectedState.get(messageId) == null,
                    "Rejected selector created a TaskItem");
            var expectedFiles = new HashSet<>(List.of("blue-ready.json", "amber-ready.json", delayed.entryWitnessName()));
            for (var invoice : List.of(blue, amber, delayed)) expectedFiles.add(invoice.witnessName());
            try (var files = Files.list(witnesses)) {
                var receipts = files.map(path -> path.getFileName().toString()).filter(name -> name.endsWith(".json")).toList();
                require(expectedFiles.equals(Set.copyOf(receipts)), "Unexpected invoice execution on a Worker");
            }
            System.out.println(JSON.toJson(Map.ofEntries(
                    entry("passed", true), entry("cohortsVerified", COHORTS), entry("resultsVerified", routeChecks.size()),
                    entry("pendingWhileHandlerHeld", pendingWhileHandlerHeld), entry("delayedTakeVerified", true),
                    entry("adminDenied", true), entry("workerIdDenied", true), entry("channelTaskId", channel),
                    entry("rejectedMessageId", bypass.messageId()), entry("routeChecks", routeChecks),
                    entry("workerIdsByCohort", workers))));
        }
    }

    private Map<String, String> awaitWorkers(RuntimeOperations ops, Path witnesses) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        Map<String, String> ready = new HashMap<>();
        do {
            for (String cohort : COHORTS) {
                Path path = witnesses.resolve(cohort + "-ready.json");
                if (!ready.containsKey(cohort) && Files.exists(path)) {
                    JsonObject record = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
                    require(cohort.equals(record.get("cohort").getAsString())
                            && provider.equals(record.get("providerUserId").getAsString()), "Unexpected Worker ready witness");
                    ready.put(cohort, record.get("workerId").getAsString());
                }
            }
            if (ready.size() == COHORTS.size()) {
                require(!ready.get("blue").equals(ready.get("amber")), "Cohorts must have different Worker IDs");
                var states = (Map<?, ?>) ops.observeScheduling(group, List.copyOf(ready.values())).get("statesByWorkerId");
                if (ready.values().stream().allMatch(id -> "held-hot".equals(states.get(id))
                        || "hot-score-overdue".equals(states.get(id)))) return ready;
            }
            Thread.sleep(150);
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Expected both runner Hosts to report their IDs and reach hot scheduling state");
    }

    private static Rpc.Result awaitResult(Rpc rpc, String channel, String id) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        do {
            var result = rpc.take(channel, List.of(id)).get(id);
            if (!"not_observed".equals(result.status())) return result;
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Timed out waiting for delayed invoice Result");
    }

    private record Invoice(String cohort, String nonce, List<Integer> amounts, int total, boolean delayed) {
        String messageId() { return "invoice-" + nonce; }
        String witnessName() { return cohort + "-" + nonce + ".json"; }
        String entryWitnessName() { return cohort + "-" + nonce + "-entered.json"; }

        void awaitHandlerEntry(Path witnesses, String workerId) throws Exception {
            Path path = witnesses.resolve(entryWitnessName());
            long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (!Files.exists(path)) {
                require(System.nanoTime() < deadline, "Timed out waiting for the delayed invoice Handler");
                Thread.sleep(25);
            }
            var entered = JsonParser.parseString(Files.readString(path));
            require(JSON.toJsonTree(Map.of("nonce", nonce, "cohort", cohort, "workerId", workerId)).equals(entered),
                    "Delayed invoice entered the wrong Handler");
        }

        Rpc.Item item() {
            return new Rpc.Item(messageId(), EVENT, Map.of("nonce", nonce, "amounts", amounts, "delayed", delayed),
                    Map.of("executorName", SELECTOR, "input", target(cohort)));
        }

        RouteCheck verify(Rpc.Result result, String workerId, Path witnesses) throws Exception {
            require("succeeded".equals(result.status()), "Invoice did not succeed: " + nonce);
            var expected = Map.of("nonce", nonce, "total", total, "workerId", workerId);
            var actual = JsonParser.parseString(result.opaqueResultPayload()).getAsJsonObject();
            require(JSON.toJsonTree(expected).equals(actual),
                    "Invoice Result differs from expected total, nonce or executor: " + nonce);
            var witness = JsonParser.parseString(Files.readString(witnesses.resolve(witnessName())));
            var expectedWitness = new HashMap<String, Object>(expected);
            expectedWitness.put("cohort", cohort);
            require(JSON.toJsonTree(expectedWitness).equals(witness), "Worker execution witness mismatch: " + nonce);
            return new RouteCheck(messageId(), cohort, workerId, actual.get("workerId").getAsString(),
                    total, actual.get("total").getAsBigDecimal().intValueExact());
        }
    }

    private record RouteCheck(String messageId, String cohort, String expectedWorkerId, String actualWorkerId,
                              int expectedTotal, int actualTotal) {}

    private static Map<String, List<String>> target(String cohort) { return Map.of("cohort", List.of(cohort)); }

    private List<Map<String, Object>> refill() {
        return COHORTS.stream().map(cohort -> Map.<String, Object>of("poolName", pool, "count", 1L, "target", target(cohort))).toList();
    }

    private static RuntimeApiException expectRejected(int status, int code, Runnable action) {
        try {
            action.run();
        } catch (RuntimeApiException failure) {
            if (failure.status() == status && Integer.valueOf(code).equals(failure.code())) return failure;
            throw failure;
        }
        throw new IllegalStateException("Expected Runtime rejection " + code);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static void storeKey(Path path, String key) throws Exception {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(path, key);
    }

    static String env(String name) {
        String value = System.getenv("XA_NIGHTLY_" + name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing XA_NIGHTLY_" + name);
        return value;
    }
}
