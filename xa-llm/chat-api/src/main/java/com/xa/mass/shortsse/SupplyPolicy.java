package com.xa.mass.shortsse;

import com.xa.mass.server.task.directory.TaskUserId;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** XA LLM supply protection. Percentages limit eligible replicas, never reserve requests. */
public record SupplyPolicy(boolean enabled, boolean officialEnabled, @DefaultValue("60s") Duration checkInterval,
                           List<Threshold> thresholds, List<Binding> instances, List<String> magpieOrigins) {
    public boolean httpEnabled() { return officialEnabled || !magpieOrigins.isEmpty(); }
    @io.swagger.v3.oas.annotations.media.Schema(name = "LlmQuotaThreshold")
    public record Threshold(int remainingPercent, int capacityPercent) {}
    public record Binding(String hostKey, String providerId, boolean builtIn, String providerUserId, Path quotaFile) {
        public Binding {
            if (!InstanceCooldownController.Instance.valid(hostKey, providerId)
                    || quotaFile == null || !quotaFile.isAbsolute() || quotaFile.getFileName() == null)
                throw new IllegalArgumentException("Supply policy requires an instance and absolute quota file");
            quotaFile = quotaFile.normalize();
            if (providerUserId != null) {
                if (builtIn) throw new IllegalArgumentException("Built-in supply cannot bind a supplier account");
                providerUserId = TaskUserId.normalize(providerUserId);
            }
        }
        InstanceCooldownController.Instance identity() {
            return new InstanceCooldownController.Instance(hostKey, providerId, builtIn);
        }
    }

    public SupplyPolicy {
        if (checkInterval.compareTo(Duration.ofSeconds(1)) < 0 || checkInterval.compareTo(Duration.ofHours(1)) > 0)
            throw new IllegalArgumentException("Supply policy check-interval must be between 1s and 1h");
        thresholds = thresholds == null ? List.of(new Threshold(20, 50), new Threshold(5, 25))
                : thresholds.stream().sorted(Comparator.comparingInt(Threshold::remainingPercent).reversed()).toList();
        int remaining = 100, capacity = 100;
        for (var t : thresholds) {
            if (t.remainingPercent <= 0 || t.remainingPercent >= remaining ||
                    t.capacityPercent <= 0 || t.capacityPercent >= capacity)
                throw new IllegalArgumentException("Supply thresholds must decrease together within 1..99");
            remaining = t.remainingPercent;
            capacity = t.capacityPercent;
        }
        instances = instances == null ? List.of() : List.copyOf(instances);
        magpieOrigins = magpieOrigins == null ? List.of() : magpieOrigins.stream()
                .map(com.xa.mass.worker.javase.MagpieCatalog::origin).distinct().toList();
        if ((officialEnabled || !magpieOrigins.isEmpty()) && checkInterval.compareTo(Duration.ofMinutes(1)) < 0)
            throw new IllegalArgumentException("HTTP quota checks require check-interval >= 60s");
        if (enabled && !officialEnabled && magpieOrigins.isEmpty() && instances.isEmpty() ||
                instances.stream().map(Binding::identity).distinct().count() != instances.size() ||
                instances.stream().map(Binding::quotaFile).distinct().count() != instances.size())
            throw new IllegalArgumentException("Supply policy requires distinct instances and quota files");
    }

    record Decision(int percent, String reason) {
        int keep(int count) { return Math.ceilDiv(count * percent, 100); }
    }

    Decision decide(ProviderQuotaSource.Quota quota) {
        if (!quota.limited().isEmpty()) return new Decision(0, quota.limited().getFirst());
        if (Boolean.FALSE.equals(quota.available())) return new Decision(0, "unavailable");
        var decision = new Decision(100, null);
        for (var window : quota.windows()) {
            // Go reports integer percentages. Only rate-limited confirms exhaustion at a rounded 100%.
            var remaining = window.remaining();
            if (remaining.signum() == 0 && Boolean.TRUE.equals(quota.available())) {
                if (!thresholds.isEmpty()) decision = new Decision(thresholds.getLast().capacityPercent(), window.id());
                continue;
            }
            decision = limit(decision, window.id(), remaining, window.limit());
        }
        var balance = quota.balance();
        return balance == null ? decision : limit(decision, "balance", balance.remaining(), balance.reference());
    }

    private Decision limit(Decision strictest, String reason, BigDecimal remaining, BigDecimal total) {
        if (strictest.percent == 0) return strictest;
        if (remaining.signum() == 0) return new Decision(0, reason);
        if (total == null) return strictest;
        int percent = 100;
        for (var threshold : thresholds)
            if (remaining.movePointRight(2).compareTo(total.multiply(BigDecimal.valueOf(threshold.remainingPercent))) <= 0)
                percent = threshold.capacityPercent;
        return percent < strictest.percent ? new Decision(percent, reason) : strictest;
    }
}
