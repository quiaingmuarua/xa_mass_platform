package com.xa.mass.worker.javase;

import java.util.*;
import static com.xa.mass.worker.javase.ProviderConfig.*;

/** The manager event carries only configuration intent and explicit, credential-free projections. */
public final class HostManagement {
    private HostManagement() {}
    public static final String GROUP = "llm-host-managers";
    public static final String CAPABILITY = "llm.host.manage";
    public static final String EVENT = "extension.worker." + CAPABILITY;
    public static final int LIMIT = 256 * 1024;

    public record RemoteInstance(String apiProvider, String authentication, String usageType, List<String> models,
                           int maxParallel, boolean credentialConfigured, boolean enabled, String state,
                           int connected, int active, String readOnly, Map<String,List<String>> modelsByProtocol) {}
    public record Reply(int schemaVersion, String hostKey, String bootId, long revision, String lastOperationId,
                        String observedAt, Map<String, SupplySummary.SupplyChannel> apiProviders,
                        Map<String, RemoteInstance> providers, Integer next, String error) {}

    public static UUID uuid(Object raw) {
        String value = text(raw);
        UUID parsed = UUID.fromString(value);
        if (!parsed.toString().equals(value)) throw invalid("uuid");
        return parsed;
    }

    public static void validate(Map<String, Object> input, boolean write) {
        var keys = new HashSet<>(List.of("hostKey", "operation"));
        String op = text(input.get("operation"));
        if (write) {
            if (!Set.of("CONFIGURE", "RESIZE", "ENABLE", "DISABLE").contains(op)) throw invalid("operation");
            keys.add("operationId");
            uuid(input.get("operationId"));
            if (op.equals("CONFIGURE") || op.equals("RESIZE")) {
                if (op.equals("CONFIGURE")) keys.add(input.containsKey("modelsByProtocol") ? "modelsByProtocol" : "models");
                if (!input.containsKey("modelsByProtocol") || input.containsKey("maxParallel")) keys.add("maxParallel");
                InstanceChange.apply(Map.of(), op, input);
            }
        } else if (!Set.of("DESCRIBE","OBSERVE").contains(op)) throw invalid("operation");
        if (op.equals("DESCRIBE")) {
            keys.add("offset");
            if (!(input.get("offset") instanceof Long offset) || offset < 0 || offset > Integer.MAX_VALUE)
                throw invalid("offset");
        } else {
            keys.add("providerId");
            if (!ApiProviderConfig.validId(text(input.get("providerId")))) throw invalid("providerId");
        }
        if (!op.equals("DESCRIBE") || !Long.valueOf(0).equals(input.get("offset"))) {
            keys.addAll(List.of("bootId", "expectedRevision"));
            uuid(input.get("bootId"));
            if (!(input.get("expectedRevision") instanceof Long n) || n < 1) throw invalid("revision");
        }
        if (!input.keySet().equals(keys) || text(input.get("hostKey")).length() > 128) throw invalid("management");
    }
}
