package com.xa.mass.distribution.canary;

import com.xa.mass.client.BatchChecks;
import com.xa.mass.client.CsvExport;
import com.xa.mass.client.RuntimeClient;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;

import static com.xa.mass.distribution.canary.CanaryData.*;
import static com.xa.mass.distribution.canary.StagingCanary.GROUP;

final class RegistrationCanary {
    static final String CHECK = "staging-target-registration";
    private static final String PROJECT = "batch-checks";
    private static final String TYPE = "simulated-registration-v1";
    static final String EVENT = "extension.worker.app.registration.check";
    static final String POOL = "staging-batch-target";
    static final String SELECTOR = "worker.staging.batch-target";
    static final Map<String,Object> PARAMETERS = Map.of("ranges",
            Map.of("registered", List.of(0L,500L), "unregistered", List.of(500L,1000L), "failed", List.of(1000L,1000L)),
            "delayMs", List.of(0L,0L));
    static final Target CN_WIFI = new Target("CN", "wifi");
    static final Target US_5G = new Target("US", "5g");
    static final List<Target> ALL_TARGETS = List.of(CN_WIFI, US_5G);
    private static final List<String> CSV_HEADER = List.of("种子", "判定", "检查类型", "执行配置", "地区", "注册状态");
    private final RuntimeClient client;
    private final StagingCanary canary;
    private final Map<String,Object> evidence = new LinkedHashMap<>();

    RegistrationCanary(RuntimeClient client, StagingCanary canary) {
        this.client = client;
        this.canary = canary;
    }

    record Target(String country, String network) {
        Map<String,List<String>> filter() { return Map.of("country", List.of(country), "networkType", List.of(network)); }
        Target opposite() { return equals(CN_WIFI) ? US_5G : CN_WIFI; }
    }
    static Target hourlyTarget(Instant now) {
        long hour = Math.floorDiv(now.getEpochSecond(), 3600);
        String pair = CHECK + "/" + Math.floorDiv(hour, 2);
        int first = digest("SHA-256").digest(pair.getBytes(StandardCharsets.UTF_8))[0] & 1;
        return (first ^ Math.floorMod(hour, 2)) == 0 ? CN_WIFI : US_5G;
    }

    static Map<String,Object> registrationPayload(String number, String salt) {
        return Map.of("number", number, "salt", salt,
                "ranges", PARAMETERS.get("ranges"), "delayMs", PARAMETERS.get("delayMs"));
    }

    record Cohort(Set<String> allowed, Set<String> decoys) {}
    static Cohort cohort(StagingCanary.Fleet fleet, Target target) {
        var allowed = new HashSet<String>();
        var decoys = new HashSet<String>();
        for (Object row : fleet.workers()) {
            var worker = object(row);
            require(GROUP.equals(worker.get("workerGroupId")), "Worker from wrong Group in target sample");
            String id = string(worker, "workerId");
            if (!(worker.get("workerProperties") instanceof Map<?,?> properties)) continue;
            if (properties.get("country") instanceof String country && !country.isBlank()
                    && properties.get("networkType") instanceof String network && !network.isBlank()) {
                if (country.equals(target.country()) && network.equals(target.network())) allowed.add(id);
                else decoys.add(id);
            }
        }
        require(allowed.stream().anyMatch(fleet.hot()::contains), "No hot Worker satisfies both target dimensions");
        require(decoys.stream().anyMatch(fleet.hot()::contains), "No hot out-of-target Worker");
        return new Cohort(allowed, decoys);
    }

    void run(StagingCanary.Config config, int count, Instant now, StagingCanary.Fleet fleet) throws Exception {
        canary.phase("batch-routing");
        canary.checks.put("batchChecks", evidence);
        evidence.put("passed", false);
        evidence.put("checkId", CHECK);
        evidence.put("seeds", count);
        evidence.put("registrationHashDomain", config.registrationHashDomain());
        Target target = hourlyTarget(now);
        evidence.put("target", Map.of("country",target.country(),"networkType",target.network()));
        Cohort candidates = cohort(fleet, target);
        evidence.put("eligibleWorkers", candidates.allowed().size());
        evidence.put("ineligibleWorkers", candidates.decoys().size());
        Binding binding = catalog(client.batchChecks().catalog());
        canary.complete();

        canary.phase("batch-create");
        String requestId = "hourly-canary-" + UUID.randomUUID();
        evidence.put("requestId", requestId);
        String taskId = client.batchChecks().create(requestId, CHECK, "CN", target.filter());
        evidence.put("taskId", taskId);
        canary.complete();
        canary.phase("batch-contract");
        var task = object(client.operations().projectTask(PROJECT, taskId).get("task"));
        String salt = frozen(task, config.rpcOwner(), taskId, requestId, binding, target);
        evidence.put("ownerUserId", config.rpcOwner());
        canary.complete();

        canary.phase("batch-import");
        var seeds = seeds(requestId, count);
        long importStart = System.nanoTime();
        var receipt = client.batchChecks().importSeeds(taskId, String.join("\n", seeds));
        require(receipt.uniqueCount() == count && receipt.addedCount() == count && receipt.itemCount() == count,
                "Import did not add one Item per phone number");
        evidence.put("items", receipt.itemCount());
        evidence.put("importSeconds", StagingCanary.seconds(importStart));
        canary.complete();

        canary.phase("batch-quote");
        var quote = client.batchChecks().quote(taskId);
        evidence.put("creditsBefore", quote.balanceUsd().toPlainString());
        verifyQuote(quote, config.rpcOwner(), receipt.itemCount(), count);
        canary.complete();

        canary.phase("batch-approve");
        String debitId = UUID.randomUUID().toString();
        evidence.put("debitRequestId", debitId);
        long executionStart = System.nanoTime();
        var approval = client.batchChecks().approve(taskId, receipt.itemCount(), debitId, quote.seedCount(), quote.amount());
        require("applied".equals(approval.get("status")), "Registration approval was not applied");
        canary.complete();
        canary.phase("batch-terminal");
        awaitTerminal(taskId, receipt.itemCount(), Duration.ofSeconds(180));
        evidence.put("executionSeconds", StagingCanary.seconds(executionStart));
        canary.complete();
        canary.phase("batch-results");
        var answers = readResults(taskId, seeds, salt, candidates.allowed(), config.registrationHashDomain());
        canary.complete();
        canary.phase("batch-exports");
        var exports = new LinkedHashMap<String,Long>();
        evidence.put("exports", exports);
        for (String filter : List.of("all", "matched", "unmatched")) {
            var csv = client.batchChecks().export(taskId, filter);
            verifyCsv(csv, filter, answers, binding.label());
            exports.put(filter, csv.count());
        }
        canary.complete();
        canary.phase("batch-debit");
        var settled = client.batchChecks().quote(taskId, debitId);
        verifyDebit(settled, taskId, config.rpcOwner(), debitId, quote.amount());
        evidence.put("creditsCharged", BatchChecks.usd(quote.amount()));
        evidence.put("creditsRemaining", settled.balanceUsd().toPlainString());
        evidence.put("passed", true);
        canary.complete();
    }

    record Binding(String label, long count) {}
    static Binding catalog(Map<String,Object> catalog) {
        var entries = rows(catalog.get("checks")).stream().map(CanaryData::object).filter(c -> CHECK.equals(c.get("checkId"))).toList();
        require(PROJECT.equals(catalog.get("projectId")) && entries.size() == 1, "Missing unique effective registration check");
        var check = entries.getFirst();
        var execution = object(check.get("execution"));
        require(TYPE.equals(check.get("checkType")) && GROUP.equals(check.get("workerGroupId"))
                && "0.000001".equals(check.get("unitPriceUsd")) && EVENT.equals(execution.get("eventCode")) && number(execution,"seedsPerItem") == 1
                && Map.of("executorName", SELECTOR,"input", Map.of()).equals(execution.get("workerSelector")), "Invalid registration check binding");
        var refill = rows(execution.get("refill"));
        require(refill.size() == 1, "Expected one registration supply Pool");
        var supply = object(refill.getFirst());
        long count = number(supply,"count");
        require(POOL.equals(supply.get("poolName")) && Map.of().equals(supply.get("target")) && count > 0, "Invalid registration supply Pool");
        var dimensions = rows(check.get("targetDimensions"));
        var names = new HashSet<String>();
        for (Object row : dimensions) {
            var dim = object(row);
            String name = string(dim,"name");
            require(name.equals(dim.get("propertyKey")) && "worker".equals(dim.get("source"))
                    && (dim.get("pinnedValues") == null || List.of().equals(dim.get("pinnedValues"))), "Invalid Worker target dimension");
            names.add(name);
        }
        require(dimensions.size() == 2 && names.equals(Set.of("country", "networkType")), "Invalid Worker target dimensions");
        return new Binding(string(check,"label"), count);
    }

    private static String frozen(Map<?,?> task, String owner, String id, String requestId, Binding binding, Target target) {
        var meta = object(task.get("metadata"));
        var filter = target.filter();
        require(List.of(Map.of("poolName", POOL, "target", filter, "count", binding.count())).equals(task.get("refill"))
                && filter.equals(jsonObject(meta, "workerTarget"))
                && Map.of("executorName", SELECTOR, "input", filter).equals(jsonObject(meta, "workerSelector")),
                "Frozen registration route differs from the requested Worker target");
        require(id.equals(task.get("taskId")) && PROJECT.equals(task.get("projectId")) && owner.equals(meta.get("userId"))
                && GROUP.equals(task.get("workerGroupId")) && "CLOSE_WHEN_IDLE".equals(task.get("idleDisposition"))
                && CHECK.equals(meta.get("checkId")) && TYPE.equals(meta.get("checkType")) && EVENT.equals(meta.get("eventCode"))
                && binding.label().equals(meta.get("checkLabel")) && "CN".equals(meta.get("country"))
                && "phonenumber".equals(meta.get("seedType")) && "1".equals(meta.get("seedsPerItem")) && "0.000001".equals(meta.get("unitPriceUsd"))
                && PARAMETERS.equals(jsonObject(meta,"contractParameters")),
                "Registration Task did not freeze the expected ownership, execution or billing");
        String salt = string(meta,"salt");
        require(salt.equals(HexFormat.of().formatHex(framedHash("batch-checks/v1/salt",CHECK,"CN",requestId,string(meta,"saltDate")))),
                "Registration Task salt does not match its identity");
        return salt;
    }

    static List<String> seeds(String runId, int count) {
        long offset = Integer.toUnsignedLong(ByteBuffer.wrap(framedHash(runId)).getInt());
        var result = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) result.add("+86138" + String.format(Locale.ROOT, "%08d", (offset + i) % 100_000_000));
        return result;
    }

    private void awaitTerminal(String taskId, long count, Duration timeout) throws InterruptedException {
        long start = System.nanoTime();
        while (System.nanoTime() - start < timeout.toNanos()) {
            var stats = object(client.operations().projectTaskStats(PROJECT, List.of(taskId)).get(taskId));
            var tags = object(stats.get("countsByTag"));
            long active = number(tags, "1"), failed = number(tags, "5"), succeeded = 0;
            for (int tag = 6; tag <= 9; tag++) succeeded += number(tags, Integer.toString(tag));
            evidence.put("succeeded", succeeded);
            evidence.put("failed", failed);
            if (active == 0 && succeeded + failed == count
                    && "terminal".equals(client.operations().projectTask(PROJECT, taskId).get("scoreBand"))) {
                require(failed == 0 && succeeded == count, "Batch contains failed Items");
                return;
            }
            Thread.sleep(1000);
        }
        throw new VerdictFailure("Timed out waiting for registration Task");
    }

    Map<String,Boolean> readResults(String taskId, List<String> seeds, String salt, Set<String> allowed, String domain) {
        var answers = new HashMap<String,Boolean>();
        var executors = new HashSet<String>();
        for (int start = 0; start < seeds.size(); start += 100) {
            var ids = new LinkedHashMap<String,String>();
            for (String seed : seeds.subList(start, Math.min(start + 100, seeds.size())))
                ids.put("number-" + HexFormat.of().formatHex(framedHash("batch-checks/v1/number", seed)), seed);
            var result = client.operations().loadResults(taskId, List.copyOf(ids.keySet()));
            require(result.keySet().equals(ids.keySet()), "Missing or unexpected registration Result IDs");
            for (var item : ids.entrySet()) {
                var row = object(result.get(item.getKey()));
                require("succeeded".equals(row.get("status")), "Registration Result did not succeed");
                var content = jsonObject(row,"opaqueResultPayload");
                boolean matched = verifyResult(content, item.getValue(), allowed, salt, domain);
                answers.put(item.getValue(), matched);
                executors.add(string(content,"workerId"));
            }
            evidence.put("rawResultsVerified", answers.size());
            evidence.put("actualExecutors", executors.size());
        }
        return answers;
    }

    static boolean verifyResult(Map<?,?> content, String seed, Set<String> allowed, String salt, String domain) {
        String worker = string(content,"workerId");
        require(GROUP.equals(content.get("workerGroupId")) && seed.equals(content.get("number")), "Registration input or Group mismatch");
        require(allowed.contains(worker), "Executor outside independently observed target cohort");
        long prefix = ByteBuffer.wrap(framedHash(domain + "/outcome", worker, salt, seed)).getLong();
        boolean matched = Long.remainderUnsigned(prefix, 1000) < 500;
        require(Boolean.valueOf(matched).equals(content.get("registered")) && number(content,"simulatedDelayMillis") == 0,
                "Registration verdict differs from its independent oracle");
        return matched;
    }

    static void verifyCsv(CsvExport csv, String filter, Map<String,Boolean> answers, String label) throws IOException {
        String text = new String(csv.bytes(), StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        var expected = new HashSet<String>();
        answers.forEach((seed, matched) -> {
            if ("all".equals(filter) || ("matched".equals(filter) == matched)) expected.add(seed);
        });
        require(csv.count() == expected.size(), "Wrong registration CSV declared count");
        try (var parser = CSVParser.parse(text, CSVFormat.RFC4180)) {
            var records = parser.iterator();
            require(records.hasNext() && records.next().toList().equals(CSV_HEADER), "Wrong registration CSV header");
            while (records.hasNext()) {
                var row = records.next().toList();
                require(row.size() == CSV_HEADER.size() && row.getFirst().startsWith("'+"), "Invalid protected registration CSV seed");
                String seed = row.getFirst().substring(1);
                require(expected.remove(seed), "Unexpected or duplicate registration CSV seed");
                boolean matched = answers.get(seed);
                require(row.subList(1, row.size()).equals(List.of(matched ? "满足":"不满足", "模拟注册", label, "CN",
                        matched ? "已注册":"未注册")), "Registration CSV differs from raw Result");
            }
            require(expected.isEmpty(), "Registration CSV omitted expected seeds");
        }
    }

    static void verifyQuote(BatchChecks.Quote quote, String owner, long items, int count) {
        require(quote.userId().equals(owner) && quote.unitPrice() == 1 && quote.itemCount() == items
                && quote.seedCount() == count && quote.amount() == count, "Task quote or owner mismatch");
        require(quote.balanceUsd().compareTo(java.math.BigDecimal.valueOf(quote.amount(),6))>=0, "Insufficient operator credits");
    }

    static void verifyDebit(BatchChecks.Quote settled, String id, String owner, String debit, long amount) {
        require(id.equals(settled.taskId()) && owner.equals(settled.userId()) && debit.equals(settled.requestId())
                && "applied".equals(settled.requestStatus()) && settled.amount() == amount, "Missing confirmed registration debit");
        var transaction = object(settled.transaction());
        var business = transaction;
        require(owner.equals(transaction.get("userId")) && owner.equals(transaction.get("actorUserId"))
                && number(transaction,"sequence") > 0 && BatchChecks.usd(amount).equals(transaction.get("amountUsd"))
                && new java.math.BigDecimal((String)transaction.get("balanceBeforeUsd")).subtract(java.math.BigDecimal.valueOf(amount,6))
                        .compareTo(new java.math.BigDecimal((String)transaction.get("balanceAfterUsd")))==0
                && id.equals(business.get("taskId")) && CHECK.equals(business.get("checkId"))
                && "0.000001".equals(business.get("unitPriceUsd")) && number(business,"quantity") == amount, "Ledger differs from approved registration Task");
    }
}
