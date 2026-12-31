package nightly;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.ToNumberPolicy;
import com.google.gson.reflect.TypeToken;
import com.xa.mass.client.RuntimeApiException;
import com.xa.mass.client.RuntimeClient;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static nightly.RuntimeCaller.env;

/** The one-time administrator, entirely separate from daily Host and Consumer credentials. */
final class RegistrationSetup {
    static final Gson JSON = new GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create();
    static final String PROJECT = "batch-checks";
    static final String CHECK = "provider-registration";
    static final String EVENT = "extension.worker.provider.registration";
    static final String SELECTOR = "worker.provider.registration";
    static final String LABEL = "Provider registration";
    static final int STOCK = 8;
    private static final Map<String, Object> SPEC = Map.of("dimensions", List.of(Map.of(
            "name", "checkProfile", "propertyKey", "checkProfile", "source", "worker", "required", true)));

    static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    static void reportFailure(Map<String, Object> evidence, Exception failure) {
        evidence.put("passed", false);
        if (failure instanceof RuntimeApiException api) {
            evidence.put("outcomeUnconfirmed", api.outcomeUnconfirmed());
            evidence.put("httpStatus", api.status());
            evidence.put("errorCode", api.code());
            evidence.put("requestId", api.requestId());
        }
        System.err.println("REGISTRATION_DIAGNOSTIC " + JSON.toJson(evidence));
    }

    static JsonObject json(Object value) { return JSON.toJsonTree(value).getAsJsonObject(); }
    static Map<String, Object> map(JsonObject value) { return JSON.fromJson(value, new TypeToken<Map<String, Object>>() {}); }

    private static JsonObject declaration(String group) {
        return json(Map.of("label", LABEL, "workerGroupId", group, "checkType", "registration-v1", "unitPricePoints", "0.000001",
                "parameters", Map.of(), "execution", Map.of("eventCode", EVENT, "seedsPerItem", 1,
                        "workerSelector", Map.of("executorName", SELECTOR, "input", Map.of()),
                        "refill", List.of(Map.of("poolName", CHECK, "target", Map.of(), "count", STOCK)))));
    }

    static JsonObject find(JsonArray rows, String key, String id) {
        JsonObject found = null;
        for (var entry : rows) {
            var row = entry.getAsJsonObject();
            if (row.get(key).getAsString().equals(id)) {
                require(found == null, "Duplicate " + key);
                found = row;
            }
        }
        return found;
    }

    static JsonObject verifyCatalog(RuntimeClient operator, String group) {
        var catalog = json(operator.batchChecks().catalog());
        require(PROJECT.equals(catalog.get("projectId").getAsString()), "Unexpected Batch Checks Project");
        var entry = find(catalog.getAsJsonArray("checks"), "checkId", CHECK);
        require(entry != null, "Registration check is not active");
        var expected = declaration(group);
        for (String key : List.of("label", "workerGroupId", "checkType", "unitPricePoints", "execution")) {
            require(expected.get(key).equals(entry.get(key)), "Unexpected active registration " + key);
        }
        var dims = entry.getAsJsonArray("targetDimensions");
        var dimension = find(dims, "name", "checkProfile");
        require(dims.size() == 1 && dimension != null && "worker".equals(dimension.get("source").getAsString())
                && "checkProfile".equals(dimension.get("propertyKey").getAsString())
                && (!dimension.has("pinnedValues") || dimension.get("pinnedValues").isJsonNull()
                    || dimension.getAsJsonArray("pinnedValues").isEmpty()), "Unexpected eligibility dimension");
        return entry;
    }

    static void configure(boolean inspectOnly) throws Exception {
        var url = URI.create(env("URL"));
        var group = env("GROUP");
        var keyFile = System.getenv("XA_NIGHTLY_ADMIN_KEY_FILE");
        String adminKey = keyFile == null ? env("ADMIN_KEY") : Files.readString(Path.of(keyFile)).strip();
        String batchKey = System.getenv("XA_NIGHTLY_BATCH_KEY_FILE");
        try (var admin = new RuntimeClient(url, adminKey);
             var operator = batchKey == null ? null : new RuntimeClient(url, Files.readString(Path.of(batchKey)).strip())) {
            require(admin.me().permissions().contains("platform.manage"), "Expected administrator");
            if (operator != null) require(operator.me().userId().equals(env("BATCH_OWNER")), "Unexpected Batch Checks consumer");
            var ops = admin.operations();
            var descriptor = groupDescriptor(admin, group);
            var events = new ArrayList<>(List.of(JSON.fromJson(descriptor.get("eventCodes"), String[].class)));
            require(events.contains("extension.worker.invoice.total"), "Invoice event missing from existing Group");
            JsonObject pool = find(json(ops.pools()).getAsJsonArray("pools"), "poolName", CHECK);
            var configuration = json(admin.batchChecks().configuration());
            String backup = System.getenv("XA_NIGHTLY_SETUP_SNAPSHOT");
            if (backup != null && !backup.isBlank()) {
                var snapshot = new JsonObject();
                snapshot.add("group", descriptor);
                snapshot.add("pool", pool);
                snapshot.add("configuration", configuration);
                Files.writeString(Path.of(backup), JSON.toJson(snapshot), StandardOpenOption.CREATE_NEW);
            }
            if (inspectOnly) {
                System.out.println(JSON.toJson(Map.of("passed", true, "group", group, "eventPresent", events.contains(EVENT),
                        "poolPresent", pool != null, "activeFingerprint", configuration.getAsJsonObject("effective").get("fingerprint"))));
                return;
            }
            var saved = configuration.getAsJsonObject("saved");
            var effective = configuration.getAsJsonObject("effective");
            var original = effective.getAsJsonObject("configuration");
            var expected = original.deepCopy();
            var checks = expected.getAsJsonObject("checks");
            var check = declaration(group);
            boolean newCheck = !checks.has(CHECK);
            require(newCheck || checks.get(CHECK).equals(check), "An active registration check has a different definition");
            checks.add(CHECK, check);
            var persisted = saved.getAsJsonObject("configuration");
            require(persisted.equals(original) || persisted.equals(expected), "Unrelated saved edits awaiting activation");
            if (pool != null) verifyPool(pool, group);
            if (!events.contains(EVENT)) {
                events.add(EVENT);
                ops.updateWorkerGroup(group, map(descriptor.getAsJsonObject("attributes")), events);
                var verified = groupDescriptor(admin, group);
                var actualEvents = List.of(JSON.fromJson(verified.get("eventCodes"), String[].class));
                require(verified.get("attributes").equals(descriptor.get("attributes"))
                        && actualEvents.size() == events.size() && actualEvents.containsAll(events), "Group readback differs");
            }
            if (pool == null) {
                ops.createPool(CHECK, "TARGET", SELECTOR, List.of(group), SPEC);
                verifyPool(find(json(ops.pools()).getAsJsonArray("pools"), "poolName", CHECK), group);
            }
            if (!persisted.equals(expected)) {
                saved = json(admin.batchChecks().saveConfiguration(saved.get("fingerprint").getAsString(), map(expected)))
                        .getAsJsonObject("saved");
                require(expected.equals(saved.get("configuration")), "Saved check readback differs");
            }
            if (newCheck) {
                if (operator != null) {
                    require(find(json(operator.batchChecks().catalog()).getAsJsonArray("checks"), "checkId", CHECK) == null,
                            "Pending check unexpectedly active");
                    try {
                        operator.batchChecks().create("before-" + java.util.UUID.randomUUID(), CHECK, "CN", Map.of());
                        throw new IllegalStateException("An unactivated check accepted a Task");
                    } catch (RuntimeApiException denied) {
                        require(denied.status() == 400, "Unexpected unactivated check response");
                    }
                }
                admin.batchChecks().activateConfiguration(saved.get("fingerprint").getAsString());
            }
            var after = json(admin.batchChecks().configuration());
            require(after.get("saved").equals(after.get("effective"))
                    && expected.equals(after.getAsJsonObject("effective").get("configuration")), "Activation readback differs");
            verifyCatalog(operator == null ? admin : operator, group);
            System.out.println(JSON.toJson(Map.of("passed", true, "checkId", CHECK, "pool", CHECK, "group", group,
                    "firstActivation", newCheck, "operatorCatalogVerified", operator != null,
                    "activeFingerprint", after.getAsJsonObject("effective").get("fingerprint"))));
        } catch (Exception failure) {
            reportFailure(new LinkedHashMap<>(), failure);
            throw failure;
        }
    }

    private static JsonObject groupDescriptor(RuntimeClient client, String id) {
        var rows = json(client.operations().workerGroups(List.of(id))).getAsJsonArray("workerGroups");
        var group = find(rows, "workerGroupId", id);
        require(group != null && rows.size() == 1, "Provider Group is not registered");
        return group;
    }

    private static void verifyPool(JsonObject row, String group) {
        require(row != null && "TARGET".equals(row.get("type").getAsString())
                && SELECTOR.equals(row.get("functionName").getAsString())
                && JSON.toJsonTree(List.of(group)).equals(row.get("workerGroupIds"))
                && JSON.toJsonTree(SPEC).equals(row.get("spec")), "Existing Pool differs from the registration policy");
    }
}
