package com.xa.mass.batchchecks.proof;

import static com.xa.mass.batchchecks.proof.ProofSupport.*;
import static com.xa.mass.batchchecks.proof.TemplateFixture.*;
import com.xa.mass.workerdelivery.json.Jsons;
import java.util.*;

/** HTTP finite-task use cases and independent Result/CSV assertions for this workload. */
final class TemplateTasks {
    private final TemplateProofMain proof;
    private final ProofHttp api;
    long spent;
    record Task(String id, Check check, List<String> seeds, Map<String,Object> target,
                Map<String,List<String>> groups, Map<String,Object> metadata, Map<String,Object> approval,
                Map<String,Object> evidence, Map<String,String> csvHashes, Map<String,String> rawHashes,
                Map<String,String> exportPayloadHashes) { }
    final List<Task> mainTasks = new ArrayList<>();
    TemplateTasks(TemplateProofMain proof) { this.proof = proof; api = proof.user; }
    Map<String,Object> detail(String id) throws Exception { return api.get("/api/v1/projects/batch-checks/tasks/" + id); }

    Task create(String checkId, List<String> seeds, Map<String,Object> target, boolean duplicate) throws Exception {
        Check check = checks().stream().filter(c -> c.id().equals(checkId)).findFirst().orElseThrow();
        var request = new LinkedHashMap<String,Object>();
        request.put("requestId", UUID.randomUUID().toString()); request.put("checkId", checkId);
        if (check.event().equals(REGISTRATION)) request.put("country", "CN");
        if (!target.isEmpty()) request.put("workerTarget", target);
        String id = text(api.post("/api/v1/batch-checks/tasks", request, true).get("taskId"));
        var groups = TemplateOracle.groups(check.event().equals(MD5) ? "text" : "phonenumber", seeds, check.size());
        var evidence = new LinkedHashMap<String,Object>();
        evidence.putAll(Map.of("taskId", id, "requestId", request.get("requestId"), "checkId", checkId,
                "seeds", seeds.size(), "items", groups.size(), "seedSetSha256", hash(seeds)));
        proof.taskEvidence.add(evidence);
        var descriptor = object(detail(id).get("task"));
        var expected = check.execution(proof.pool, proof.function, target);
        var metadata = object(descriptor.get("metadata"));
        require(proof.group.equals(descriptor.get("workerGroupId")) && equal(descriptor.get("refill"), expected.get("refill")), "saved-group-refill");
        require("1001".equals(metadata.get("userId")) && check.event().equals(metadata.get("eventCode"))
                && Integer.parseInt(text(metadata.get("seedsPerItem"))) == check.size(), "saved-owner-event-group-size");
        require(equal(Jsons.parseObject(text(metadata.get("workerSelector"))), expected.get("workerSelector")), "saved-query");
        long started = System.nanoTime();
        String path = "/api/v1/batch-checks/tasks/" + id + "/seeds:import";
        var receipt = api.importSeeds(path, seeds);
        require(number(receipt.get("uniqueCount")) == seeds.size() && number(receipt.get("itemCount")) == groups.size()
                && number(receipt.get("addedCount")) == groups.size(), "import-counts");
        // Audit every persisted input BEFORE approval, not just the bounded result preview.
        var ids = new ArrayList<>(groups.keySet());
        for (int offset = 0; offset < ids.size(); offset += 100) {
            var batch = ids.subList(offset, Math.min(offset + 100, ids.size()));
            var before = proof.audit.items(id, batch);
            require(before.keySet().equals(new HashSet<>(batch)), "missing-persisted-input");
            for (String identity : batch) {
                var item = before.get(identity);
                require(check.event().equals(item.get("eventCode")) && equal(item.get("workerSelector"), expected.get("workerSelector")), "item-dispatch-contract");
                if (check.event().equals(MD5)) require(equal(item.get("payload"), Map.of("values", groups.get(identity))), "md5-item-payload");
                else require(groups.get(identity).getFirst().equals(object(item.get("payload")).get("number")), "registration-item-seed");
            }
        }
        String inputsBefore = inputHash(id, ids);
        if (duplicate) {
            var repeated = api.importSeeds(path, seeds);
            require(number(repeated.get("addedCount")) == 0 && number(repeated.get("existingCount")) == groups.size(), "repeat-import-counts");
            require(inputsBefore.equals(inputHash(id, ids)), "repeat-import-refreshed-existing-input");
        }
        evidence.put("importSeconds", (System.nanoTime() - started) / 1e9);
        evidence.put("inputSha256", inputsBefore);
        var quote = api.get("/api/v1/batch-checks/tasks/" + id + "/credits");
        require(number(quote.get("seedCount")) == seeds.size() && number(quote.get("amount")) == seeds.size()
                && number(quote.get("unitPrice")) == 1, "quote-independent-seed-count");
        var approval = Map.<String,Object>of("expectedItemCount", groups.size(), "credits", Map.of(
                "requestId", UUID.randomUUID().toString(), "expectedSeedCount", seeds.size(), "expectedAmount", seeds.size()));
        return new Task(id, check, seeds, target, groups, metadata, approval, evidence, new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
    }
    private String inputHash(String id, List<String> ids) {
        var hashes = new TreeMap<String,String>();
        for (int offset = 0; offset < ids.size(); offset += 100)
            proof.audit.items(id, ids.subList(offset, Math.min(offset + 100, ids.size()))).forEach((key, value) -> hashes.put(key, hash(value)));
        return hash(hashes);
    }
    void approve(Task task, boolean repeat) throws Exception {
        task.evidence.put("approvedAtNanos", System.nanoTime());
        api.post("/api/v1/tasks/" + task.id + "/approve", task.approval, true); spent += task.seeds.size();
        if (repeat) api.post("/api/v1/tasks/" + task.id + "/approve", task.approval, true);
        require(number(api.get("/api/v1/users/1001/credits").get("balance")) == 10000 - spent, "credit-debit");
    }
    void settle(Task... tasks) throws Exception {
        var ids = Arrays.stream(tasks).map(Task::id).toList();
        var stats = proof.until(() -> {
            var current = api.post("/api/v1/projects/batch-checks/tasks:stats", ids, false);
            proof.progress(current);
            for (String id : ids) if (!"terminal".equals(detail(id).get("scoreBand"))) return null;
            return current;
        }, "task-terminal");
        for (Task task : tasks) {
            var counts = object(stats.get(task.id));
            require(number(counts.get("total")) == task.groups.size() && number(object(counts.get("countsByTag")).get("1")) == 0, "terminal-item-counts");
            task.evidence.put("executionSeconds", (System.nanoTime() - number(task.evidence.get("approvedAtNanos"))) / 1e9);
        }
    }
    void pending(Task task) throws Exception {
        var stats = object(api.post("/api/v1/projects/batch-checks/tasks:stats", List.of(task.id), false).get(task.id));
        require(!"terminal".equals(detail(task.id).get("scoreBand")) && number(object(stats.get("countsByTag")).get("1")) == 1
                && array(api.get("/api/v1/batch-checks/tasks/" + task.id + "/results").get("results")).isEmpty(), "blocked-task-produced-result");
    }
    private String exportPath(Task task, String selection, String history, boolean raw) {
        return "/api/v1/" + (history == null ? "" : "storage/") + (raw ? "" : "batch-checks/")
                + "tasks/" + (history == null ? task.id : history) + "/results:export" + (raw ? "" : "?filter=" + selection);
    }
    List<List<String>> csv(Task task, String selection, String history) throws Exception {
        var response = api.export(exportPath(task, selection, history, false));
        var rows = TemplateOracle.csv(response.body());
        require(response.headers().firstValueAsLong("X-Export-Count").orElseThrow() == rows.size() - 1, "csv-header-count");
        return rows;
    }
    String jsonlHash(Task task, String history) throws Exception {
        var rows = api.export(exportPath(task, null, history, true)).body().lines().filter(s -> !s.isBlank())
                .map(Jsons::parseObject).toList();
        var exported = new TreeMap<String,String>();
        for (var row : rows) require(exported.put(text(row.get("messageId")), hash(text(row.get("opaqueResultPayload")))) == null, "duplicate-raw-export-identity");
        require(exported.equals(task.exportPayloadHashes), "raw-export-identity-or-content");
        // Archive/export source order is irrelevant; all raw row identities and contents must survive.
        return hash(rows.stream().map(ProofSupport::hash).sorted().toList());
    }
    Map<String,Object> verify(Task task, boolean failed, String expectedWorker) throws Exception {
        var ids = new ArrayList<>(task.groups.keySet());
        var expected = new LinkedHashMap<String,TemplateOracle.Answer>();
        var executors = new TreeMap<String,Integer>();
        for (int offset = 0; offset < ids.size(); offset += 100) {
            var batch = ids.subList(offset, Math.min(offset + 100, ids.size()));
            var raw = api.post("/api/v1/tasks/" + task.id + "/results:load", batch, false);
            var states = api.post("/api/v1/tasks/" + task.id + "/items:states", batch, false);
            require(raw.keySet().equals(new HashSet<>(batch)) && states.keySet().equals(raw.keySet()), "missing-result-state");
            for (String identity : batch) {
                var state = object(states.get(identity)); long tag = number(state.get("tag"));
                require("terminal".equals(state.get("band")) && (failed ? tag == 5 : tag >= 6 && tag <= 9), "item-terminal-outcome");
                var result = object(raw.get(identity)); task.rawHashes.put(identity, hash(result));
                require((failed ? "failed" : "succeeded").equals(result.get("status")), "raw-result-status");
                if (failed) continue;
                task.exportPayloadHashes.put(identity, hash(text(result.get("opaqueResultPayload"))));
                var content = Jsons.parseObject(text(result.get("opaqueResultPayload")));
                var seeds = task.groups.get(identity);
                if (task.check.event().equals(MD5)) {
                    var answers = array(content.get("results")); require(answers.size() == seeds.size(), "md5-group-count");
                    for (int i = 0; i < seeds.size(); i++) expected.put(seeds.get(i), TemplateOracle.md5(seeds.get(i), object(answers.get(i))));
                } else {
                    String seed = seeds.getFirst(), worker = text(content.get("workerId"));
                    require(seed.equals(content.get("number")) && proof.group.equals(content.get("workerGroupId")), "registration-correlation");
                    var cohort = proof.workers.get(worker); require(cohort != null, "unknown-executor");
                    var target = object(object(task.check.execution(proof.pool, proof.function, task.target).get("workerSelector")).get("input"));
                    require(array(target.get("country")).contains(cohort.country()) && array(target.get("device")).contains(cohort.device()), "wrong-executor-cohort");
                    if (expectedWorker != null) require(expectedWorker.equals(worker), "wrong-probe-executor");
                    executors.merge(worker, 1, Integer::sum);
                    expected.put(seed, TemplateOracle.registration(worker, text(task.metadata.get("salt")), seed, task.check.parameters(), content));
                }
            }
        }
        var preview = api.get("/api/v1/batch-checks/tasks/" + task.id + "/results");
        require(array(preview.get("results")).size() <= 100 && (task.seeds.size() <= 100 || Boolean.TRUE.equals(preview.get("truncated"))), "preview-bound");
        for (var value : array(preview.get("results"))) {
            var row = object(value);
            if (failed) require(!row.containsKey("matched") && "failed".equals(row.get("resultStatus")), "failed-business-answer");
            else require(expected.containsKey(text(row.get("seed"))) && Objects.equals(row.get("matched"), expected.get(text(row.get("seed"))).matched()), "scenario-answer");
        }
        for (String selection : List.of("all", "matched", "unmatched")) {
            var rows = csv(task, selection, null);
            var selected = new HashSet<String>();
            expected.forEach((seed, answer) -> { if (selection.equals("all") || answer.matched() == selection.equals("matched")) selected.add(seed); });
            require(rows.size() - 1 == selected.size(), "csv-full-count");
            for (var row : rows.subList(1, rows.size())) {
                String seed = row.getFirst().replaceFirst("^'", "");
                require(selected.remove(seed), "csv-missing-or-duplicate-seed");
                var answer = expected.get(seed);
                require(row.get(1).equals(answer.matched() ? "满足" : "不满足") && row.getLast().equals(answer.detail()), "csv-answer");
            }
            require(selected.isEmpty(), "csv-omitted-seeds");
            task.csvHashes.put(selection, TemplateOracle.csvHash(rows));
        }
        // Failed execution never enters successful raw exports either.
        String jsonl = failed ? hash(List.of()) : jsonlHash(task, null);
        if (failed) require(api.export(exportPath(task, null, null, true)).body().isBlank(), "failed-success-export");
        task.evidence.remove("approvedAtNanos");
        task.evidence.putAll(Map.of("csvHashes", task.csvHashes, "rawResultsSha256", hash(task.rawHashes),
                "itemIdentitiesSha256", hash(ids), "validAnswers", expected.size(), "registrationExecutors", executors, "jsonlHash", jsonl));
        return task.evidence;
    }
    void archive() throws Exception {
        var evidence = new ArrayList<Map<String,Object>>();
        for (var task : mainTasks) {
            var retention = object(proof.admin.post("/api/v1/tasks/" + task.id + "/retention:run", Map.of(), true).get("retention"));
            require("RELEASED".equals(retention.get("phase")), "history-not-released");
            String history = text(retention.get("historyId"));
            require(proof.audit.payloadsReleased(task.id), "runtime-payloads-retained");
            var stored = api.get("/api/v1/storage/tasks/" + history);
            require(number(stored.get("itemRows")) == task.groups.size() && number(stored.get("resultRows")) == task.groups.size(), "history-counts");
            for (var entry : task.csvHashes.entrySet()) require(entry.getValue().equals(TemplateOracle.csvHash(csv(task, entry.getKey(), history))), "history-csv-changed");
            require(task.evidence.get("jsonlHash").equals(jsonlHash(task, history)), "history-jsonl-changed");
            var preview = api.get("/api/v1/storage/batch-checks/tasks/" + history + "/results");
            require(array(preview.get("results")).size() <= 100 && Boolean.TRUE.equals(preview.get("truncated")), "history-preview-bound");
            evidence.add(Map.of("taskId", task.id, "historyId", history, "itemRows", stored.get("itemRows"),
                    "resultRows", stored.get("resultRows"), "csvHashes", task.csvHashes, "jsonlHash", task.evidence.get("jsonlHash")));
        }
        proof.complete(Map.of("tasks", evidence, "totalDebit", spent));
    }
}
