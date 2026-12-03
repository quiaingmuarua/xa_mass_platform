package com.xa.mass.scenario.batchchecks;

import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.workerdelivery.json.Jsons;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.*;

/** API admission and immutable submission identity; the Worker validates its separate input boundary. */
record BatchCheckSpecification(String requestId, String userId, String checkId, String country,
                             Map<String, List<String>> workerTarget) {
    static final Map<String, String> PREFIXES = Map.of("CN", "+86", "US", "+1", "GB", "+44");
    private static final int MAX_TARGET_DIMENSIONS = 16;
    private static final int MAX_TARGET_VALUES = 64;

    BatchCheckSpecification {
        workerTarget = workerTarget == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(workerTarget));
    }

    BatchCheckSpecification(String requestId, String userId, String checkId, String country) {
        this(requestId, userId, checkId, country, Map.of());
    }

    static BatchCheckSpecification parse(TaskCaller caller, Map<String, Object> input) {
        if (input == null || !input.keySet().containsAll(Set.of("requestId", "checkId"))
                || !Set.of("requestId", "checkId", "country", "workerTarget").containsAll(input.keySet()))
            throw new IllegalArgumentException("Unknown application check fields");
        String app = text(input.get("checkId"), 128);
        String country = input.containsKey("country") ? text(input.get("country"), 2) : null;
        Map<String, List<String>> workerTarget = parseWorkerTarget(input.get("workerTarget"));
        return new BatchCheckSpecification(text(input.get("requestId"), 128), caller.userId(), app, country, workerTarget);
    }

    private static Map<String, List<String>> parseWorkerTarget(Object raw) {
        if (raw == null) {
            return Map.of();
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("workerTarget must be a JSON object");
        }
        if (map.isEmpty()) {
            return Map.of();
        }
        if (map.size() > MAX_TARGET_DIMENSIONS) {
            throw new IllegalArgumentException("workerTarget has too many dimensions (max " + MAX_TARGET_DIMENSIONS + ")");
        }
        var normalized = new TreeMap<String, List<String>>();
        for (var entry : map.entrySet()) {
            String key = text(entry.getKey(), 64);
            if (!(entry.getValue() instanceof List<?> rawValues) || rawValues.isEmpty()) {
                throw new IllegalArgumentException("workerTarget." + key + " must be a non-empty string array");
            }
            if (rawValues.size() > MAX_TARGET_VALUES) {
                throw new IllegalArgumentException("workerTarget." + key + " has too many values (max " + MAX_TARGET_VALUES + ")");
            }
            var sortedValues = new TreeSet<String>();
            for (Object item : rawValues) {
                sortedValues.add(text(item, 128));
            }
            normalized.put(key, List.copyOf(sortedValues));
        }
        return Collections.unmodifiableMap(normalized);
    }

    static long integer(Object value) {
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
            return ((Number) value).longValue();
        if (value instanceof BigDecimal decimal) {
            try { return decimal.longValueExact(); } catch (ArithmeticException invalid) { /* rejected below */ }
        }
        throw new IllegalArgumentException("Expected an integer");
    }

    static String text(Object value, int maximum) {
        if (!(value instanceof String text) || text.isBlank() || text.length() > maximum)
            throw new IllegalArgumentException("Invalid text field");
        return text;
    }

    String salt(LocalDate date) {
        return digest("batch-checks/v1/salt", checkId, country == null ? "" : country, requestId, date.toString());
    }

    String fingerprint() {
        if (workerTarget.isEmpty()) {
            return digest("batch-checks/v1/create", userId, checkId, country == null ? "" : country);
        }
        return digest("batch-checks/v2/create", userId, checkId, country == null ? "" : country, Jsons.toJson(workerTarget));
    }

    static String taskName(String checkLabel, String country, java.time.Instant now) {
        String suffix = (country == null ? "" : " · " + country) + " · " + now;
        String prefix = checkLabel;
        int available = 128 - suffix.length();
        if (prefix.length() > available) {
            int end = available - 1;
            if (Character.isHighSurrogate(prefix.charAt(end - 1))) end--;
            prefix = prefix.substring(0, end) + "…";
        }
        return prefix + suffix;
    }

    static String digest(String... values) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }
}
