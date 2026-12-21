package com.xa.mass.worker.javase;

import java.math.BigDecimal;
import java.net.URI;
import java.util.Map;
import java.util.Set;

import static com.xa.mass.worker.javase.ProviderConfig.*;

/** Trusted presets follow the actual installed Messages endpoint, never a user-supplied channel label. */
public record QuotaSettings(String mode, String currency, BigDecimal referenceBalance) {
    static final Map<String, String> TARGETS = Map.of(
            "https://api.deepseek.com/anthropic/v1/messages", "deepseek",
            "https://opencode.ai/inference/go/anthropic/v1/messages", "opencode-go");
    static final QuotaSettings OFF = new QuotaSettings("off", null, null);

    public QuotaSettings {
        if (mode == null || !Set.of("off", "observe", "protect").contains(mode))
            throw invalid("quota.mode");
        if (currency != null || referenceBalance != null) {
            if (mode.equals("off") || currency == null || !Set.of("CNY", "USD").contains(currency)
                    || referenceBalance == null || referenceBalance.signum() <= 0
                    || referenceBalance.precision() > 24 || Math.abs((long) referenceBalance.scale()) > 12)
                throw invalid("quota.referenceBalance");
        }
    }

    static String preset(ApiProviderConfig channel) {
        URI uri = channel.endpoint;
        if (!"bearer".equals(channel.authentication) || !"https".equals(uri.getScheme())
                || (uri.getPort() != -1 && uri.getPort() != 443)) return null;
        return TARGETS.get("https://" + uri.getHost().toLowerCase(java.util.Locale.ROOT) + uri.getRawPath());
    }

    static QuotaSettings read(Map<?, ?> instance, ApiProviderConfig channel) {
        if (!instance.containsKey("quota")) return OFF;
        if (!(instance.get("quota") instanceof Map<?, ?> q) || q.values().stream().anyMatch(java.util.Objects::isNull)) throw invalid("quota");
        fields(q, "mode", "referenceBalance", "currency");
        String mode = text(q.get("mode"));
        String preset = preset(channel);
        if (!mode.equals("off") && preset == null) throw invalid("quota.officialEndpoint");
        if (!q.containsKey("currency") && !q.containsKey("referenceBalance"))
            return new QuotaSettings(mode, null, null);
        if (!"deepseek".equals(preset) || !(q.get("referenceBalance") instanceof Number amount))
            throw invalid("quota.referenceBalance");
        return new QuotaSettings(mode, text(q.get("currency")), new BigDecimal(amount.toString()));
    }
}
