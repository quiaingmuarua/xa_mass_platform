package com.xa.mass.batchchecks.proof;

import com.xa.mass.client.RuntimeApiException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

final class ProofData {
    static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_LONG_FOR_INTS).build();

    private ProofData() {}

    static void require(boolean condition, String claim) {
        if (!condition) throw new IllegalStateException(claim);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        if (value instanceof Map<?, ?>) return (Map<String, Object>) value;
        throw new IllegalStateException("Expected JSON object");
    }

    static List<?> array(Object value) {
        if (value instanceof List<?> list) return list;
        throw new IllegalStateException("Expected JSON array");
    }

    static List<Map<String, Object>> rows(Object value) {
        return array(value).stream().map(ProofData::object).toList();
    }

    static String text(Object value) {
        if (value instanceof String string) return string;
        throw new IllegalStateException("Expected JSON string");
    }

    static long number(Object value) {
        if (value instanceof Number number) {
            try { return new BigDecimal(number.toString()).longValueExact(); }
            catch (ArithmeticException | NumberFormatException invalid) {
                throw new IllegalStateException("Expected an exact 64-bit integer", invalid);
            }
        }
        throw new IllegalStateException("Expected a JSON integer");
    }

    /** Polls only read operations. Mutating SDK calls always execute outside this loop. */
    static void awaitRead(String claim, int seconds, Supplier<Boolean> witness) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(seconds).toNanos();
        RuntimeApiException lastObservationFailure = null;
        while (System.nanoTime() < deadline) {
            try {
                if (witness.get()) return;
            } catch (RuntimeApiException failure) {
                if (Thread.currentThread().isInterrupted()) throw failure;
                switch (failure.status()) {
                    case 0, 429, 502, 503, 504 -> lastObservationFailure = failure;
                    default -> throw failure;
                }
            }
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) Thread.sleep(java.time.Duration.ofNanos(Math.min(remaining, 250_000_000L)));
        }
        throw new IllegalStateException("Timed out waiting for " + claim, lastObservationFailure);
    }
}
