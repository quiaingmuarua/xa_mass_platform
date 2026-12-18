package com.xa.mass.worker.javase;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Administrative projection only. Never retain a transport, origin, credential or private config. */
public record SupplySummary(int schemaVersion, String hostKey, String deployment, String capturedAt,
                            Map<String, SupplyChannel> apiProviders, Map<String, SupplyInstance> providers) {
    public record SupplyChannel(String authentication, Map<String, String> modelMapping,
                                String definitionId, Long definitionRevision) {
        public SupplyChannel { modelMapping = Map.copyOf(modelMapping); }
    }

    // Inline instances have no channel ID. Their models map to themselves.
    public record SupplyInstance(String apiProvider, String authentication, String usageType, List<String> models,
                           int maxParallel, boolean credentialConfigured) {
        public SupplyInstance { models = List.copyOf(models); }
    }

    public SupplySummary {
        apiProviders = Map.copyOf(apiProviders);
        providers = Map.copyOf(providers);
    }

    @Override public String toString() {
        return "SupplySummary[channels=" + apiProviders.size() + ", instances=" + providers.size() + "]";
    }

    static SupplySummary capture(String host, String deployment, Map<String, ApiProviderConfig> channels,
                                 Map<String, SupplyInstance> instances) {
        var routes = new LinkedHashMap<String, SupplyChannel>();
        var authenticated = new java.util.HashSet<String>();
        instances.values().stream().filter(SupplyInstance::credentialConfigured)
                .forEach(p -> authenticated.add(p.apiProvider()));
        channels.forEach((id, c) -> routes.put(id, new SupplyChannel(
                c.definitionId == null && "http".equals(c.endpoint.getScheme()) && !authenticated.contains(id)
                        ? "none" : c.authentication, c.modelMapping, c.definitionId, c.definitionRevision)));
        int version = channels.values().stream().anyMatch(c -> c.definitionId != null) ? 2 : 1;
        return new SupplySummary(version, host, deployment, Instant.now().toString(), routes, instances);
    }

    Map<String, Object> basic(String mode) {
        var basic = new LinkedHashMap<String, Object>();
        providers.forEach((id, p) -> basic.put(id, Map.of("models", p.models(), "maxParallel", p.maxParallel(),
                "authentication", !p.credentialConfigured() ? "none" : p.apiProvider() == null
                        ? p.authentication() : apiProviders.get(p.apiProvider()).authentication())));
        return Map.of("hostKey", hostKey, "authenticationMode", mode, "providers", basic,
                "workers", providers.values().stream().mapToInt(SupplyInstance::maxParallel).sum());
    }
}
