package com.xa.mass.batchchecks.proof;

import com.xa.mass.client.RuntimeClient;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.xa.mass.batchchecks.proof.ConfiguredCheckProof.*;
import static com.xa.mass.batchchecks.proof.ProofData.*;

/** The same task lifecycle and independent wire witnesses for every registration check in this proof. */
final class ConfiguredCheckExecution {
    enum Expected { MATCHED, UNMATCHED, FAILED }

    record Check(String id, String label, String group, long price, Map<String,Object> parameters, Map<String,List<String>> pinned) {
        static Check read(String id, Map<String,Object> document) {
            var entry = object(object(document.get("checks")).get(id));
            var parameters = entry.get("parameters");
            if (parameters == null) parameters = object(object(document.get("common")).get("typeDefaults")).get(TYPE);
            var input = object(object(object(entry.get("execution")).get("workerSelector")).get("input"));
            var pinned = new LinkedHashMap<String,List<String>>();
            input.forEach((name, value) -> pinned.put(name, array(value).stream().map(ProofData::text).toList()));
            String group = text(entry.get("workerGroupId"));
            require(binding(entry, group, pinned), "Check must use an installed registration/TargetPool binding");
            return new Check(id, text(entry.get("label")), group, com.xa.mass.client.BatchChecks.micros(text(entry.get("unitPricePoints"))), object(parameters), pinned);
        }
    }

    record Pending(String taskId, String requestId, Check check, String salt, Map<String,List<String>> target,
                   Map<String,Expected> seeds, List<String> messageIds, String debitRequestId) {}

    /** Old-check predictions under exactly the new task's salt and the same target Worker. */
    record Comparison(Check original, String targetWorker, Map<Expected,Expected> originalOutcomes) {
        boolean accepts(Expected intended, String salt, String seed) {
            var reference = originalOutcomes.get(intended);
            return reference == null || outcome(original.parameters, salt, targetWorker, seed) == reference;
        }

        Map<String,Object> evidence(Pending task) {
            var pairs = new LinkedHashMap<String,Object>();
            for (var pair : originalOutcomes.entrySet()) {
                var buckets = new java.util.ArrayList<Long>();
                task.seeds.forEach((seed, expected) -> {
                    if (expected == pair.getKey()) {
                        require(outcome(task.check.parameters, task.salt, targetWorker, seed) == expected
                                && outcome(original.parameters, task.salt, targetWorker, seed) == pair.getValue()
                                && expected != pair.getValue(), "Mixed task seed must distinguish the saved range settings");
                        buckets.add(SeedOracle.bucket("outcome", targetWorker, task.salt, seed, 1000));
                    }
                });
                require(!buckets.isEmpty(), "Missing differentiating outcome");
                pairs.put(pair.getKey().name(), Map.of("originalPrediction", pair.getValue().name(), "buckets", buckets));
            }
            return Map.of("taskId", task.taskId, "referenceCheckId", original.id, "targetWorker", targetWorker, "pairs", pairs);
        }
    }

    private final RuntimeClient operator;
    private final String owner;

    ConfiguredCheckExecution(RuntimeClient operator, String owner) {
        this.operator = operator;
        this.owner = owner;
    }

    Pending prepare(Check check, Map<String,List<String>> target, List<Expected> intents, Set<String> candidates) {
        return prepare(check, target, intents, candidates, null);
    }

    Pending prepare(Check check, Map<String,List<String>> target, List<Expected> intents, Set<String> candidates, Comparison comparison) {
        String requestId = UUID.randomUUID().toString();
        String task = operator.batchChecks().create(requestId, check.id, "CN", target);
        require(number(object(operator.operations().projectTaskStats("batch-checks", List.of(task)).get(task)).get("total")) == 0,
                "Created registration task is empty before import");
        var merged = new LinkedHashMap<>(check.pinned);
        target.forEach((dimension, values) -> require(merged.putIfAbsent(dimension, values) == null, "Duplicate target dimension"));
        var descriptor = object(operator.operations().projectTask("batch-checks", task).get("task"));
        var metadata = object(descriptor.get("metadata"));
        require(check.group.equals(descriptor.get("workerGroupId")) && refill(merged).equals(descriptor.get("refill"))
                && "CLOSE_WHEN_IDLE".equals(descriptor.get("idleDisposition"))
                && "3".equals(object(descriptor.get("config")).get("maxRetryTimes")), "Finite task, retry limit and actual refill");
        require(check.id.equals(metadata.get("checkId")) && check.label.equals(metadata.get("checkLabel"))
                && TYPE.equals(metadata.get("checkType")) && EVENT.equals(metadata.get("eventCode"))
                && owner.equals(metadata.get("userId")) && com.xa.mass.client.BatchChecks.points(check.price).equals(metadata.get("unitPricePoints"))
                && check.parameters.equals(parsed(metadata.get("contractParameters"))) && selector(merged).equals(parsed(metadata.get("workerSelector"))),
                "Task descriptor did not freeze the submitted check");
        if (!target.isEmpty()) require(target.equals(parsed(metadata.get("workerTarget"))), "Original task target snapshot");
        String salt = text(metadata.get("salt"));
        var seeds = selectSeeds(check.parameters, salt, intents, candidates, comparison);
        var ids = List.copyOf(SeedOracle.groups("phonenumber", List.copyOf(seeds.keySet()), 1).keySet());
        var receipt = operator.batchChecks().importSeeds(task, String.join("\n", seeds.keySet()));
        require(receipt.uniqueCount() == seeds.size() && receipt.itemCount() == ids.size() && receipt.addedCount() == ids.size(), "Persisted import counts");
        var quote = operator.batchChecks().quote(task);
        require(owner.equals(quote.userId()) && quote.unitPrice() == check.price && quote.seedCount() == seeds.size()
                && quote.itemCount() == ids.size() && quote.amount() == check.price * seeds.size(), "Operator's quote");
        String debit = UUID.randomUUID().toString();
        var approval = operator.batchChecks().approve(task, receipt.itemCount(), debit, quote.seedCount(), quote.amount());
        require("applied".equals(approval.get("status")), "First confirmed approval");
        return new Pending(task, requestId, check, salt, merged, seeds, ids, debit);
    }

    /** Choose inputs before dispatch. Every allowed executor must independently predict the intended outcome. */
    static Map<String,Expected> selectSeeds(Map<String,Object> parameters, String salt, List<Expected> intents, Set<String> candidates) {
        return selectSeeds(parameters, salt, intents, candidates, null);
    }

    static Map<String,Expected> selectSeeds(Map<String,Object> parameters, String salt, List<Expected> intents,
                                            Set<String> candidates, Comparison comparison) {
        require(!candidates.isEmpty(), "A predicted executor is required");
        var selected = new LinkedHashMap<String,Expected>();
        int cursor = 0;
        for (var intent : intents) {
            boolean found = false;
            while (++cursor <= 100_000) {
                String seed = "+86" + (13_800_000_000L + cursor);
                if (candidates.stream().allMatch(worker -> outcome(parameters, salt, worker, seed) == intent)
                        && (comparison == null || comparison.accepts(intent, salt, seed))) {
                    selected.put(seed, intent);
                    found = true;
                    break;
                }
            }
            require(found, "No fixture seed satisfied the selected Worker outcomes");
        }
        return selected;
    }

    static Expected outcome(Map<String,Object> parameters, String salt, String worker, String seed) {
        long bucket = SeedOracle.bucket("outcome", worker, salt, seed, 1000);
        var ranges = object(parameters.get("ranges"));
        if (contains(array(ranges.get("registered")), bucket)) return Expected.MATCHED;
        if (contains(array(ranges.get("unregistered")), bucket)) return Expected.UNMATCHED;
        require(contains(array(ranges.get("failed")), bucket), "Uncovered oracle bucket");
        return Expected.FAILED;
    }

    private static boolean contains(List<?> range, long value) { return number(range.get(0)) <= value && value < number(range.get(1)); }

    private static Map<String,Object> parsed(Object value) {
        return object(JSON.readValue(text(value), Map.class));
    }

    Map<String,Object> verify(Pending task, Set<String> eligible) throws Exception {
        var ops = operator.operations();
        // A technical failure may exhaust retries across the fixture's configured cooldown.
        var terminalRaw = new AtomicReference<Map<String,Object>>();
        awaitRead("finite task and all retained results", 150, () -> {
            if (!"terminal".equals(ops.projectTask("batch-checks", task.taskId).get("scoreBand"))) return false;
            var result = ops.previewResults(task.taskId);
            if (rows(result.get("results")).size() != task.seeds.size()) return false;
            terminalRaw.set(result);
            return true;
        });
        var raw = terminalRaw.get();
        var business = operator.batchChecks().results(task.taskId);
        require(business.keySet().equals(Set.of("taskId", "results", "truncated")) && task.taskId.equals(business.get("taskId"))
                && Boolean.FALSE.equals(raw.get("truncated")) && Boolean.FALSE.equals(business.get("truncated")), "Complete results for this task");
        var rawRows = byMessage(raw, task.messageIds);
        var businessRows = byMessage(business, task.messageIds);
        var states = ops.itemStates(task.taskId, task.messageIds);
        require(states.keySet().equals(Set.copyOf(task.messageIds)), "Complete Item states");
        var workers = new HashSet<String>();
        var itemOutcomes = new LinkedHashMap<String,String>();
        int i = 0;
        for (var seed : task.seeds.entrySet()) {
            String id = task.messageIds.get(i++);
            var row = rawRows.get(id);
            var item = object(row.get("item"));
            var payload = new LinkedHashMap<>(task.check.parameters);
            payload.put("number", seed.getKey());
            payload.put("salt", task.salt);
            require(EVENT.equals(item.get("eventCode")) && id.equals(item.get("messageId")) && selector(task.target).equals(item.get("workerSelector"))
                    && payload.equals(item.get("payload")), "Persisted Item event, selector and Handler input");
            var result = object(row.get("result"));
            var state = object(states.get(id));
            var answer = businessRows.get(id);
            String status = seed.getValue() == Expected.FAILED ? "failed" : "succeeded";
            require(status.equals(result.get("status")) && status.equals(answer.get("resultStatus"))
                    && "terminal".equals(state.get("band")) && status.equals(state.get("outcomeName"))
                    && seed.getKey().equals(answer.get("seed")) && !answer.containsKey("contentError"), "Independent raw and business result statuses");
            itemOutcomes.put(id, seed.getValue().name());
            if (seed.getValue() == Expected.FAILED) {
                require(result.get("opaqueResultPayload") == null && !answer.containsKey("matched") && !answer.containsKey("details"),
                        "Technical failure must not fabricate a valid answer");
                continue;
            }
            var content = parsed(result.get("opaqueResultPayload"));
            String worker = text(content.get("workerId"));
            require(eligible.contains(worker) && outcome(task.check.parameters, task.salt, worker, seed.getKey()) == seed.getValue(),
                    "Unexpected executor or registration verdict");
            var delayRange = array(task.check.parameters.get("delayMs"));
            long min = number(delayRange.getFirst());
            long delay = min + SeedOracle.bucket("delay", worker, task.salt, seed.getKey(), number(delayRange.getLast()) - min + 1);
            boolean matched = seed.getValue() == Expected.MATCHED;
            var details = Map.of("workerId", worker, "workerGroupId", task.check.group, "registered", matched, "simulatedDelayMillis", delay);
            var oracle = new LinkedHashMap<String,Object>(details);
            oracle.put("number", seed.getKey());
            require(oracle.equals(content) && details.equals(answer.get("details")) && Boolean.valueOf(matched).equals(answer.get("matched")),
                    "Actual Handler output, delay and interpreted answer differ from independent oracle");
            workers.add(worker);
        }
        long failures = task.seeds.values().stream().filter(v -> v == Expected.FAILED).count();
        var counts = object(ops.projectTaskStats("batch-checks", List.of(task.taskId)).get(task.taskId));
        var tags = object(counts.get("countsByTag"));
        long successes = 0;
        for (int tag = 6; tag <= 9; tag++) successes += number(tags.get(Integer.toString(tag)));
        require(number(counts.get("total")) == task.seeds.size() && number(tags.get("1")) == 0
                && number(tags.get("5")) == failures && successes == task.seeds.size() - failures, "Scheduling outcome counts");
        var exports = exports(task);
        var charge = operator.batchChecks().quote(task.taskId, task.debitRequestId);
        require("applied".equals(charge.requestStatus()) && task.debitRequestId.equals(charge.requestId())
                && charge.amount() == task.check.price * task.seeds.size(), "Settled original debit");
        var transaction = object(charge.transaction());
        var businessCharge = transaction;
        // The ledger owns its transaction ID. The quote above correlates the caller's approval request.
        require(number(transaction.get("sequence")) > 0 && owner.equals(transaction.get("userId"))
                && owner.equals(transaction.get("actorUserId")) && com.xa.mass.client.BatchChecks.points(charge.amount()).equals(transaction.get("amountPoints"))
                && new java.math.BigDecimal(text(transaction.get("balanceBeforePoints"))).subtract(java.math.BigDecimal.valueOf(charge.amount(),6))
                        .compareTo(new java.math.BigDecimal(text(transaction.get("balanceAfterPoints"))))==0
                && task.taskId.equals(businessCharge.get("taskId")) && task.check.id.equals(businessCharge.get("checkId"))
                && com.xa.mass.client.BatchChecks.micros(text(businessCharge.get("unitPricePoints"))) == task.check.price
                && number(businessCharge.get("quantity")) == task.seeds.size(), "Ledger debit for the executing check and operator");
        return Map.of("checkId", task.check.id, "taskId", task.taskId, "items", task.seeds.size(), "succeeded", successes,
                "failed", failures, "csvRows", exports, "unitPrice", task.check.price, "charged", charge.amount(),
                "actualSuccessfulWorkers", workers.stream().sorted().toList(), "itemOutcomes", itemOutcomes);
    }

    private Map<String,Integer> exports(Pending task) throws Exception {
        var counts = new LinkedHashMap<String,Integer>();
        for (String filter : List.of("all", "matched", "unmatched")) {
            var expected = new HashSet<String>();
            task.seeds.forEach((seed, verdict) -> {
                if (verdict != Expected.FAILED && (filter.equals("all") || filter.equals("matched") == (verdict == Expected.MATCHED))) expected.add(seed);
            });
            var csv = operator.batchChecks().export(task.taskId, filter);
            require(csv.count() == expected.size(), "CSV export header row count");
            counts.put(filter, expected.size());
            try (var parser = VectorProof.csv(csv.bytes())) {
                var iterator = parser.iterator();
                require(iterator.hasNext() && iterator.next().toList().equals(List.of("种子", "判定", "检查类型", "执行配置", "地区", "注册状态")),
                        "Registration CSV columns");
                while (iterator.hasNext()) {
                    var row = iterator.next().toList();
                    require(row.getFirst().startsWith("'+"), "Registration CSV must protect the leading plus in phone numbers");
                    String seed = row.getFirst().substring(1);
                    require(expected.remove(seed), "Unexpected or repeated CSV seed");
                    boolean matched = task.seeds.get(seed) == Expected.MATCHED;
                    require(row.subList(1, row.size()).equals(List.of(matched ? "满足" : "不满足", "模拟注册", task.check.label,
                            "CN", matched ? "已注册" : "未注册")), "CSV answer, configuration label and country");
                }
                require(expected.isEmpty(), "Missing expected CSV seeds");
            }
        }
        return counts;
    }

    private static Map<String,Map<String,Object>> byMessage(Map<String,Object> response, List<String> ids) {
        var indexed = new LinkedHashMap<String,Map<String,Object>>();
        for (var row : rows(response.get("results"))) require(indexed.put(text(row.get("messageId")), row) == null, "Duplicate result identity");
        require(indexed.keySet().equals(Set.copyOf(ids)), "Results for all imported identities");
        return indexed;
    }
}
