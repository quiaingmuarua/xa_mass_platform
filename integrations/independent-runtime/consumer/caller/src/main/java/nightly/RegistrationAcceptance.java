package nightly;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xa.mass.client.RuntimeApiException;
import com.xa.mass.client.RuntimeClient;
import com.xa.mass.client.RuntimeOperations;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static nightly.RegistrationSetup.*;
import static nightly.RuntimeCaller.env;

/** The application owns all business decisions; the process launcher supplies the physically observed receipts. */
final class RegistrationAcceptance {
    static final List<String> HOSTS = List.of("blue", "amber", "java3", "java4", "java5", "java6", "java7", "java8",
            "lab1", "lab2", "lab3");
    private final String group = env("GROUP");
    private final String runId = env("RUN_ID");
    private final String owner = env("BATCH_OWNER");
    private final Path directory = Path.of(env("WITNESS_DIR")).resolve("registration");
    private final Map<String, Object> evidence = new LinkedHashMap<>();
    private final RuntimeClient client;
    private final RuntimeClient observer;
    private final boolean separate = !env("FLEET_KEY_FILE").equals(env("BATCH_KEY_FILE"));

    RegistrationAcceptance(RuntimeClient client, RuntimeClient observer) {
        this.client = client;
        this.observer = observer;
    }

    static RuntimeClient connect(String keyFile) throws java.io.IOException {
        return new RuntimeClient(URI.create(env("URL")), Files.readString(Path.of(env(keyFile))).strip());
    }

    static void run(String phase) throws Exception {
        try (var client = connect("BATCH_KEY_FILE"); var observer = connect("FLEET_KEY_FILE")) {
            var acceptance = new RegistrationAcceptance(client, observer);
            try {
                acceptance.execute(phase);
                acceptance.evidence.put("passed", true);
                System.out.println(JSON.toJson(acceptance.evidence));
            } catch (Exception error) {
                reportFailure(acceptance.evidence, error);
                throw error;
            }
        }
    }

    private void execute(String phase) throws Exception {
        evidence.put("stage", phase);
        evidence.put("runId", runId);
        evidence.put("checkId", CHECK);
        var me = client.me();
        require(owner.equals(me.userId()) && me.permissions().contains("batch-checks.tasks") && !me.permissions().contains("platform.manage") && me.projectIds().contains(PROJECT),
                "Unexpected Batch Checks identity or Project scope");
        Files.createDirectories(directory);
        var fleet = hostIds();
        var fleetFile = directory.resolve("fleet.json");
        if (Files.exists(fleetFile)) {
            require(JSON.toJsonTree(fleet).equals(read(fleetFile)), "Host identities changed during the run");
        } else {
            require(phase.equals("fleet-ready"), "Missing initial fleet observation");
        }
        var tasks = new RegistrationTasks(client, directory, group, runId, owner);
        switch (phase) {
            case "fleet-ready" -> {
                var check = verifyCatalog(client, group);
                var execution = check.getAsJsonObject("execution");
                var reader = observer.me();
                require(reader.permissions().contains("runtime.view") && !reader.permissions().contains("platform.manage"),
                        "Fleet observation requires explicit read access");
                if (separate) {
                    require(!me.permissions().contains("runtime.view") && !owner.equals(reader.userId())
                            && reader.projectIds().isEmpty() && reader.workerGroupIds().isEmpty()
                            && Set.copyOf(reader.permissions()).equals(Set.of("runtime.view", "console.view")),
                            "Expected an isolated read-only observer");
                    try {
                        client.operations().runtimeWorkerPreview(group, 1);
                        throw new IllegalStateException("Consumer can read the global fleet");
                    } catch (RuntimeApiException denied) {
                        require(denied.status() == 403 && Integer.valueOf(12013).equals(denied.code()),
                                "Unexpected Worker preview response");
                    }
                }
                evidence.put("observerUserId", reader.userId());
                evidence.put("consumerPreviewDenied", separate);
                awaitNetwork(fleet, false);
                if (separate) {
                    // Only this read-only setup phase receives the provisioning identity.
                    try (var setup = new RuntimeClient(URI.create(env("URL")), env("ADMIN_KEY"))) {
                        var raw = json(setup.operations().runtimeWorkerPreview(group, 1000)).getAsJsonArray("workers");
                        fleet.forEach((alias, id) -> {
                            var worker = find(raw, "workerId", id);
                            require(worker != null && group.equals(worker.get("workerGroupId").getAsString())
                                    && matchesProfile(worker, alias), "Registration profile differs for " + alias);
                        });
                    }
                }
                evidence.put("verifiedProfiles", fleet.size());
                if (!Files.exists(fleetFile)) write(fleetFile, json(fleet));
                evidence.put("consumerUserId", me.userId());
                evidence.put("group", check.get("workerGroupId").getAsString());
                evidence.put("poolName", execution.getAsJsonArray("refill").get(0).getAsJsonObject().get("poolName").getAsString());
                evidence.put("workerIds", fleet);
            }
            case "batch-offline" -> {
                awaitNetwork(fleet, true);
                evidence.put("offlineWorkerId", fleet.get("lab2"));
                evidence.put("otherHot", HOSTS.size() - 1);
            }
            case "batch-submit" -> {
                verifyCatalog(client, group);
                awaitNetwork(fleet, true);
                var blocked = tasks.submit("restricted");
                tasks.pending(blocked);
                evidence.put("restricted", blocked.coordinates());
                evidence.put("ordinary", tasks.submit("ordinary").coordinates());
            }
            case "batch-progress" -> {
                var ordinary = tasks.restore("ordinary");
                tasks.terminal(ordinary);
                awaitNetwork(fleet, true);
                tasks.pending(tasks.restore("restricted"));
                evidence.put("ordinary", tasks.reconcile(ordinary, fleet, true));
                evidence.put("restrictedPending", tasks.restore("restricted").count());
            }
            case "batch-recovered" -> {
                awaitNetwork(fleet, false);
                tasks.terminal(tasks.restore("restricted"));
                evidence.put("recoveredWorkerId", fleet.get("lab2"));
            }
            case "batch-verify" -> {
                evidence.put("ordinary", tasks.reconcile(tasks.restore("ordinary"), fleet, false));
                evidence.put("restricted", tasks.reconcile(tasks.restore("restricted"), fleet, false));
                evidence.put("workerIds", fleet);
            }
            default -> throw new IllegalArgumentException("Unknown Batch Checks phase");
        }
    }

    static String profile(String host) {
        return host.equals("lab2") ? "restricted" : host.startsWith("lab") ? "decoy" : "ordinary";
    }

    private Map<String, String> hostIds() throws Exception {
        var ids = new LinkedHashMap<String, String>();
        for (var alias : HOSTS) {
            var record = read(directory.resolve(alias + "-ready.json"));
            String id = record.get("workerId").getAsString();
            require(id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                    && group.equals(record.get("workerGroupId").getAsString())
                    && env("PROVIDER").equals(record.get("providerUserId").getAsString())
                    && profile(alias).equals(record.get("checkProfile").getAsString()), "Unexpected ready receipt for " + alias);
            ids.put(alias, id);
        }
        require(new HashSet<>(ids.values()).size() == HOSTS.size(), "Duplicate Host identity");
        return ids;
    }

    private static boolean matchesProfile(JsonObject worker, String alias) {
        return worker.has("workerProperties") && worker.get("workerProperties").isJsonObject()
                && JSON.toJsonTree(profile(alias)).equals(worker.getAsJsonObject("workerProperties").get("checkProfile"));
    }

    private void awaitNetwork(Map<String, String> hosts, boolean outage) throws InterruptedException {
        var ids = List.copyOf(hosts.values());
        var ops = observer.operations();
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        do {
            JsonObject preview = json(ops.runtimeWorkerPreview(group, 1000));
            var workers = preview.getAsJsonArray("workers");
            String adapter = null;
            boolean eligible = true;
            for (var entry : hosts.entrySet()) {
                var worker = find(workers, "workerId", entry.getValue());
                if (worker == null) {
                    eligible = false;
                    break;
                }
                require(group.equals(worker.get("workerGroupId").getAsString()), "Worker observed in another Group");
                if (separate) {
                    require(worker.getAsJsonObject("workerProperties").isEmpty()
                            && worker.getAsJsonObject("platformProperties").isEmpty(),
                            "Fleet observer received private properties");
                } else {
                    require(matchesProfile(worker, entry.getKey()), "Unexpected live registration profile");
                }
                String endpoint = worker.get("endpointManagerId").getAsString();
                if (adapter == null) adapter = endpoint;
                require(adapter.equals(endpoint), "Expected one Provider WebSocket endpoint manager");
            }
            if (eligible && adapter != null && expectedStates(ops, adapter, ids, hosts.get("lab2"), outage)) return;
            Thread.sleep(250);
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Provider connections or eligible HOT Worker identities did not converge");
    }

    private boolean expectedStates(RuntimeOperations ops, String adapter, List<String> ids, String lab2, boolean outage) {
        var net = json(ops.observeNetwork(adapter, ids, Duration.ofSeconds(5))).getAsJsonObject("statesByWorkerId");
        var hot = json(ops.observeScheduling(group, ids)).getAsJsonObject("statesByWorkerId");
        if (!net.keySet().equals(Set.copyOf(ids)) || !hot.keySet().equals(net.keySet())) return false;
        for (var id : ids) {
            if (outage && lab2.equals(id)) {
                if (!"disconnected".equals(net.get(id).getAsString())) return false;
            } else if (!"connected".equals(net.get(id).getAsString()) ||
                    !Set.of("held-hot", "hot-score-overdue").contains(hot.get(id).getAsString())) return false;
        }
        return true;
    }

    static JsonObject read(Path path) throws Exception {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }

    static void write(Path path, JsonObject object) throws Exception {
        Path tmp = Files.createTempFile(path.getParent(), ".checkpoint-", ".tmp");
        try {
            Files.writeString(tmp, JSON.toJson(object));
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(tmp); }
    }
}
