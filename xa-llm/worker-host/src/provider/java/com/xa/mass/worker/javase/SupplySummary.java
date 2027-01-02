package com.xa.mass.worker.javase;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Administrative projection only. Never retain a transport, origin, credential or private config. */
public record SupplySummary(int schemaVersion, String hostKey, String deployment, String capturedAt,
                            Map<String, SupplyChannel> apiProviders, Map<String, SupplyInstance> providers) {
    public record Protocol(String authentication, Map<String,String> modelMapping) {}
    public record SupplyChannel(String authentication, Map<String, String> modelMapping,
                                String definitionId, Long definitionRevision, Map<String,Protocol> protocols) {}

    // Inline instances have no channel ID. Their models map to themselves.
    public record SupplyInstance(String apiProvider, String authentication, String usageType, List<String> models,
                           int maxParallel, boolean credentialConfigured, Map<String,List<String>> modelsByProtocol) {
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
        channels.forEach((id, c) -> {
            var protocols = new LinkedHashMap<String,Protocol>();
            c.protocols.forEach((name,r) -> protocols.put(name,new Protocol(
                    c.definitionId == null && "http".equals(r.endpoint().getScheme()) && !authenticated.contains(id)
                            ? "none" : r.authentication(), r.modelMapping())));
            var only = protocols.size() == 1 ? protocols.values().iterator().next() : null;
            routes.put(id,new SupplyChannel(only == null ? null : only.authentication(),
                    only == null ? null : only.modelMapping(), c.definitionId, c.definitionRevision,
                    only == null ? Map.copyOf(protocols) : null));
        });
        int version = channels.values().stream().anyMatch(c -> c.definitionId != null) ? 2 : 1;
        return new SupplySummary(version, host, deployment, Instant.now().toString(), routes, instances);
    }

    Map<String, Object> basic(String mode) {
        var basic = new LinkedHashMap<String, Object>();
        providers.forEach((id, p) -> basic.put(id, Map.of("models", p.models(), "maxParallel", p.maxParallel(),
                "authentication", !p.credentialConfigured() ? "none" : p.apiProvider() == null
                        ? p.authentication() : java.util.Objects.requireNonNullElse(apiProviders.get(p.apiProvider()).authentication(), "per-protocol"))));
        return Map.of("hostKey", hostKey, "authenticationMode", mode, "providers", basic,
                "workers", providers.values().stream().mapToInt(SupplyInstance::maxParallel).sum());
    }
}
