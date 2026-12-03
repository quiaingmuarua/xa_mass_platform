package com.xa.mass.batchchecks.proof;

import static com.xa.mass.batchchecks.proof.ProofSupport.*;
import static com.xa.mass.batchchecks.proof.TemplateFixture.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Java owns the complete business proof; Python owns its environment and two fixed handshakes. */
public final class TemplateProofMain implements AutoCloseable {
    private static final long PHASE_SECONDS = 180;
    final String group, pool, function;
    final ProofHttp user, admin, lab;
    final RuntimeAudit audit;
    final Map<String,Cohort> workers = new TreeMap<>();
    final List<Map<String,Object>> taskEvidence = new ArrayList<>();
    private final List<Map<String,Object>> operations = new CopyOnWriteArrayList<>();
    private final Map<String,Object> report = new LinkedHashMap<>(), phases = new LinkedHashMap<>();
    private final Path output, control;
    private final long started = System.nanoTime();
    private long deadline, phaseStarted;
    private String stage = "configuration", probe;
    private Map<String,Object> phase;
    private final TemplateTasks tasks;

    private TemplateProofMain(Map<String,Object> args, Path output, Path control) {
        this.output = output; this.control = control;
        group = text(args.get("group")); pool = text(args.get("pool")); function = text(args.get("function"));
        var keys = object(args.get("accessKeys"));
        user = new ProofHttp(text(args.get("runtime")), text(keys.get("operator")), this::operation);
        admin = new ProofHttp(text(args.get("runtime")), text(keys.get("admin")), this::operation);
        lab = new ProofHttp(text(args.get("host")), null, ignored -> { });
        audit = new RuntimeAudit(text(args.get("redisUrl")), text(args.get("scope")));
        tasks = new TemplateTasks(this);
        report.putAll(Map.of("status", "running", "passed", false, "workers", WORKERS, "scope", args.get("scope"),
                "phases", phases, "operations", operations, "tasks", taskEvidence,
                "nonclaims", List.of("strict admission quota", "exactly-once execution", "throughput SLA")));
    }
    public static void main(String[] args) throws Exception {
        require(args.length == 3, "usage: TemplateProofMain <private-options.json> <evidence.json> <control-dir>");
        try (var proof = new TemplateProofMain(read(Path.of(args[0])), Path.of(args[1]), Path.of(args[2]))) { proof.execute(); }
    }
    private void execute() throws Exception {
        try {
            configure(); routing(); window(); cooldown(); phase("archive"); tasks.archive();
            report.put("status", "passed"); report.put("passed", true);
        } catch (Exception error) {
            String status = error instanceof ProofHttp.Unconfirmed ? "unconfirmed" : "failed";
            report.put("status", status); report.put("passed", false);
            // Assertion/status codes only, never arbitrary response bodies or credentials.
            String reason = error instanceof Failure || error instanceof ProofHttp.Unconfirmed || error instanceof ProofHttp.Rejected
                    ? error.getMessage() : error.getClass().getSimpleName();
            report.put("failure", Map.of("stage", stage, "reason", reason));
            if (phase != null) phase.put("status", status);
            var failure = new Failure(reason);
            failure.setStackTrace(error.getStackTrace()); // Keep the failing location without copying arbitrary exception data.
            throw failure;
        } finally { save(); }
    }
    private void operation(Map<String,Object> operation) {
        operation.put("stage", stage); operations.add(operation);
        // Keep the original write identity even if the runner must stop us after a Server/Host exit.
        // Lab setup has a separate bounded environment stage and does not use this journal.
        try { save(); }
        catch (Exception error) { throw new Failure("cannot-persist-write-intent"); }
    }
    void phase(String name) throws Exception {
        stage = name; phaseStarted = System.nanoTime(); deadline = phaseStarted + TimeUnit.SECONDS.toNanos(PHASE_SECONDS);
        phase = new LinkedHashMap<>(Map.of("status", "running", "startedSeconds", (phaseStarted - started) / 1e9));
        phases.put(name, phase); save(); System.out.println(name);
    }
    void complete(Map<String,Object> evidence) throws Exception {
        phase.putAll(evidence); phase.put("status", "passed"); phase.put("elapsedSeconds", (System.nanoTime() - phaseStarted) / 1e9); save();
    }
    private void save() throws Exception { report.put("elapsedSeconds", (System.nanoTime() - started) / 1e9); write(output, report); }
    @FunctionalInterface interface Observation<T> { T read() throws Exception; }
    <T> T until(Observation<T> observation, String description) throws Exception { return until(observation, description, PHASE_SECONDS); }
    <T> T until(Observation<T> observation, String description, long seconds) throws Exception {
        long end = Math.min(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds));
        while (System.nanoTime() < end) {
            T result = observation.read(); if (result != null) return result;
            Thread.sleep(500);
        }
        throw new Failure("timed-out:" + stage + ":" + description);
    }
    @SuppressWarnings("unchecked") void progress(Map<String,Object> stats) {
        var timeline = (List<Object>) phase.computeIfAbsent("progress", ignored -> new ArrayList<>());
        timeline.add(Map.of("elapsedSeconds", (System.nanoTime() - started) / 1e9, "tasks", stats));
    }
    private void rejected(Observation<?> action, int expected) throws Exception {
        try { action.read(); throw new Failure("expected-rejection:" + expected); }
        catch (ProofHttp.Rejected error) { require(error.status == expected, "wrong-rejection:" + error.status); }
    }
    private boolean factsAccepted() {
        var ids = new ArrayList<>(workers.keySet());
        for (int i = 0; i < ids.size(); i += 100) {
            var batch = ids.subList(i, Math.min(ids.size(), i + 100));
            var accepted = audit.facts(group, batch);
            for (String id : batch) {
                var fact = accepted.get(id); var expected = workers.get(id);
                if (fact == null || !expected.country().equals(fact.workerProperties().get("country"))
                        || !expected.device().equals(fact.workerProperties().get("device"))) return false;
            }
        }
        return true;
    }
    private void provision() throws Exception {
        var rows = new ArrayList<>(array(lab.get("/lab/v1/workers").get("workers")).stream().map(ProofSupport::object).toList());
        require(rows.size() == WORKERS, "exact-1000-workers");
        rows.sort(Comparator.comparing(row -> text(row.get("labWorkerKey"))));
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            require(workers.put(text(row.get("workerId")), cohort(i)) == null && group.equals(row.get("workerGroupId")), "unique-registered-worker");
        }
        try (var executor = Executors.newFixedThreadPool(8)) {
            for (int offset = 0; offset < rows.size(); offset += 8) {
                var updates = new ArrayList<Future<?>>();
                for (int i = offset; i < Math.min(offset + 8, rows.size()); i++) {
                    var row = rows.get(i); var cohort = cohort(i);
                    updates.add(executor.submit(() -> {
                        lab.post("/lab/v1/workers/" + group + "/" + URLEncoder.encode(text(row.get("labWorkerKey")), StandardCharsets.UTF_8) + ":inputs",
                                Map.of("eventName", "properties.update", "payload", Map.of("country", cohort.country(), "device", cohort.device())), true);
                        return null;
                    }));
                }
                Exception failure = null;
                for (var update : updates) try { update.get(); }
                catch (ExecutionException error) { if (failure == null) failure = (Exception) error.getCause(); }
                // Drain in-flight writes, then stop before submitting another batch.
                if (failure != null) throw failure;
            }
        }
        until(() -> factsAccepted() ? true : null, "accepted-facts");
        probe = workers.entrySet().stream().filter(e -> e.getValue().equals(new Cohort("GB", "android"))).findFirst().orElseThrow().getKey();
    }
    private void configure() throws Exception {
        phase("configuration");
        for (String route : List.of("/api/v1/messages/catalog", "/api/v1/sms/catalog")) rejected(() -> admin.get(route), 404);
        provision();
        var configuration = admin.get("/api/v1/batch-checks/configuration");
        var catalog = user.get("/api/v1/batch-checks/catalog");
        var bindings = admin.get("/api/v1/runtime-view/worker-groups/" + group + "/bindings");
        require(array(bindings.get("targetPools")).stream().map(ProofSupport::object).map(p -> p.get("poolName")).toList().equals(List.of(pool)), "target-pool-binding");
        var oldRequest = Map.of("requestId", "template-bootstrap", "checkId", "bootstrap");
        String oldTask = text(user.post("/api/v1/batch-checks/tasks", oldRequest, true).get("taskId"));
        var oldDescriptor = tasks.detail(oldTask).get("task");
        // Fixed handshake: Python invokes Node, which invokes the actual production editor functions.
        write(control.resolve("generator-input.json"), Map.of("configuration", configuration, "catalog", catalog, "bindings", bindings,
                "checks", checks().stream().map(c -> c.intent(pool)).toList()));
        until(() -> Files.exists(control.resolve("generator-done.json")) ? true : null, "production-generator", 60);
        var document = read(control.resolve("generated-configuration.json"));
        for (var check : checks()) {
            var actual = object(object(document.get("checks")).get(check.id()));
            require(equal(actual.get("execution"), check.execution(pool, function, Map.of())), "generator-execution-intent");
            require(group.equals(actual.get("workerGroupId")) && check.type().equals(actual.get("checkType"))
                    && equal(actual.get("parameters"), check.parameters()) && number(actual.get("unitPrice")) == 1, "generator-business-intent");
        }
        var saved = admin.json("PUT", "/api/v1/batch-checks/configuration", Map.of(
                "expectedFingerprint", object(configuration.get("saved")).get("fingerprint"), "configuration", document), true);
        require(Boolean.TRUE.equals(saved.get("restartRequired")), "save-requires-restart");
        require(equal(user.get("/api/v1/batch-checks/catalog"), catalog), "save-changed-live-catalog");
        rejected(() -> user.post("/api/v1/batch-checks/tasks", Map.of("requestId", "not-live", "checkId", "template-md5"), true), 400);
        String fingerprint = text(object(saved.get("saved")).get("fingerprint"));
        var factsEvidence = new TreeMap<String,Object>();
        workers.forEach((id, cohort) -> factsEvidence.put(id, List.of(cohort.country(), cohort.device())));
        complete(Map.of("factsSha256", hash(factsEvidence), "oldFingerprint", object(configuration.get("saved")).get("fingerprint"),
                "savedFingerprint", fingerprint, "generatedConfigurationSha256", hash(document), "priorTask", oldTask));
        phase("restart"); write(control.resolve("restart-request.json"), Map.of("savedFingerprint", fingerprint));
        until(() -> Files.exists(control.resolve("restart-done.json")) ? true : null, "same-artifact-restart");
        var retained = array(lab.get("/lab/v1/workers").get("workers")).stream().map(ProofSupport::object).map(r -> text(r.get("workerId"))).collect(java.util.stream.Collectors.toSet());
        require(retained.equals(workers.keySet()), "restart-worker-identities");
        until(() -> factsAccepted() ? true : null, "restarted-facts");
        require(oldTask.equals(user.post("/api/v1/batch-checks/tasks", oldRequest, true).get("taskId")), "restart-creation-association");
        require(equal(oldDescriptor, tasks.detail(oldTask).get("task")), "restart-task-snapshot");
        var current = admin.get("/api/v1/batch-checks/configuration");
        require(Boolean.FALSE.equals(current.get("restartRequired")) && fingerprint.equals(object(current.get("effective")).get("fingerprint")), "restart-effective-configuration");
        var ids = array(user.get("/api/v1/batch-checks/catalog").get("checks")).stream().map(ProofSupport::object).map(c -> text(c.get("checkId"))).collect(java.util.stream.Collectors.toSet());
        var expected = new HashSet<>(checks().stream().map(Check::id).toList()); expected.add("bootstrap");
        require(ids.equals(expected), "restart-new-catalog");
        admin.post("/api/v1/users/1001/credits/adjustments", Map.of("requestId", UUID.randomUUID().toString(), "delta", 10000, "reason", "Template proof"), true);
        complete(Map.of("fingerprint", fingerprint, "identitiesSha256", hash(workers.keySet())));
    }
    private static Set<String> taskIds(Map<String,Object> view) {
        require(Boolean.FALSE.equals(view.get("truncated")), "task-list-truncated");
        return array(view.get("tasks")).stream().map(ProofSupport::object).map(r -> text(r.get("taskId"))).collect(java.util.stream.Collectors.toSet());
    }
    private void routing() throws Exception {
        phase("routing");
        var before = taskIds(user.get("/api/v1/projects/batch-checks/tasks")); var balance = user.get("/api/v1/users/1001/credits").get("balance");
        rejected(() -> user.post("/api/v1/batch-checks/tasks", Map.of("requestId", "override-fixed-dimension", "checkId", "template-md5", "workerTarget", Map.of("device", List.of("ios"))), true), 400);
        require(before.equals(taskIds(user.get("/api/v1/projects/batch-checks/tasks"))) && equal(balance, user.get("/api/v1/users/1001/credits").get("balance")), "rejected-request-side-effect");
        var md5 = tasks.create("template-md5", TemplateOracle.md5Seeds(), Map.of("country", List.of("US")), true);
        var registration = tasks.create("template-registration", TemplateOracle.phones(13800000000L, 1000), Map.of("device", List.of("ios")), true);
        tasks.mainTasks.addAll(List.of(md5, registration)); tasks.approve(md5, true); tasks.approve(registration, true);
        tasks.settle(md5, registration);
        long validation = System.nanoTime();
        var results = List.of(tasks.verify(md5, false, null), tasks.verify(registration, false, null));
        complete(Map.of("tasks", results, "validationSeconds", (System.nanoTime() - validation) / 1e9, "totalDebit", tasks.spent));
    }
    private Map<String,Object> platform() {
        var fact = audit.facts(group, List.of(probe)).get(probe); require(fact != null, "probe-facts-missing"); return fact.platformProperties();
    }
    private Map<String,Object> poolMetrics() throws Exception {
        return object(array(admin.get("/api/v1/runtime-view/worker-pools/summary").get("pools")).stream().map(ProofSupport::object)
                .filter(p -> group.equals(p.get("workerGroupId")) && pool.equals(p.get("poolName"))).findFirst().orElseThrow().get("qualification"));
    }
    private Map<String,Object> stock() throws Exception {
        return admin.post("/api/v1/runtime-view/worker-groups/" + group + "/pools:observe", Map.of("poolName", pool, "bucketLimit", 50, "sampleLimit", 1), false);
    }
    private Map<String,Object> probeStock() throws Exception {
        var view = stock();
        var bucket = array(view.get("buckets")).stream().map(ProofSupport::object)
                .filter(b -> equal(b.get("dimensions"), Map.of("country", "GB", "device", "android"))).findFirst();
        if (bucket.isEmpty()) return Map.of("samples", List.of(), "qualification", view.get("qualification"));
        return admin.post("/api/v1/runtime-view/worker-groups/" + group + "/pools:observe",
                Map.of("poolName", pool, "bucketKey", bucket.get().get("bucketKey"), "bucketLimit", 1, "sampleLimit", 50), false);
    }
    static boolean deferredProbe(List<?> samples, String worker, long until) {
        return samples.stream().map(ProofSupport::object).anyMatch(s -> worker.equals(s.get("workerId"))
                && Boolean.FALSE.equals(s.get("ready")) && Boolean.FALSE.equals(s.get("expiredPending"))
                && s.get("availableAt") instanceof String at && Instant.parse(at).toEpochMilli() >= until);
    }
    private TemplateTasks.Task probeTask(int count) throws Exception {
        return tasks.create("template-negative", TemplateOracle.phones(13910000000L, count), Map.of(), false);
    }
    private void window() throws Exception {
        phase("window");
        var batch = tasks.create("template-md5", java.util.stream.IntStream.range(0, 10).mapToObj(i -> "window-" + i).toList(), Map.of("country", List.of("GB")), false);
        var singles = probeTask(3); var blocked = probeTask(1);
        var aged = until(() -> { var summary = object(stock().get("summary"));
            return number(summary.get("readyEntries")) == 0 && number(summary.get("deferredEntries")) == 0 ? summary : null; }, "natural-stock-expiry", 70);
        phase.put("priorStockAfterNaturalExpiry", aged);
        until(() -> System.currentTimeMillis() % WINDOW < 1500 ? true : null, "full-window-start", 35);
        var before = poolMetrics(); phase.put("qualificationBeforeSaturation", before);
        tasks.approve(batch, false); tasks.settle(batch);
        var first = until(() -> { var p = platform(); return number(p.getOrDefault("assignmentCount", 0L)) == 1 ? p : null; }, "one-grouped-assignment");
        long windowId = number(first.get("assignedAt")) / WINDOW;
        tasks.approve(singles, false); tasks.settle(singles);
        var full = until(() -> { var p = platform(); return number(p.getOrDefault("assignmentCount", 0L)) == LIMIT ? p : null; }, "four-item-assignments");
        phase.put("fullWindow", full);
        require(number(full.get("assignedAt")) / WINDOW == windowId && System.currentTimeMillis() < (windowId + 1) * WINDOW - 3000, "window-setup-boundary");
        tasks.approve(blocked, false);
        var refusal = until(() -> {
            long now = System.currentTimeMillis(); require(now < (windowId + 1) * WINDOW, "window-refusal-missing");
            var metrics = poolMetrics(); if (number(metrics.get("skippedWindowLimit")) <= number(before.get("skippedWindowLimit"))) return null;
            tasks.pending(blocked); return Map.of("atMillis", now, "metrics", metrics, "probeProperties", platform());
        }, "window-refusal", 30);
        tasks.settle(blocked); var resumed = platform();
        require(number(resumed.get("assignedAt")) / WINDOW > windowId, "window-did-not-delay-task");
        tasks.verify(batch, false, null); tasks.verify(singles, false, probe); tasks.verify(blocked, false, probe);
        complete(Map.of("groupedSeeds", 10, "groupedItems", 1, "fullWindow", full, "refusal", refusal,
                "resumedProperties", resumed, "taskId", blocked.id(), "probeWorker", probe));
    }
    private void cooldown() throws Exception {
        phase("cooldown"); var failing = tasks.create("template-failed", List.of("+8613911111111"), Map.of(), false);
        tasks.approve(failing, false); tasks.settle(failing);
        var cooled = until(() -> { var p = platform(); return number(p.getOrDefault("failureStreak", 0L)) >= 2
                && number(p.getOrDefault("cooldownUntil", 0L)) > System.currentTimeMillis() + 3000 ? p : null; }, "execution-cooldown");
        phase.put("cooledProperties", cooled); long end = number(cooled.get("cooldownUntil"));
        var recovery = probeTask(1); tasks.approve(recovery, false);
        var observations = new ArrayList<Object>(); phase.put("cooldownObservations", observations);
        var blocked = until(() -> {
            long now = System.currentTimeMillis(); require(now < end, "cooldown-expired-before-evidence");
            var view = probeStock(); var observation = Map.of("atMillis", now, "samples", view.get("samples"), "qualification", view.get("qualification"));
            observations.add(observation);
            if (!deferredProbe(array(view.get("samples")), probe, end)) return null;
            tasks.pending(recovery); return observation;
        }, "cooldown-deferred-candidate", 30);
        tasks.settle(recovery);
        var restored = until(() -> { var p = platform(); return number(p.getOrDefault("failureStreak", -1L)) == 0 ? p : null; }, "success-reset");
        require(number(restored.get("assignedAt")) >= end, "assigned-during-cooldown");
        var failed = tasks.verify(failing, true, null); var recovered = tasks.verify(recovery, false, probe);
        require(number(recovered.get("validAnswers")) == 1, "negative-answer-missing");
        complete(Map.of("failure", failed, "cooledProperties", cooled, "blocked", blocked, "recovered", recovered, "restoredProperties", restored));
    }
    @Override public void close() { user.close(); admin.close(); lab.close(); audit.close(); }
}
