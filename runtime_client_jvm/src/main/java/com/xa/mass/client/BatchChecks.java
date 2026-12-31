package com.xa.mass.client;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The finite Batch Checks scenario. The Server supplies the caller identity and execution binding. */
public final class BatchChecks {
    private static final String BASE = "/api/v1/batch-checks";
    private final RuntimeClient client;

    BatchChecks(RuntimeClient client) {
        this.client = client;
    }

    public Map<String, Object> catalog() {
        return client.get(BASE + "/catalog");
    }

    /** Reads saved and effective configuration, their fingerprints, and the restartRequired flag. */
    public Map<String, Object> configuration() {
        return client.get(BASE + "/configuration");
    }

    /** Saves a complete configuration against the fingerprint of the saved document the caller read. */
    public Map<String, Object> saveConfiguration(String expectedFingerprint, Map<String, ?> completeConfiguration) {
        return client.put(BASE + "/configuration",
                Map.of("expectedFingerprint", expectedFingerprint, "configuration", completeConfiguration));
    }

    /** Validates host dependencies and hot-activates the saved configuration matching expectedFingerprint. */
    public Map<String, Object> activateConfiguration(String expectedFingerprint) {
        return client.post(BASE + "/configuration:activate", Map.of("expectedFingerprint", expectedFingerprint));
    }

    public String create(String requestId, String checkId, String country,
                         Map<String, List<String>> workerTarget) {
        var request = new LinkedHashMap<String, Object>();
        request.put("requestId", requestId);
        request.put("checkId", checkId);
        if (country != null) request.put("country", country);
        if (workerTarget != null && !workerTarget.isEmpty()) request.put("workerTarget", workerTarget);
        return new Fields(client.post(BASE + "/tasks", request), 201, true).string("taskId");
    }

    public record ImportReceipt(String taskId, long inputCount, long emptyCount, long duplicateCount,
                                long uniqueCount, long itemCount, long addedCount, long existingCount) {}

    public ImportReceipt importSeeds(String taskId, String seedText) {
        var row = new Fields(client.postText(task(taskId) + "/seeds:import", seedText), 200, true);
        if (!taskId.equals(row.string("taskId"))) throw RuntimeClient.malformed(200, true);
        return new ImportReceipt(taskId, row.count("inputCount"), row.count("emptyCount"),
                row.count("duplicateCount"), row.count("uniqueCount"), row.count("itemCount"),
                row.count("addedCount"), row.count("existingCount"));
    }

    public static String points(long micros) {
        return java.math.BigDecimal.valueOf(micros,6).stripTrailingZeros().toPlainString();
    }

    public static long micros(String points) {
        try {return new java.math.BigDecimal(points).movePointRight(6).longValueExact();}
        catch (ArithmeticException | NumberFormatException e) {throw RuntimeClient.malformed(200,false);}
    }

    /** Pricing and approval use integer millionths of one point. The shared balance can have 16 decimals. */
    public record Quote(String taskId, String userId, long unitPrice, long itemCount, long seedCount, long amount,
                        java.math.BigDecimal balancePoints, String status, String requestId, String requestStatus,
                        String rejectionCode, Map<?, ?> transaction) {}

    public Quote quote(String taskId) {
        return quote(taskId, null);
    }

    /** Read the quote and reconcile an existing start attempt by its original debit request ID. */
    public Quote quote(String taskId, String debitRequestId) {
        String query = debitRequestId == null ? "" : "?requestId=" + RuntimeClient.segment(debitRequestId);
        var row = new Fields(client.get(task(taskId) + "/credits" + query), 200, false);
        if (!taskId.equals(row.string("taskId"))) throw RuntimeClient.malformed(200, false);
        Object transaction = row.data.get("transaction");
        if (transaction != null && !(transaction instanceof Map<?, ?>)) throw RuntimeClient.malformed(200, false);
        return new Quote(taskId, row.string("userId"), micros(row.string("unitPricePoints")), row.count("itemCount"),
                row.count("seedCount"), micros(row.string("amountPoints")), new java.math.BigDecimal(row.string("balancePoints")), row.string("status"),
                row.optionalString("requestId"), row.string("requestStatus"), row.optionalString("rejectionCode"), (Map<?, ?>) transaction);
    }

    public Map<String, Object> approve(String taskId, long expectedItemCount, String debitRequestId,
                                       long expectedSeedCount, long expectedAmount) {
        var result = client.post("/api/v1/tasks/" + RuntimeClient.segment(taskId) + "/approve",
                Map.of("expectedItemCount", expectedItemCount, "credits", Map.of(
                        "requestId", debitRequestId, "expectedSeedCount", expectedSeedCount, "expectedAmountPoints", points(expectedAmount))));
        switch (new Fields(result, 200, true).string("status")) {
            case "applied", "unchanged" -> { return result; }
            case "rejected" -> {
                if (result.get("code") instanceof Long && result.get("message") instanceof String) return result;
            }
        }
        throw RuntimeClient.malformed(200, true);
    }

    public Map<String, Object> results(String taskId) {
        return client.get(task(taskId) + "/results");
    }

    public CsvExport export(String taskId, String filter) {
        return client.postCsv(task(taskId) + "/results:export?filter=" + RuntimeClient.segment(filter));
    }

    private static String task(String taskId) {
        return BASE + "/tasks/" + RuntimeClient.segment(taskId);
    }

    private record Fields(Map<String, Object> data, int status, boolean mutation) {
        String string(String field) {
            if (data.get(field) instanceof String value && !value.isBlank()) return value;
            throw RuntimeClient.malformed(status, mutation);
        }
        String optionalString(String field) {
            return data.get(field) == null ? null : string(field);
        }
        long count(String field) {
            if (data.get(field) instanceof Long value) return value;
            throw RuntimeClient.malformed(status, mutation);
        }
    }
}
