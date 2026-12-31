package com.xa.mass.batchchecks.proof;

import com.xa.mass.client.RuntimeApiException;
import com.xa.mass.client.RuntimeClient;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.xa.mass.batchchecks.proof.ProofData.*;
import static com.xa.mass.batchchecks.proof.ConfiguredCheckExecution.Expected.*;

/** Exercises two configurations on either side of a restart owned by the Preview launcher. */
public final class ConfiguredCheckProof {
    static final String BASELINE = "app-a-registration";
    static final String GROUP = "app-a-sim";
    static final String EVENT = "extension.worker.app.registration.check";
    static final String TYPE = "simulated-registration-v1";
    private static final Map<String,Object> PARAMETERS = Map.of("ranges", Map.of("registered", List.of(0L, 350L),
            "unregistered", List.of(350L, 750L), "failed", List.of(750L, 1000L)), "delayMs", List.of(13L, 23L));

    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("Expected phase, Runtime, Lab, handoff path and evidence path");
        URI runtime = URI.create(args[1]);
        Path handoff = Path.of(args[3]);
        try (var admin = new RuntimeClient(runtime, System.getenv("XA_BATCH_PROOF_ADMIN_KEY"), Duration.ofSeconds(6));
             var operator = new RuntimeClient(runtime, System.getenv("XA_BATCH_PROOF_OPERATOR_KEY"), Duration.ofSeconds(6))) {
            var user = operator.me();
            require(user.permissions().contains("batch-checks.tasks") && !user.permissions().contains("platform.manage"), "Expected the operator identity");
            Map<String,Object> evidence;
            if ("vectors".equals(args[0])) {
                evidence = FunctionalProof.vectors(new VectorProof(operator)::run);
            } else {
                var adminIdentity = admin.me();
                require(adminIdentity.permissions().contains("platform.manage") && !adminIdentity.userId().equals(user.userId()), "Expected a distinct administrator");
                evidence = switch (args[0]) {
                    case "configure" -> configure(admin, operator, user.userId(), handoff, URI.create(args[2]));
                    case "execute" -> execute(admin, operator, user.userId(), handoff, URI.create(args[2]));
                    default -> throw new IllegalArgumentException("Unknown proof phase");
                };
            }
            Files.writeString(Path.of(args[4]), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(evidence));
            require(Boolean.TRUE.equals(evidence.get("passed")), "Batch Checks phase failed; see its per-check evidence");
        }
    }

    private static Map<String,Object> configure(RuntimeClient admin, RuntimeClient operator, String owner, Path handoff, URI lab) throws Exception {
        // Both independent workloads use this one account even if a later configuration assertion fails.
        admin.operations().adjustCredits(owner, UUID.randomUUID().toString(), 500, "Batch Checks acceptance fixture");
        var before = admin.batchChecks().configuration();
        var saved = object(before.get("saved"));
        require(Boolean.FALSE.equals(before.get("restartRequired")) && saved.equals(before.get("effective")), "Fresh effective configuration");
        String oldFingerprint = text(saved.get("fingerprint"));
        var document = object(saved.get("configuration"));
        String id = "ci-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        var oldIds = Set.copyOf(object(document.get("checks")).keySet());
        require(!oldIds.contains(id) && oldIds.equals(catalog(operator).keySet()), "Initial Catalog and persisted entries");
        var fleet = fleet(admin, lab);
        var selected = intersection(fleet);
        var next = addCheck(document, id, selected.country);
        var updated = admin.batchChecks().saveConfiguration(oldFingerprint, next);
        var persisted = object(updated.get("saved"));
        String newFingerprint = text(persisted.get("fingerprint"));
        require(!newFingerprint.equals(oldFingerprint) && Boolean.TRUE.equals(updated.get("restartRequired"))
                && next.equals(persisted.get("configuration")) && saved.equals(updated.get("effective")), "Save affected only pending configuration");
        require(oldIds.equals(catalog(operator).keySet()), "Pending check absent from running Catalog");
        try {
            admin.batchChecks().saveConfiguration(oldFingerprint, document);
            throw new IllegalStateException("Stale fingerprint replaced the new document");
        } catch (RuntimeApiException rejected) {
            require(rejected.status() == 409 && persisted.equals(admin.batchChecks().configuration().get("saved")), "Stale PUT preserves new check");
        }
        try {
            admin.batchChecks().activateConfiguration(oldFingerprint);
            throw new IllegalStateException("Stale fingerprint activated configuration");
        } catch (RuntimeApiException rejected) {
            require(rejected.status() == 409 && saved.equals(admin.batchChecks().configuration().get("effective")),
                    "Stale activation preserves running effective configuration");
        }
        try {
            operator.batchChecks().create("before-" + id, id, "CN", Map.of());
            throw new IllegalStateException("Pending check accepted before activation");
        } catch (RuntimeApiException rejected) {
            require(rejected.status() == 400, "Unactivated check rejection");
        }
        // Fail-safe hot activation: an undeclared event must be rejected with 400 and leave effective/catalog intact
        var broken = withEvent(next, id, "extension.worker.undeclared.proof");
        var brokenSaved = admin.batchChecks().saveConfiguration(newFingerprint, broken);
        String brokenFingerprint = text(object(brokenSaved.get("saved")).get("fingerprint"));
        try {
            admin.batchChecks().activateConfiguration(brokenFingerprint);
            throw new IllegalStateException("Unsatisfied host dependency was hot-activated");
        } catch (RuntimeApiException rejected) {
            require(rejected.status() == 400
                            && "ACTIVATION_DEPENDENCY_UNSATISFIED".equals(rejected.details().get("errorCode"))
                            && saved.equals(admin.batchChecks().configuration().get("effective"))
                            && oldIds.equals(catalog(operator).keySet()),
                    "Unsatisfied dependency rejected with 400 without mutating effective or Catalog");
        }
        // Baseline proves the original 5 shipped checks remain intact while pending/rejected saves are on disk
        var baseline = FunctionalProof.baseline(admin, operator, lab);
        // Restore valid check and hot-activate WITHOUT restarting Server
        var restored = admin.batchChecks().saveConfiguration(brokenFingerprint, next);
        require(newFingerprint.equals(text(object(restored.get("saved")).get("fingerprint"))),
                "Restoring valid configuration produces the exact target fingerprint");
        var activated = admin.batchChecks().activateConfiguration(newFingerprint);
        require(Boolean.FALSE.equals(activated.get("restartRequired"))
                        && object(activated.get("saved")).equals(activated.get("effective"))
                        && newFingerprint.equals(text(object(activated.get("effective")).get("fingerprint"))),
                "Hot activation updated effective configuration without Server restart");
        var expectedIds = new HashSet<>(oldIds);
        expectedIds.add(id);
        var hotCatalog = catalog(operator);
        require(expectedIds.equals(hotCatalog.keySet())
                        && binding(hotCatalog.get(id), Map.of("country", List.of(selected.country))),
                "Hot-activated check immediately visible in Catalog");
        var alternateCountry = fleet.stream().map(Worker::country)
                .filter(c -> !c.equals(selected.country)).findFirst().orElseThrow();
        try {
            operator.batchChecks().create("hot-forbidden-" + id, id, "CN", Map.of("country", List.of(alternateCountry)));
            throw new IllegalStateException("Hot-activated task overrode a capability-pinned dimension");
        } catch (RuntimeApiException rejected) {
            require(rejected.status() == 400, "Hot-activated pinned dimension override rejected");
        }
        var hotExecution = new ConfiguredCheckExecution(operator, owner);
        var hotCheck = ConfiguredCheckExecution.Check.read(id, next);
        var hotPending = hotExecution.prepare(hotCheck, Map.of("device", List.of(selected.device)),
                List.of(MATCHED), Set.of(selected.id));
        var hotVerified = hotExecution.verify(hotPending, Set.of(selected.id));
        var state = Map.of("checkId", id, "oldFingerprint", oldFingerprint, "newFingerprint", newFingerprint,
                "oldCheckIds", oldIds.stream().sorted().toList(), "operatorId", owner,
                "selected", selected.id, "fleet", fleet.stream().map(Worker::id).sorted().toList(), "country", selected.country, "device", selected.device);
        Files.writeString(handoff, JSON.writeValueAsString(state));
        return Map.ofEntries(
                Map.entry("phase", "configure"), Map.entry("passed", true), Map.entry("checkId", id),
                Map.entry("oldFingerprint", oldFingerprint), Map.entry("newFingerprint", newFingerprint),
                Map.entry("existingChecks", oldIds.size()), Map.entry("pendingCheckRejected", true),
                Map.entry("staleSaveStatus", 409), Map.entry("staleActivateStatus", 409),
                Map.entry("unsatisfiedDependencyStatus", 400), Map.entry("hotActivated", true),
                Map.entry("hotExecutedCheck", hotVerified), Map.entry("baseline", baseline));
    }

    static Map<String,Object> withEvent(Map<String,Object> original, String id, String eventCode) {
        var copy = object(JSON.readValue(JSON.writeValueAsBytes(original), Map.class));
        var check = object(object(copy.get("checks")).get(id));
        object(check.get("execution")).put("eventCode", eventCode);
        return copy;
    }

    static Map<String,Object> addCheck(Map<String,Object> original, String id, String country) {
        // Round-trip the whole JSON document so editing the copy cannot mutate either source snapshot.
        var next = object(JSON.readValue(JSON.writeValueAsBytes(original), Map.class));
        var checks = object(next.get("checks"));
        require(!checks.containsKey(id), "New check ID collides with an existing check");
        var existing = object(checks.get(BASELINE));
        require(binding(existing, Map.of()), "Baseline must use the installed registration Handler and TargetPool");
        var added = new LinkedHashMap<>(existing);
        var execution = new LinkedHashMap<>(object(existing.get("execution")));
        var pinned = Map.of("country", List.of(country));
        execution.put("refill", refill(pinned));
        execution.put("workerSelector", selector(pinned));
        added.put("execution", execution);
        added.put("label", "CI " + id);
        added.put("parameters", PARAMETERS);
        added.put("unitPricePoints", com.xa.mass.client.BatchChecks.points(com.xa.mass.client.BatchChecks.micros(text(existing.get("unitPricePoints"))) + 2));
        checks.put(id, added);
        return next;
    }

    static List<Map<String,Object>> refill(Map<String, List<String>> target) {
        return List.of(Map.of("poolName", "batch-check-target", "target", target, "count", 100L));
    }

    static Map<String,Object> selector(Map<String, List<String>> target) {
        return Map.of("executorName", "worker.batch-check.target", "input", target);
    }

    static boolean binding(Map<String,Object> entry, Map<String,List<String>> target) {
        return binding(entry, GROUP, target);
    }

    static boolean binding(Map<String,Object> entry, String group, Map<String,List<String>> target) {
        var execution = object(entry.get("execution"));
        return group.equals(entry.get("workerGroupId")) && TYPE.equals(entry.get("checkType")) && EVENT.equals(execution.get("eventCode"))
                && refill(target).equals(execution.get("refill")) && selector(target).equals(execution.get("workerSelector"))
                && number(execution.get("seedsPerItem")) == 1;
    }

    private static Map<String,Map<String,Object>> catalog(RuntimeClient user) {
        return rows(user.batchChecks().catalog().get("checks")).stream().collect(Collectors.toMap(r -> text(r.get("checkId")), r -> r));
    }

    record Worker(String id, String country, String device) {}

    static Worker intersection(List<Worker> fleet) {
        require(fleet.size() == 3 && fleet.stream().map(Worker::id).distinct().count() == 3, "Three distinct Worker identities");
        var intersection = fleet.stream().filter(w ->
                fleet.stream().anyMatch(peer -> peer.country.equals(w.country) && !peer.device.equals(w.device))
                && fleet.stream().anyMatch(peer -> peer.device.equals(w.device) && !peer.country.equals(w.country))).toList();
        require(intersection.size() == 1, "One country/device intersection with two independent decoys");
        return intersection.getFirst();
    }

    private static List<Worker> fleet(RuntimeClient admin, URI lab) throws Exception {
        var installed = FunctionalProof.workers(lab).stream().filter(row -> GROUP.equals(row.get("workerGroupId"))
                && row.get("workerId") instanceof String s && !s.isBlank()).map(row -> text(row.get("workerId"))).collect(Collectors.toSet());
        require(installed.size() == 3, "Three existing registration Workers");
        var properties = new java.util.TreeMap<String,Worker>();
        awaitRead("published registration Worker dimensions", 15, () -> {
            properties.clear();
            for (var row : rows(admin.operations().runtimeWorkerPreview(GROUP, 100).get("workers"))) {
                String id = text(row.get("workerId"));
                var facts = object(row.get("workerProperties"));
                if (installed.contains(id) && "app-a".equals(facts.get("application"))
                        && facts.get("country") instanceof String country && facts.get("device") instanceof String device) {
                    properties.put(id, new Worker(id, country, device));
                }
            }
            return installed.equals(properties.keySet());
        });
        return List.copyOf(properties.values());
    }

    private static Map<String,Object> execute(RuntimeClient admin, RuntimeClient operator, String owner,
                                               Path handoff, URI lab) throws Exception {
        var state = object(JSON.readValue(Files.readString(handoff), Map.class));
        String id = text(state.get("checkId")), fingerprint = text(state.get("newFingerprint"));
        require(owner.equals(state.get("operatorId")), "Same operator after restart");
        var config = admin.batchChecks().configuration();
        var effective = object(config.get("effective"));
        require(Boolean.FALSE.equals(config.get("restartRequired")) && effective.equals(config.get("saved"))
                && fingerprint.equals(effective.get("fingerprint")), "Saved fingerprint active after restart");
        var document = object(effective.get("configuration"));
        var ids = new HashSet<>(array(state.get("oldCheckIds")).stream().map(ProofData::text).toList());
        require(ids.add(id), "Distinct check ID in handoff");
        var visible = catalog(operator);
        require(ids.equals(visible.keySet()) && ids.equals(object(document.get("checks")).keySet()), "Old and newly activated Catalog entries");
        var fleet = fleet(admin, lab);
        var selected = intersection(fleet);
        var alternateCountry = fleet.stream().map(Worker::country).filter(c -> !c.equals(selected.country)).findFirst().orElseThrow();
        require(selected.id.equals(state.get("selected")) && fleet.stream().map(Worker::id).sorted().toList().equals(state.get("fleet"))
                && selected.country.equals(state.get("country")) && selected.device.equals(state.get("device")), "Standing Worker identities and dimensions");
        var original = ConfiguredCheckExecution.Check.read(BASELINE, document);
        var added = ConfiguredCheckExecution.Check.read(id, document);
        require(binding(visible.get(id), Map.of("country", List.of(selected.country))) && binding(visible.get(BASELINE), Map.of()) && added.label().equals("CI " + id)
                && PARAMETERS.equals(added.parameters()) && added.price() == original.price() + 2, "Activated check binding and overrides");
        var existingTasks = operator.operations().projectTasks("batch-checks", 100);
        try {
            operator.batchChecks().create("forbidden-" + id, id, "CN", Map.of("country", List.of(alternateCountry)));
            throw new IllegalStateException("A task overrode a capability-pinned dimension");
        } catch (RuntimeApiException rejected) {
            require(rejected.status() == 400 && existingTasks.equals(operator.operations().projectTasks("batch-checks", 100)), "Rejected override created no Task");
        }
        var execution = new ConfiguredCheckExecution(operator, owner);
        var comparison = new ConfiguredCheckExecution.Comparison(original, selected.id, Map.of(UNMATCHED, MATCHED, FAILED, UNMATCHED));
        var restored = NoEligibleWorkerProof.run(lab, admin, execution, original, added, selected.id,
                selected.device, selected.country, comparison);
        var newTask = execution.verify(restored.task(), Set.of(selected.id));
        return Map.of("passed", true, "phase", "execute", "checkId", id, "activeFingerprint", fingerprint,
                "existingChecks", ids.size() - 1, "pinnedDimensionStatus", 400, "recovery", restored.interval(), "addedCheck", newTask,
                "rangeComparison", comparison.evidence(restored.task()));
    }
}
