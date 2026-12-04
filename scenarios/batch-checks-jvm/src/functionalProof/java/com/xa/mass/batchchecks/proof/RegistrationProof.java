package com.xa.mass.batchchecks.proof;

import com.xa.mass.client.RuntimeClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.xa.mass.batchchecks.proof.ConfiguredCheckExecution.*;
import static com.xa.mass.batchchecks.proof.ConfiguredCheckExecution.Expected.*;
import static com.xa.mass.batchchecks.proof.ProofData.*;

final class RegistrationProof {
    private static final Map<String,String> SHIPPED_GROUPS = Map.of(
            "app-a-registration", "app-a-sim", "app-b-registration", "app-b-sim",
            "original-carrier", "demo-sim", "uint32-prime", "demo-sim", "md5-prefix", "demo-sim");

    private RegistrationProof() {}

    static Map<String,Object> run(RuntimeClient admin, RuntimeClient operator, Map<String,Object> config,
                                  List<Map<String,Object>> inventory) throws Exception {
        var catalog = operator.batchChecks().catalog();
        require("batch-checks".equals(catalog.get("projectId")), "Shipped Catalog project");
        var groups = rows(catalog.get("checks")).stream().collect(Collectors.toMap(
                row -> text(row.get("checkId")), row -> text(row.get("workerGroupId"))));
        require(groups.equals(SHIPPED_GROUPS), "Shipped Catalog check and Group bindings");
        var appA = rows(catalog.get("checks")).stream().filter(row -> "app-a-registration".equals(row.get("checkId")))
                .findFirst().orElseThrow();
        require(rows(appA.get("targetDimensions")).equals(List.of(
                Map.of("name", "country", "source", "worker", "propertyKey", "country", "required", true),
                Map.of("name", "device", "source", "worker", "propertyKey", "device", "required", true))),
                "Operator Catalog must expose both unpinned app-a Worker dimensions in declaration order");

        var a = Check.read("app-a-registration", config);
        var b = Check.read("app-b-registration", config);
        require("app-a-sim".equals(a.group()) && "app-b-sim".equals(b.group()), "App A/B configuration");
        var workers = new HashMap<String,Set<String>>();
        for (var check : List.of(a, b)) {
            var ids = inventory.stream().filter(row -> check.group().equals(row.get("workerGroupId"))
                            && row.get("workerId") instanceof String id && !id.isBlank())
                    .map(row -> text(row.get("workerId"))).collect(Collectors.toSet());
            require(ids.size() == 3, "Three actual configured Simulator Workers per App");
            String app = check.id().replace("-registration", "");
            awaitRead("published " + check.group() + " Worker facts", 15, () ->
                    rows(admin.operations().runtimeWorkerPreview(check.group(), 100, Duration.ofSeconds(4)).get("workers"))
                            .stream().filter(row -> app.equals(object(row.get("workerProperties")).get("application")))
                            .map(row -> row.get("workerId")).collect(Collectors.toSet()).containsAll(ids));
            workers.put(check.group(), ids);
        }
        String owner = operator.me().userId();
        var execution = new ConfiguredCheckExecution(operator, owner);
        // Submit both independent Tasks in each Group before waiting for any of their results.
        var pending = List.of(execution.prepare(a, Map.of(), List.of(MATCHED), workers.get(a.group())),
                execution.prepare(b, Map.of(), List.of(FAILED), workers.get(b.group())),
                execution.prepare(a, Map.of(), List.of(UNMATCHED), workers.get(a.group())),
                execution.prepare(b, Map.of(), List.of(MATCHED), workers.get(b.group())));
        var taskIds = pending.stream().map(Pending::taskId).collect(Collectors.toSet());
        require(taskIds.size() == 4 && pending.stream().map(Pending::requestId).distinct().count() == 4, "Independent task and request identities");
        var evidence = new ArrayList<Map<String,Object>>();
        for (var task : pending) {
            require(task.taskId().equals(operator.batchChecks().create(task.requestId(), task.check().id(), "CN", Map.of())),
                    "Replaying an accepted creation changed its identity");
            evidence.add(execution.verify(task, workers.get(task.check().group())));
        }
        var listed = new HashSet<String>();
        for (var row : rows(operator.operations().projectTasks("batch-checks", 100).get("tasks"))) {
            String id = text(row.get("taskId"));
            if (taskIds.contains(id)) {
                require(owner.equals(object(object(row.get("task")).get("metadata")).get("userId")), "Project directory creator");
                listed.add(id);
            }
        }
        require(listed.equals(taskIds), "Project directory lost a peer");
        return Map.of("tasks", evidence, "uniqueRequests", 4, "idempotentSubmission", true, "groupIsolation", true,
                "creatorRetained", true, "appWorkers", workers.values().stream().mapToInt(Set::size).sum());
    }
}
