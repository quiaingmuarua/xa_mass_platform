package com.xa.mass.batchchecks.proof;

import com.xa.mass.client.RuntimeApiException;
import com.xa.mass.client.RuntimeClient;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.xa.mass.batchchecks.proof.ProofData.*;

final class VectorProof {
    private final RuntimeClient operator;
    VectorProof(RuntimeClient operator) { this.operator = operator; }

    Map<String,Object> run(String check) throws Exception {
        boolean carrier = check.equals("original-carrier"), prime = check.equals("uint32-prime");
        var expected = SeedOracle.vectors(check);
        var seeds = List.copyOf(expected.keySet());
        var groups = SeedOracle.groups(carrier ? "phonenumber" : "text", seeds, prime ? 1 : 10);
        String country = carrier ? "CN" : null;
        String request = carrier ? "carrier-goldens" : check + "-vectors";
        var checks = operator.batchChecks();
        String id = checks.create(request, check, country, Map.of());
        require(number(stats(id).get("total")) == 0, "New vector task is empty");
        if (prime) {
            try {
                checks.importSeeds(id, String.join("\n", seeds) + "\n4294967296");
                throw new IllegalStateException("Invalid final prime seed was accepted");
            } catch (RuntimeApiException rejected) {
                require(rejected.status() == 400, "Prime input must receive 400");
            }
            require(number(stats(id).get("total")) == 0, "Prime validation appended a valid subset");
        }
        require(id.equals(checks.create(request, check, country, Map.of())), "Vector task creation identity");
        var receipt = checks.importSeeds(id, String.join("\n", seeds));
        require(id.equals(receipt.taskId()) && receipt.uniqueCount() == seeds.size() && receipt.itemCount() == groups.size()
                && receipt.addedCount() == groups.size(), "Vector import seed and Item counts");
        var quote = checks.quote(id);
        require(quote.itemCount() == receipt.itemCount() && quote.seedCount() == seeds.size()
                && quote.amount() == quote.seedCount() * quote.unitPrice(), "Vector quote");
        var approval = checks.approve(id, receipt.itemCount(), UUID.randomUUID().toString(), quote.seedCount(), quote.amount());
        require("applied".equals(approval.get("status")), "First vector approval");
        var settled = settled(id, groups.size());
        var descriptor = settled.task;
        var metadata = object(descriptor.get("metadata"));
        require("demo-sim".equals(descriptor.get("workerGroupId")), "Vector Worker Group");
        if (carrier) {
            require("original-carrier-batch-v1".equals(metadata.get("checkType")) && "10".equals(metadata.get("seedsPerItem"))
                    && "extension.worker.phonenumber.original-carrier.batch".equals(metadata.get("eventCode")), "Carrier binding");
            var supply = rows(descriptor.get("refill"));
            require(supply.size() == 1 && supply.getFirst().equals(Map.of("poolName", "any", "target", Map.of(), "count", 100L)),
                    "Carrier Any supply");
        } else {
            require("text".equals(metadata.get("seedType")) && !metadata.containsKey("country"), "Text binding");
        }
        var preview = settled.preview;
        var sample = rows(preview.get("results"));
        require(Boolean.TRUE.equals(preview.get("truncated")) && !sample.isEmpty() && sample.size() <= 100, "Bounded business preview");
        for (var row : sample) {
            var answer = expected.get(text(row.get("seed")));
            require(answer != null && Boolean.valueOf(answer.matched()).equals(row.get("matched"))
                    && answer.details().equals(row.get("details")), "Preview answer differs from independent oracle");
            if (carrier) require(!row.containsKey("registered"), "Carrier invented registration");
        }
        verifyRaw(id, groups, expected, carrier, prime);
        var counts = verifyExports(id, expected, carrier, prime);
        if (carrier) return Map.of("passed", true, "checkId", check, "items", groups.size(), "seeds", seeds.size(),
                "preview", sample.size(), "exports", counts, "rawResultsAndItemStatesChecked", true, "fixedCarrierGoldens", true);
        return Map.of("passed", true, "checkId", check, "group", "demo-sim", "items", groups.size(), "seeds", seeds.size(),
                "rawResultsAndItemsChecked", true, "independentOracle", prime ? "sieve-and-fixed-boundaries" : "md5");
    }

    private Map<String,Object> stats(String taskId) {
        return object(operator.operations().projectTaskStats("batch-checks", List.of(taskId)).get(taskId));
    }

    private record Observation(Map<String,Object> task, Map<String,Object> preview) {}

    private Observation settled(String id, int items) throws InterruptedException {
        var witness = new AtomicReference<Observation>();
        awaitRead("vector execution closure", 45, () -> {
            var detail = operator.operations().projectTask("batch-checks", id);
            if (!"terminal".equals(detail.get("scoreBand"))) return false;
            var counts = stats(id);
            var tags = object(counts.get("countsByTag"));
            long succeeded = 0;
            for (int tag = 6; tag <= 9; tag++) succeeded += number(tags.get(Integer.toString(tag)));
            require(number(counts.get("total")) == items && number(tags.get("5")) == 0 && succeeded == items
                    && number(tags.get("1")) == 0, "Vector Item terminal counts");
            var preview = operator.batchChecks().results(id);
            require(preview.keySet().equals(Set.of("taskId", "results", "truncated")) && id.equals(preview.get("taskId")), "Bounded result shape");
            witness.set(new Observation(object(detail.get("task")), preview));
            return true;
        });
        return witness.get();
    }

    private void verifyRaw(String task, Map<String,List<String>> groups, Map<String,SeedOracle.Answer> expected,
                           boolean carrier, boolean prime) {
        var ids = List.copyOf(groups.keySet());
        for (int start = 0; start < ids.size(); start += 100) {
            var batch = ids.subList(start, Math.min(ids.size(), start + 100));
            var results = operator.operations().loadResults(task, batch);
            var states = operator.operations().itemStates(task, batch);
            require(results.keySet().equals(Set.copyOf(batch)) && states.keySet().equals(results.keySet()), "Missing vector identities");
            for (String id : batch) {
                var result = object(results.get(id));
                require("succeeded".equals(result.get("status")) && "terminal".equals(object(states.get(id)).get("band")), "Vector Item state");
                var payload = object(JSON.readValue(text(result.get("opaqueResultPayload")), Map.class));
                var answers = prime ? List.of(payload) : rows(payload.get("results"));
                require(answers.stream().map(row -> row.get("input")).toList().equals(groups.get(id)), "Raw group association");
                for (var row : answers) {
                    var answer = expected.get(text(row.get("input")));
                    if (carrier) {
                        require(answer.details().get("originalCarrier").equals(row.getOrDefault("originalCarrier", "")), "Raw carrier name");
                        require(Boolean.valueOf(!"INVALID_PHONE_NUMBER".equals(answer.details().get("reason"))).equals(row.get("valid")), "Raw phone validity");
                    } else {
                        require(Boolean.TRUE.equals(row.get("valid")) && row.entrySet().containsAll(answer.details().entrySet()), "Raw text computation");
                    }
                }
            }
        }
    }

    private Map<String, Integer> verifyExports(String task, Map<String,SeedOracle.Answer> expected,
                                                boolean carrier, boolean prime) throws Exception {
        var header = new ArrayList<>(List.of("种子", "判定", "检查类型", "执行配置"));
        if (carrier) header.addAll(List.of("地区", "原始运营商", "识别说明"));
        else header.add(prime ? "是否素数" : "MD5 摘要");
        var counts = new HashMap<String,Integer>();
        for (String filter : List.of("all", "matched", "unmatched")) {
            var exported = operator.batchChecks().export(task, filter);
            var remaining = new ArrayList<List<String>>();
            for (var entry : expected.entrySet()) {
                var answer = entry.getValue();
                if (!filter.equals("all") && answer.matched() != filter.equals("matched")) continue;
                String seed = entry.getKey();
                String cell = "=+-@".indexOf(seed.charAt(0)) >= 0 ? "'" + seed : seed;
                String verdict = answer.matched() ? "满足" : "不满足";
                if (carrier) {
                    remaining.add(List.of(cell, verdict, "原始运营商识别", "原始运营商识别", "CN",
                            text(answer.details().get("originalCarrier")), text(answer.details().get("reason"))));
                } else {
                    String label = prime ? "32 位整数素数判断（演示）" : "MD5 前缀命中（演示）";
                    String value = prime ? (answer.matched() ? "是" : "否") : text(answer.details().get("md5"));
                    remaining.add(List.of(cell, verdict, label, label, value));
                }
            }
            require(exported.count() == remaining.size(), "Export count differs from independently selected rows");
            counts.put(filter, remaining.size());
            try (var parser = csv(exported.bytes())) {
                var iterator = parser.iterator();
                require(iterator.hasNext() && header.equals(iterator.next().toList()), "CSV columns");
                while (iterator.hasNext()) {
                    require(remaining.remove(iterator.next().toList()), "Unexpected, unprotected or duplicate CSV row");
                }
            }
            require(remaining.isEmpty(), "Export lost rows beyond preview");
        }
        return counts;
    }

    static CSVParser csv(byte[] bytes) throws java.io.IOException {
        String csv = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        return CSVParser.parse(csv.startsWith("\ufeff") ? csv.substring(1) : csv, CSVFormat.RFC4180);
    }
}
