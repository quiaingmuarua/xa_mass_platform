package com.xa.mass.worker.javase;

import java.math.BigDecimal;
import java.net.URI;
import java.util.Map;
import java.util.List;
import java.util.Set;

import static com.xa.mass.worker.javase.ProviderConfig.*;

/** Trusted presets follow the actual installed Messages endpoint, never a user-supplied channel label. */
public record QuotaSettings(String mode, String currency, BigDecimal referenceBalance,
                            String source, List<String> accountWindows) {
    public QuotaSettings(String mode, String currency, BigDecimal referenceBalance) {
        this(mode, currency, referenceBalance, null, List.of());
    }
    public boolean magpie() { return "magpie".equals(source); }
    static final Map<String, String> TARGETS = Map.of(
            "https://api.deepseek.com/anthropic/v1/messages", "deepseek",
            "https://opencode.ai/inference/go/anthropic/v1/messages", "opencode-go");
    static final QuotaSettings OFF = new QuotaSettings("off", null, null);

    public QuotaSettings {
        if (mode == null || !Set.of("off", "observe", "protect").contains(mode))
            throw invalid("quota.mode");
        accountWindows = List.copyOf(accountWindows);
        if (source != null) {
            if (!"magpie".equals(source) || mode.equals("off") || currency != null || referenceBalance != null
                    || mode.equals("protect") == accountWindows.isEmpty()
                    || accountWindows.stream().distinct().count() != accountWindows.size()
                    || !Set.of("5h", "daily", "weekly").containsAll(accountWindows)) throw invalid("quota.accountWindows");
        } else if (!accountWindows.isEmpty()) throw invalid("quota.accountWindows");
        if (currency != null || referenceBalance != null) {
            if (mode.equals("off") || currency == null || !Set.of("CNY", "USD").contains(currency)
                    || referenceBalance == null || referenceBalance.signum() <= 0
                    || referenceBalance.precision() > 24 || Math.abs((long) referenceBalance.scale()) > 12)
                throw invalid("quota.referenceBalance");
        }
    }

    static String preset(ApiProviderConfig channel) {
        var messages = channel.protocols.get(ApiProviderConfig.MESSAGES);
        if (messages == null || messages.hostAddress()) return null;
        var responses = channel.protocols.get(ApiProviderConfig.RESPONSES);
        if (responses != null && (responses.hostAddress()
                || !URI.create("https://api.deepseek.com/responses").equals(responses.endpoint())
                || !"deepseek".equals(TARGETS.get(messages.endpoint().toASCIIString())))) return null;
        URI uri = messages.endpoint();
        if (!"bearer".equals(messages.authentication()) || !"https".equals(uri.getScheme())
                || (uri.getPort() != -1 && uri.getPort() != 443)) return null;
        return TARGETS.get("https://" + uri.getHost().toLowerCase(java.util.Locale.ROOT) + uri.getRawPath());
    }

    static QuotaSettings read(Map<?, ?> instance, ApiProviderConfig channel) {
        if (!instance.containsKey("quota")) return OFF;
        if (!(instance.get("quota") instanceof Map<?, ?> q) || q.values().stream().anyMatch(java.util.Objects::isNull)) throw invalid("quota");
        if ("magpie".equals(q.get("source"))) {
            fields(q, "mode", "source", "accountWindows");
            if (channel.protocols.size() != 1 || !"bearer".equals(channel.single().authentication())
                    || !channel.single().endpoint().getRawPath().equals("/v1/messages")
                    || !"https".equals(channel.single().endpoint().getScheme())) throw invalid("quota.endpoint");
            Object ids = q.get("accountWindows");
            if (ids != null && !(ids instanceof List<?>)) throw invalid("quota.accountWindows");
            return new QuotaSettings(text(q.get("mode")), null, null, "magpie", ids == null ? List.of()
                    : ((List<?>) ids).stream().map(ProviderConfig::text).toList());
        }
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
