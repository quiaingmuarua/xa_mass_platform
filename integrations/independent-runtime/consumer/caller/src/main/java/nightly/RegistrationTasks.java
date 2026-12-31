package nightly;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xa.mass.client.BatchChecks;
import com.xa.mass.client.CsvExport;
import com.xa.mass.client.RuntimeClient;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import static nightly.RegistrationSetup.*;

/** Two finite Tasks have separate frozen selectors, original Item identities and accounting transactions. */
final class RegistrationTasks {
    private final RuntimeClient client;
    private final Path directory;
    private final String group;
    private final String runId;
    private final String owner;

    RegistrationTasks(RuntimeClient client, Path directory, String group, String runId, String owner) {
        this.client = client;
        this.directory = directory;
        this.group = group;
        this.runId = runId;
        this.owner = owner;
    }

    record Task(String profile, String id, String createId, String debitId, List<String> numbers, List<String> ids) {
        int count() { return numbers.size(); }
        Map<String, Object> coordinates() {
            return Map.of("taskId", id, "createRequestId", createId, "debitRequestId", debitId, "items", count());
        }
    }

    Task submit(String profile) throws Exception {
        Path checkpoint = directory.resolve("task-coordinates.json");
        JsonObject saved = Files.exists(checkpoint) ? RegistrationAcceptance.read(checkpoint) : new JsonObject();
        require(!saved.has(profile), "A write may already have been sent; use recorded request coordinates");
        var row = new JsonObject();
        row.addProperty("createRequestId", "reg-" + runId + "-" + profile);
        row.addProperty("debitRequestId", java.util.UUID.randomUUID().toString());
        saved.add(profile, row);
        RegistrationAcceptance.write(checkpoint, saved);
        String taskId = client.batchChecks().create(row.get("createRequestId").getAsString(), CHECK, "CN",
                Map.of("checkProfile", List.of(profile)));
        row.addProperty("taskId", taskId);
        RegistrationAcceptance.write(checkpoint, saved);
        Task task = restore(profile);
        verifyFrozen(task);
        var receipt = client.batchChecks().importSeeds(taskId, String.join("\n", task.numbers()));
        require(receipt.inputCount() == task.count() && receipt.uniqueCount() == task.count()
                && receipt.itemCount() == task.count() && receipt.addedCount() == task.count()
                && receipt.existingCount() == 0, "Import differs from submitted unique numbers");
        var quote = client.batchChecks().quote(taskId);
        require(taskId.equals(quote.taskId()) && owner.equals(quote.userId()) && quote.unitPrice() == 1
                && quote.itemCount() == receipt.itemCount() && quote.seedCount() == receipt.uniqueCount()
                && quote.amount() == quote.unitPrice() * quote.seedCount() && quote.balancePoints().compareTo(java.math.BigDecimal.valueOf(quote.amount(),6))>=0,
                "Unexpected quote or insufficient pre-funded credits");
        var approval = client.batchChecks().approve(taskId, receipt.itemCount(), task.debitId(), quote.seedCount(), quote.amount());
        require("applied".equals(approval.get("status")), "Expected a newly applied approval");
        return task;
    }

    Task restore(String profile) throws Exception {
        JsonObject all = RegistrationAcceptance.read(directory.resolve("task-coordinates.json"));
        var row = all.getAsJsonObject(profile);
        var numbers = numbers(profile);
        var ids = new ArrayList<String>();
        for (var number : numbers) ids.add("number-" + hash("batch-checks/v1/number", number));
        require(!all.has("ordinary") || !all.has("restricted")
                || !all.getAsJsonObject("ordinary").get("taskId").equals(all.getAsJsonObject("restricted").get("taskId")),
                "Expected two different finite Tasks");
        return new Task(profile, row.get("taskId").getAsString(), row.get("createRequestId").getAsString(),
                row.get("debitRequestId").getAsString(), numbers, ids);
    }

    private List<String> numbers(String profile) throws Exception {
        int count = Integer.parseInt(RuntimeCaller.env(profile.toUpperCase(Locale.ROOT) + "_COUNT"));
        require(count > 0 && count <= 1000, "Expected 1..1000 registration seeds per Task");
        long offset = Long.parseUnsignedLong(hash(runId).substring(0, 8), 16);
        if (profile.equals("restricted")) offset += 1000;
        var numbers = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) numbers.add("+86138" + String.format(Locale.ROOT, "%08d", (offset + i) % 100_000_000));
        return numbers;
    }

    private void verifyFrozen(Task task) {
        var descriptor = json(client.operations().projectTask(PROJECT, task.id())).getAsJsonObject("task");
        var meta = descriptor.getAsJsonObject("metadata");
        var target = Map.of("checkProfile", List.of(task.profile()));
        require(task.id().equals(descriptor.get("taskId").getAsString()) && group.equals(descriptor.get("workerGroupId").getAsString())
                && PROJECT.equals(descriptor.get("projectId").getAsString()) && "CLOSE_WHEN_IDLE".equals(descriptor.get("idleDisposition").getAsString())
                && owner.equals(meta.get("userId").getAsString()) && CHECK.equals(meta.get("checkId").getAsString())
                && "registration-v1".equals(meta.get("checkType").getAsString()) && EVENT.equals(meta.get("eventCode").getAsString())
                && "1".equals(meta.get("seedsPerItem").getAsString()) && "0.000001".equals(meta.get("unitPricePoints").getAsString())
                && JSON.toJsonTree(target).equals(JsonParser.parseString(meta.get("workerTarget").getAsString()))
                && JSON.toJsonTree(Map.of("executorName", SELECTOR, "input", target)).equals(JsonParser.parseString(meta.get("workerSelector").getAsString()))
                && JSON.toJsonTree(List.of(Map.of("poolName", CHECK, "target", target, "count", STOCK))).equals(descriptor.get("refill")),
                "Task owner, billing or frozen registration route differs");
    }

    void pending(Task task) throws Exception {
        awaitBand(task, "running_visible", Duration.ofSeconds(45));
        for (int start = 0; start < task.count(); start += 100) {
            var ids = task.ids().subList(start, Math.min(start + 100, task.count()));
            var states = json(client.operations().itemStates(task.id(), ids));
            var results = json(client.operations().loadResults(task.id(), ids));
            require(states.keySet().equals(Set.copyOf(ids)) && results.keySet().equals(states.keySet()), "Missing blocked Item");
            for (var id : ids) {
                var state = states.getAsJsonObject(id);
                require("active".equals(state.get("band").getAsString()) && state.get("tag").getAsInt() == 1
                        && "not_observed".equals(results.getAsJsonObject(id).get("status").getAsString()), "Blocked Item was dispatched");
            }
        }
    }

    void terminal(Task task) throws Exception {
        awaitBand(task, "terminal", Duration.ofMinutes(5));
        var stats = json(client.operations().projectTaskStats(PROJECT, List.of(task.id()))).getAsJsonObject(task.id());
        var tags = stats.getAsJsonObject("countsByTag");
        long successes = 0;
        for (int tag = 6; tag <= 9; tag++) {
            var value = tags.get(Integer.toString(tag));
            if (value != null) successes += value.getAsLong();
        }
        require(successes == task.count(), "Task terminated without the expected successful Items");
    }

    private void awaitBand(Task task, String expected, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        do {
            String actual = (String) client.operations().projectTask(PROJECT, task.id()).get("scoreBand");
            if (expected.equals(actual)) return;
            require(!"terminal".equals(actual), "Task terminated during the supply outage");
            Thread.sleep(250);
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Timed out waiting for " + task.profile() + " Task " + expected);
    }

    Map<String, Object> reconcile(Task task, Map<String, String> fleet, boolean duringOutage) throws Exception {
        verifyFrozen(task);
        Map<String, Set<String>> witnesses = receipts(task, fleet, duringOutage);
        Set<String> eligible = new HashSet<>();
        fleet.forEach((alias, id) -> { if (RegistrationAcceptance.profile(alias).equals(task.profile())) eligible.add(id); });
        var executors = new java.util.TreeSet<String>();
        for (int start = 0; start < task.count(); start += 100) {
            var ids = task.ids().subList(start, Math.min(task.count(), start + 100));
            var results = json(client.operations().loadResults(task.id(), ids));
            require(results.keySet().equals(Set.copyOf(ids)), "Incomplete result batch");
            for (int i = 0; i < ids.size(); i++) {
                String number = task.numbers().get(start + i);
                var row = results.getAsJsonObject(ids.get(i));
                require("succeeded".equals(row.get("status").getAsString()), "Unsuccessful registration Item");
                var answer = JsonParser.parseString(row.get("opaqueResultPayload").getAsString()).getAsJsonObject();
                String worker = answer.get("workerId").getAsString();
                require(eligible.contains(worker) && expectedReceipt(number, worker).equals(answer), "Incorrect result, Group or executor");
                require(witnesses.getOrDefault(number, Set.of()).contains(worker), "Result does not match local Host receipt");
                executors.add(worker);
            }
        }
        require(witnesses.keySet().equals(Set.copyOf(task.numbers())), "Missing registration receipts");
        var result = new LinkedHashMap<>(task.coordinates());
        result.put("executors", executors);
        result.put("itemIdDigest", hash(task.ids().toArray(String[]::new)));
        if (duringOutage) return result;
        var exports = new LinkedHashMap<String, Long>();
        for (var filter : List.of("all", "matched", "unmatched")) {
            var csv = client.batchChecks().export(task.id(), filter);
            verifyCsv(task, filter, csv);
            exports.put(filter, csv.count());
        }
        var settled = client.batchChecks().quote(task.id(), task.debitId());
        verifyDebit(task, settled);
        result.put("exports", exports);
        result.put("creditsCharged", com.xa.mass.client.BatchChecks.points(settled.amount()));
        result.put("ledgerSequence", settled.transaction().get("sequence"));
        return result;
    }

    private Map<String, Set<String>> receipts(Task task, Map<String, String> fleet, boolean duringOutage) throws Exception {
        var byNumber = new HashMap<String, Set<String>>();
        Set<String> ours = Set.copyOf(task.numbers());
        String other = task.profile().equals("ordinary") ? "restricted" : "ordinary";
        Set<String> others = Set.copyOf(numbers(other));
        for (var host : RegistrationAcceptance.HOSTS) {
            var file = directory.resolve(host + "-receipts.jsonl");
            for (String line : Files.readAllLines(file)) {
                var row = JsonParser.parseString(line).getAsJsonObject();
                String number = row.get("number").getAsString();
                boolean current = ours.contains(number);
                require(current || others.contains(number), "Unexpected registration execution outside this run");
                require(RegistrationAcceptance.profile(host).equals(current ? task.profile() : other),
                        "Ineligible Host executed a registration Item");
                String worker = fleet.get(host);
                require(expectedReceipt(number, worker).equals(row), "Host execution identity or answer differs");
                if (current) byNumber.computeIfAbsent(number, unused -> new HashSet<>()).add(worker);
                // During the outage the restricted Host must have no executions, even if a bad Result was discarded.
                if (duringOutage && !current) {
                    throw new IllegalStateException("Restricted work executed during outage");
                }
            }
        }
        return byNumber;
    }

    private JsonObject expectedReceipt(String number, String worker) {
        return json(Map.of("number", number, "workerId", worker, "workerGroupId", group, "registered", matched(number)));
    }

    private static boolean matched(String number) {
        return "02468".indexOf(number.charAt(number.length() - 1)) >= 0;
    }

    private static void verifyCsv(Task task, String filter, CsvExport csv) {
        // All six fixture columns have fixed text or canonical phone digits; compare complete quoted CSV records.
        var expected = new HashSet<String>();
        for (var number : task.numbers()) {
            boolean yes = matched(number);
            if (filter.equals("matched") && !yes || filter.equals("unmatched") && yes) continue;
            expected.add(String.join(",", List.of(number, yes ? "满足" : "不满足", "注册检查", LABEL, "CN", yes ? "已注册" : "未注册")
                    .stream().map(cell -> "\"" + (cell.startsWith("+") ? "'" : "") + cell + "\"").toList()));
        }
        String csvText = new String(csv.bytes(), StandardCharsets.UTF_8);
        String[] lines = csvText.lines().toArray(String[]::new);
        require(lines.length > 0 && lines[0].equals("\uFEFF\"种子\",\"判定\",\"检查类型\",\"执行配置\",\"地区\",\"注册状态\"")
                && csv.count() == expected.size(), "Unexpected registration CSV header or count");
        for (int i = 1; i < lines.length; i++) require(expected.remove(lines[i]), "Unexpected or duplicate registration CSV row");
        require(expected.isEmpty(), "Registration CSV omitted expected numbers");
    }

    private void verifyDebit(Task task, BatchChecks.Quote quote) {
        require(task.id().equals(quote.taskId()) && task.debitId().equals(quote.requestId()) && owner.equals(quote.userId())
                && "applied".equals(quote.requestStatus()) && quote.amount() == task.count(), "Original debit is unconfirmed");
        var tx = json(quote.transaction());
        var business = tx;
        // The approval request resolves its own reserved ledger transaction. Their UUIDs are independent.
        require(owner.equals(tx.get("userId").getAsString()) && owner.equals(tx.get("actorUserId").getAsString())
                && tx.get("sequence").getAsLong() > 0 && tx.get("amountPoints").getAsBigDecimal().compareTo(java.math.BigDecimal.valueOf(quote.amount(),6))==0
                && tx.get("balanceBeforePoints").getAsBigDecimal().subtract(tx.get("amountPoints").getAsBigDecimal()).compareTo(tx.get("balanceAfterPoints").getAsBigDecimal())==0
                && task.id().equals(business.get("taskId").getAsString()) && CHECK.equals(business.get("checkId").getAsString())
                && "0.000001".equals(business.get("unitPricePoints").getAsString()) && business.get("quantity").getAsLong() == task.count(),
                "Unexpected ledger transaction for registration Task");
    }

    private static String hash(String... values) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        for (String value : values) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
