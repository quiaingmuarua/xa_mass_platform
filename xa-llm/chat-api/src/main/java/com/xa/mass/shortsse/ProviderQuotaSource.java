package com.xa.mass.shortsse;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.Instant;
import java.util.List;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/** One normalized, bounded observation per account. Never pass through the supplier response. */
public interface ProviderQuotaSource {
    Quota read() throws IOException;

    final class Unavailable extends IOException {
        public Unavailable(String reason) { super(reason); }
    }

    public record Money(String currency, BigDecimal total, BigDecimal granted, BigDecimal toppedUp) {
        public Money {
            if (!amount(total) || !amount(granted) || !amount(toppedUp))
                throw new IllegalArgumentException("Invalid balance information");
        }
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "LlmQuotaWindow")
    record Window(String id, BigDecimal remaining, BigDecimal limit, Instant resetAt) {
        public Window {
            if (id == null || !id.matches("[a-zA-Z0-9_-]{1,32}") || id.equals("balance")
                    || !amount(limit) || limit.signum() == 0
                    || !(amount(remaining) || percentage(remaining, limit)) || remaining.compareTo(limit) > 0)
                throw new IllegalArgumentException("Invalid quota window");
        }
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "LlmQuotaBalance")
    record Balance(BigDecimal remaining, BigDecimal reference) {
        public Balance {
            if (!amount(remaining) || reference != null && (!amount(reference) || reference.signum() == 0))
                throw new IllegalArgumentException("Invalid balance");
        }
    }

    // Magpie emits fractional percentages at floating-point precision. Keep their
    // decimal spelling through threshold comparison, including values just above 0.
    private static boolean percentage(BigDecimal value, BigDecimal limit) {
        return limit.compareTo(BigDecimal.valueOf(100)) == 0 && value != null && value.signum() >= 0
                && value.scale() > 12 && value.scale() <= 48;
    }

    private static boolean amount(BigDecimal value) {
        return value != null && value.signum() >= 0 && value.precision() <= 24
                && value.scale() >= -12 && value.scale() <= 12;
    }

    @io.swagger.v3.oas.annotations.media.Schema(name = "LlmQuotaSnapshot")
    record Quota(Instant observedAt, List<Window> windows, Balance balance, Boolean available,
                 List<Money> balances, List<String> limited) {
        public Quota(Instant observedAt, List<Window> windows, Balance balance) {
            this(observedAt, windows, balance, null, List.of(), List.of());
        }
        public Quota {
            windows = windows == null ? List.of() : List.copyOf(windows);
            balances = List.copyOf(balances);
            limited = List.copyOf(limited);
            if (observedAt == null || windows.isEmpty() && balance == null && available == null || windows.size() > 16 ||
                    windows.stream().map(Window::id).distinct().count() != windows.size())
                throw new IllegalArgumentException("Invalid quota observation");
        }

        boolean fresh(Instant now, long maxAge) {
            return !observedAt.isAfter(now) && observedAt.isAfter(now.minusMillis(maxAge))
                    && windows.stream().noneMatch(w -> w.resetAt != null && !w.resetAt.isAfter(now));
        }
    }

    record Local(SupplyPolicy.Binding binding) implements ProviderQuotaSource {
        private static final int LIMIT = 65536;
        private static final JsonMapper JSON = JsonMapper.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();

        private record FileSnapshot(int schemaVersion, String hostKey, String providerId, String observedAt,
                                    List<Window> windows, Balance balance) {}

        @Override public Quota read() throws IOException {
            var path = binding.quotaFile();
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Quota unavailable");
            try (var file = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                var bytes = file.readNBytes(LIMIT + 1);
                if (bytes.length > LIMIT) throw new IOException("Oversized quota");
                var data = JSON.readValue(bytes, FileSnapshot.class);
                if (data == null || data.schemaVersion != 1 || !binding.hostKey().equals(data.hostKey)
                        || !binding.providerId().equals(data.providerId))
                    throw new IOException("Quota identity mismatch");
                if (data.windows != null && data.windows.stream().anyMatch(w -> w == null || !amount(w.remaining())))
                    throw new IOException("Invalid file quota amount");
                return new Quota(Instant.parse(data.observedAt), data.windows, data.balance);
            }
        }
    }
}
