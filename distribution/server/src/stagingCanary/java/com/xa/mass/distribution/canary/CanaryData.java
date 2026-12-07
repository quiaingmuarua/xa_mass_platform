package com.xa.mass.distribution.canary;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.ToNumberPolicy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

final class CanaryData {
    static final Gson JSON = new GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE)
            .disableHtmlEscaping().setPrettyPrinting().create();

    private CanaryData() {}

    static void require(boolean condition, String message) {
        if (!condition) throw new VerdictFailure(message);
    }

    // Only these authored verdict messages are safe to publish. Exceptions from parsers may contain raw payloads.
    static final class VerdictFailure extends RuntimeException {
        VerdictFailure(String message) { super(message); }
    }

    static Map<?, ?> object(Object value) {
        if (value instanceof Map<?, ?> row) return row;
        throw new VerdictFailure("Expected a Runtime object");
    }

    static List<?> rows(Object value) {
        if (value instanceof List<?> list) return list;
        throw new VerdictFailure("Expected a Runtime array");
    }

    static String string(Map<?, ?> row, String key) {
        if (row.get(key) instanceof String text && !text.isBlank()) return text;
        throw new VerdictFailure("Missing Runtime field " + key);
    }

    static long number(Map<?, ?> row, String key) {
        if (row.get(key) instanceof Long result) return result;
        throw new VerdictFailure("Expected an integer for " + key);
    }

    static Map<?, ?> jsonObject(Map<?, ?> row, String key) {
        return object(JSON.fromJson(string(row, key), Object.class));
    }

    static MessageDigest digest(String algorithm) {
        try { return MessageDigest.getInstance(algorithm); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    static String digestHex(String algorithm, String text) {
        return HexFormat.of().formatHex(digest(algorithm).digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    static byte[] framedHash(String... fields) {
        var hash = digest("SHA-256");
        for (String field : fields) {
            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
            hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            hash.update(bytes);
        }
        return hash.digest();
    }
}
