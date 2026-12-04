package com.xa.mass.batchchecks.proof;

import com.xa.mass.client.RuntimeClient;
import com.xa.mass.client.RuntimeOperations;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.xa.mass.batchchecks.proof.ConfiguredCheckExecution.Expected.FAILED;
import static com.xa.mass.batchchecks.proof.ConfiguredCheckExecution.Expected.MATCHED;
import static com.xa.mass.batchchecks.proof.ConfiguredCheckExecution.Expected.UNMATCHED;
import static com.xa.mass.batchchecks.proof.ConfiguredCheckProof.GROUP;
import static com.xa.mass.batchchecks.proof.ProofData.*;

/** All Workers stay connected. Two old-check completions bound the interval without a matching tuple. */
final class NoEligibleWorkerProof {
    record Tuple(String country, String device) {
        Map<String,List<String>> selector() {
            return Map.of("country", List.of(country), "device", List.of(device));
        }
    }

    private NoEligibleWorkerProof() {}

    record Restored(ConfiguredCheckExecution.Pending task, Map<String,Object> interval) {}

    static Restored run(URI lab, RuntimeClient admin, ConfiguredCheckExecution execution,
            ConfiguredCheckExecution.Check baseline, ConfiguredCheckExecution.Check added,
            String workerId, String device, String country, ConfiguredCheckExecution.Comparison comparison) throws Exception {
        var operations = admin.operations();
        Map<String,Tuple> original = facts(operations);
        var target = new Tuple(country, device);
        require(original.size() == 3 && target.equals(original.get(workerId)), "Expected the observed three-Worker fixture");
        var countryOnly = sibling(original, target, true);
        var deviceOnly = sibling(original, target, false);
        var changed = new HashMap<>(original);
        var ineligible = new Tuple(country, "ci-unavailable");
        require(!original.containsValue(ineligible), "Expected an unused fixture device value");
        changed.put(workerId, ineligible);
        require(!changed.containsValue(target), "Removing this tuple must leave no eligible Worker");
        String labKey = FunctionalProof.workers(lab).stream()
                .filter(row -> GROUP.equals(row.get("workerGroupId")) && workerId.equals(row.get("workerId")))
                .map(row -> text(row.get("labWorkerKey"))).findFirst().orElseThrow();

        setDevice(lab, labKey, ineligible.device());
        awaitFacts(operations, changed);
        // Even a wrong executor would produce the selected outcomes. Routing is witnessed by the unchanged
        // Item states during both controls, then by the restored Worker's identity on successful Results.
        var pending = execution.prepare(added, Map.of("device", List.of(device)), List.of(MATCHED, UNMATCHED, FAILED),
                original.keySet(), comparison);
        awaitRead("new check reached normal dispatch", 30, () ->
                "running_visible".equals(operations.projectTask("batch-checks", pending.taskId()).get("scoreBand")));
        var initial = pendingState(operations, pending);
        var controls = new LinkedHashMap<String,Object>();
        for (Tuple tuple : List.of(countryOnly, deviceOnly)) {
            var candidates = changed.entrySet().stream().filter(e -> tuple.equals(e.getValue()))
                    .map(Map.Entry::getKey).collect(Collectors.toSet());
            require(candidates.size() == 1, "Each partial-match control must have a unique actual executor");
            var control = execution.prepare(baseline, tuple.selector(), List.of(MATCHED), candidates);
            var verified = execution.verify(control, candidates);
            controls.put(tuple.equals(countryOnly) ? "countryOnly" : "deviceOnly",
                    Map.of("taskId", control.taskId(), "checkId", baseline.id(), "target", tuple.selector(),
                            "actualSuccessfulWorkers", verified.get("actualSuccessfulWorkers")));
            require(initial.equals(pendingState(operations, pending)), "Blocked Items changed during a same-Pool control task");
        }
        awaitFacts(operations, changed);
        setDevice(lab, labKey, device);
        awaitFacts(operations, original);
        return new Restored(pending, Map.of("blockedTaskId", pending.taskId(), "blockedItemCount", pending.messageIds().size(),
                "blockedItemIds", pending.messageIds(),
                "completedControls", controls, "retainedPendingItemStates", true, "connectionsObservedInBothStates", true,
                "restoredTuple", target.selector()));
    }

    private static Tuple sibling(Map<String,Tuple> observed, Tuple target, boolean countryOnly) {
        var matches = observed.values().stream().filter(tuple -> countryOnly
                ? tuple.country().equals(target.country()) && !tuple.device().equals(target.device())
                : tuple.device().equals(target.device()) && !tuple.country().equals(target.country())).toList();
        require(matches.size() == 1, "Expected exactly one same-country and one same-device control");
        return matches.getFirst();
    }

    private static Map<String,Tuple> facts(RuntimeOperations operations) {
        var values = new HashMap<String,Tuple>();
        var reply = operations.runtimeWorkerPreview(GROUP, 100, Duration.ofSeconds(4));
        for (var row : rows(reply.get("workers"))) {
            var properties = object(row.get("workerProperties"));
            if (properties.get("country") instanceof String country && properties.get("device") instanceof String device) {
                values.put(text(row.get("workerId")), new Tuple(country, device));
            }
        }
        return values;
    }

    private static void awaitFacts(RuntimeOperations operations, Map<String,Tuple> expected) throws InterruptedException {
        var ids = List.copyOf(expected.keySet());
        awaitRead("Worker facts and connections observed", 30, () -> {
            if (!facts(operations).equals(expected)) return false;
            var network = object(operations.observeNetwork("products-websocket", ids, Duration.ofSeconds(4)).get("statesByWorkerId"));
            return ids.stream().allMatch(id -> "connected".equals(network.get(id)));
        });
    }

    private static Map<String,Object> pendingState(RuntimeOperations operations, ConfiguredCheckExecution.Pending pending) {
        var ids = pending.messageIds();
        var states = operations.itemStates(pending.taskId(), ids);
        var results = operations.loadResults(pending.taskId(), ids);
        requirePending(ids, states, results);
        return states;
    }

    static void requirePending(List<String> ids, Map<String,Object> states, Map<String,Object> results) {
        require(states.keySet().equals(Set.copyOf(ids)) && results.keySet().equals(states.keySet()), "Missing submitted Item");
        for (String id : ids) {
            var state = object(states.get(id));
            require("active".equals(state.get("band")) && number(state.get("tag")) == 1
                    && "not_observed".equals(object(results.get(id)).get("status")), "Mismatched Worker satisfied a blocked check");
        }
    }

    // Simulator-only device input. Application API credentials belong to the Runtime client.
    private static void setDevice(URI lab, String key, String device) throws Exception {
        String escaped = URLEncoder.encode(key, StandardCharsets.UTF_8).replace("+", "%20");
        URI endpoint = lab.resolve("/lab/v1/workers/" + GROUP + "/" + escaped + ":inputs");
        var body = Map.of("eventName", "properties.update", "payload", Map.of("device", device));
        try (var http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            require(response.statusCode() == 200, "Host did not accept device input");
            var receipt = object(JSON.readValue(response.body(), Map.class));
            require(Boolean.TRUE.equals(receipt.get("persisted")) && Boolean.TRUE.equals(receipt.get("sendAccepted")),
                    "Device update was not persisted and published");
        }
    }
}
