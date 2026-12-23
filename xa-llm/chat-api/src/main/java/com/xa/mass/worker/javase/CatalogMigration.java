package com.xa.mass.worker.javase;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Offline, operator-reviewed conversion. The normal runtime never loads either legacy schema. */
public final class CatalogMigration {
    private CatalogMigration() {}
    private static final Gson JSON = new Gson();

    private record Route(String channel, Set<String> models) {}
    private record OldGroup(String name, String description, boolean enabled, Map<String, Route> routes) {}
    private record OldPolicy(Map<String, OldGroup> groups, Map<String, String> members, String recommended) {}
    // The credential material itself must not be projected into a migration report.
    private record Owner(String owner) {}
    private record Legacy(int schemaVersion, long revision, OldPolicy policy, Map<String, Owner> keys,
                          Consumption.Approvals remote) {}
    private record Member(String previousGroup, Map<String, Set<String>> previous,
                          String nextGroup, Map<String, Set<String>> next, int retiredKeys) {}
    private record Target(String mode, long revision, Map<String, String> mapping) {}
    private record Inventory(String hostKey, String providerId, String definitionId, long definitionRevision,
                             Set<String> models, Set<String> workerIds) {}
    private record Result(String confirmation, ModelGroups policy, Map<String, Member> members,
                          Map<String,SupplyDefinitions.ActualModel> models, String defaultModel,
                          Map<String,Set<String>> previousUserLimits, List<Inventory> supply,
                          Map<String, Target> channels, List<String> needsIdentityReview,
                          List<String> needsApproval, int retiredKeys) {}

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    private static byte[] read(Path directory, String name) throws Exception {
        require(Files.isRegularFile(directory.resolve(name + ".enc"), LinkOption.NOFOLLOW_LINKS),
                "Missing protected document");
        try (var store = name.equals("definitions") ? ManagedSupplyStore.definitions(directory, null)
                : ManagedSupplyStore.consumption(directory, null)) {
            return store.load();
        }
    }

    private static SupplyDefinitions.Directory convert(byte[] raw, JsonObject manifest, Map<String, Set<String>> access,
                                                        List<String> review) {
        var root = JSON.fromJson(new String(raw, UTF_8), JsonObject.class);
        int schema = root.get("schemaVersion").getAsInt();
        require(schema == 1 || schema == 2, "Expected legacy definitions");
        var models = root.getAsJsonObject("actualModels");
        var makers = root.getAsJsonObject("modelProviders");
        var extra = manifest.getAsJsonObject("makers");
        if (extra != null) extra.entrySet().forEach(e -> {
            require(!makers.has(e.getKey()), "Maker already registered");
            makers.add(e.getKey(), JSON.toJsonTree(Map.of("displayName", e.getValue().getAsString())));
        });
        var fixes = manifest.getAsJsonObject("model-providers");
        for (var item : manifest.getAsJsonArray("models")) {
            var model = item.getAsJsonObject();
            require(Set.of("id", "allowed-user-ids", "coding-only", "aliases", "model-provider", "refill-count")
                    .containsAll(model.keySet()), "Unknown static model field");
            var id = model.get("id").getAsString();
            require(!access.containsKey(id), "Duplicate static model");
            Set<String> users = null;
            if (model.has("allowed-user-ids")) {
                users = new TreeSet<>();
                for (var u : model.getAsJsonArray("allowed-user-ids")) users.add(u.getAsString());
            }
            access.put(id, users);
            if (!models.has(id)) {
                review.add(id + " (static only)");
                models.add(id, new JsonObject());
            }
            var target = models.getAsJsonObject(id);
            if (model.has("model-provider")) {
                require(!target.has("modelProvider") || target.get("modelProvider").equals(model.get("model-provider")),
                        "Conflicting static and registered provider for " + id);
                target.add("modelProvider", model.get("model-provider"));
            }
            if (model.has("coding-only"))
                require(model.getAsJsonPrimitive("coding-only").isBoolean(), "Expected a boolean coding-only flag");
            target.addProperty("codingOnly", model.has("coding-only") && model.get("coding-only").getAsBoolean());
            target.add("aliases", model.has("aliases") ? model.get("aliases") : JSON.toJsonTree(List.of()));
        }
        for (String id : models.keySet()) {
            var target = models.getAsJsonObject(id);
            if (id.contains("/")) review.add(id + " (preserved literal ID)");
            if (!access.containsKey(id)) {
                review.add(id + " (previously unlisted, no automatic grant)");
                target.addProperty("codingOnly", false);
                target.add("aliases", JSON.toJsonTree(List.of()));
            }
            if (fixes != null && fixes.has(id)) {
                require(!target.has("modelProvider"), "Cannot replace a registered provider");
                target.add("modelProvider", fixes.get(id));
                review.add(id + " (provider supplied by operator)");
            }
            require(target.has("modelProvider"), "Missing provider for " + id);
        }
        root.addProperty("schemaVersion", 3);
        root.addProperty("revision", Math.incrementExact(root.get("revision").getAsLong()));
        root.addProperty("makersLocked", true);
        if (schema == 1 && !root.has("desktopMappings")) root.add("desktopMappings", new JsonObject());
        root.addProperty("defaultModel", manifest.has("default-model") ? manifest.get("default-model").getAsString() : "");
        var d = JSON.fromJson(root, SupplyDefinitions.Directory.class);
        SupplyDefinitions.Catalog.build(d, ignored -> {});
        return d;
    }

    private static Map<String, Set<String>> eligible(String owner, OldGroup group, SupplyDefinitions.Directory d,
                                                     Map<String, Set<String>> access) {
        var result = new TreeMap<String, Set<String>>();
        if (group == null || !group.enabled) return result;
        group.routes.forEach((maker, route) -> {
            var channel = d.apiProviders().get(route.channel);
            for (String model : route.models) {
                if (channel == null || !channel.modelMapping().containsKey(model) || !access.containsKey(model)
                        || !maker.equals(d.actualModels().get(model).modelProvider())) continue;
                var allowed = access.get(model);
                if (allowed == null || allowed.contains(owner))
                    result.computeIfAbsent(route.channel, ignored -> new TreeSet<>()).add(model);
            }
        });
        return result;
    }

    private static ModelGroups suggest(OldPolicy old, Map<String, Map<String, Set<String>>> scopes) {
        var groups = new TreeMap<String, ModelGroups.Group>();
        var members = new TreeMap<String, String>();
        var ids = new HashMap<Map<String, Set<String>>, String>();
        scopes.forEach((owner, scope) -> {
            if (scope.isEmpty()) return;
            var id = ids.computeIfAbsent(scope, models -> {
                String key = "verified-" + (groups.size() + 1);
                var grants = new TreeMap<String, ModelGroups.Grant>();
                models.forEach((channel, subset) -> grants.put(channel, new ModelGroups.Grant("selected", subset)));
                var original = old.groups.get(old.members.get(owner));
                groups.put(key, new ModelGroups.Group(key, key, original.name, true, 1, grants, Map.of()));
                return key;
            });
            members.put(owner, id);
        });
        return new ModelGroups(groups, members, "");
    }

    private static List<Inventory> inventory(JsonObject manifest, SupplyDefinitions.Directory directory) {
        if (!manifest.has("supply")) return List.of();
        var result = new ArrayList<Inventory>();
        var identities = new HashSet<List<String>>();
        var workers = new HashSet<String>();
        for (var row : manifest.getAsJsonArray("supply")) {
            require(row.getAsJsonObject().keySet().equals(Set.of("hostKey", "providerId", "definitionId",
                    "definitionRevision", "models", "workerIds")), "Expected a sanitized supply inventory");
            var item = JSON.fromJson(row, Inventory.class);
            var channel = directory.apiProviders().get(item.definitionId);
            require(channel != null && item.definitionRevision > 0
                    && item.definitionRevision <= channel.definitionRevision()
                    && ApiProviderConfig.validId(item.hostKey) && ApiProviderConfig.validId(item.providerId)
                    && identities.add(List.of(item.hostKey, item.providerId))
                    && !item.models.isEmpty() && channel.modelMapping().keySet().containsAll(item.models)
                    && item.models.size() == row.getAsJsonObject().getAsJsonArray("models").size()
                    && item.workerIds.size() == row.getAsJsonObject().getAsJsonArray("workerIds").size()
                    && item.workerIds.stream().allMatch(id -> !id.isBlank() && workers.add(id)),
                    "Unexpected Host, revision, instance subset or Worker identity");
            result.add(item);
        }
        return result;
    }

    static String run(Path definitions, Path consumption, Path input, Path output, String confirmation) throws Exception {
        byte[] raw = read(definitions, "definitions");
        byte[] state = read(consumption, "consumption");
        String source = Files.readString(input);
        ProviderConfig.object(source);
        var manifest = JSON.fromJson(source, JsonObject.class);
        require(Set.of("models", "default-model", "makers", "model-providers", "policy", "supply").containsAll(manifest.keySet()),
                "Unknown manifest field");
        var legacy = JSON.fromJson(new String(state, UTF_8), Legacy.class);
        require((legacy.schemaVersion == 2 || legacy.schemaVersion == 3) && legacy.revision >= 0,
                "Expected legacy consumption schema 2 or 3");
        var access = new TreeMap<String, Set<String>>();
        var review = new ArrayList<String>();
        var d = convert(raw, manifest, access, review);
        var previous = legacy.policy;
        require(previous.groups.keySet().containsAll(previous.members.values()), "Invalid membership");
        var owners = new TreeMap<String, Integer>();
        legacy.keys.values().forEach(k -> owners.merge(k.owner, 1, Integer::sum));
        var oldAccess = new TreeMap<String, Map<String, Set<String>>>();
        previous.members.forEach((owner, id) -> oldAccess.put(owner, eligible(owner, previous.groups.get(id), d, access)));
        var policy = manifest.has("policy") ? JSON.fromJson(manifest.get("policy"), ModelGroups.class)
                : suggest(previous, oldAccess);
        policy.groups().values().forEach(g -> g.validate(d));
        var report = new TreeMap<String, Member>();
        var people = new TreeSet<>(owners.keySet());
        people.addAll(previous.members.keySet());
        people.addAll(policy.members().keySet());
        for (String owner : people) {
            var next = new TreeMap<String, Set<String>>();
            var group = policy.forUser(owner);
            if (group != null && group.enabled()) group.choices(d).forEach((id, channel) ->
                    next.put(id, new TreeSet<>(channel.models().keySet())));
            report.put(owner, new Member(previous.members.getOrDefault(owner, ""), oldAccess.getOrDefault(owner, Map.of()),
                    policy.members().getOrDefault(owner, ""), next, owners.getOrDefault(owner, 0)));
        }
        var channels = new TreeMap<String, Target>();
        d.apiProviders().forEach((id, channel) -> channels.put(id, new Target(channel.addressMode(),
                channel.definitionRevision(), new TreeMap<>(channel.modelMapping()))));
        var pending = new ArrayList<String>();
        for (var approval : legacy.remote.approvals()) {
            if (approval.review() == null) pending.add(approval.hostKey() + "/" + approval.apiProvider());
            else require(legacy.schemaVersion == 3, "Unexpected legacy approval format");
        }
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update("xa-llm-offline-v4".getBytes(UTF_8));
        for (byte[] part : List.of(raw, state, source.getBytes(UTF_8)))
            digest.update(MessageDigest.getInstance("SHA-256").digest(part));
        var stamp = HexFormat.of().formatHex(digest.digest());
        var limits = new TreeMap<>(access);
        limits.values().removeIf(Objects::isNull);
        var supply = inventory(manifest, d);
        if (supply.isEmpty()) review.add("No supply inventory supplied. Verify Host adoption and Worker IDs separately.");
        var result = new Result(stamp, policy, report, new TreeMap<>(d.actualModels()), d.defaultModel(),
                limits, supply, channels, review, pending, legacy.keys.size());
        if (output != null) {
            require(stamp.equals(confirmation), "Source or plan changed since review");
            require(output.isAbsolute() && !Files.exists(output, LinkOption.NOFOLLOW_LINKS)
                    && output.getParent().toRealPath().equals(output.getParent())
                    && !output.startsWith(definitions) && !output.startsWith(consumption), "Require a new independent target");
            var stage = Files.createTempDirectory(output.getParent(), ".xa-llm-candidate-");
            var next = Map.of("schemaVersion", 4, "revision", Math.incrementExact(legacy.revision),
                    "policy", policy, "keys", Map.of(), "remote", legacy.remote);
            try (var defs = ManagedSupplyStore.definitions(stage.resolve("definitions"), JSON.toJson(d).getBytes(UTF_8));
                 var keys = ManagedSupplyStore.consumption(stage.resolve("consumption"), JSON.toJson(next).getBytes(UTF_8))) {
                defs.load();
                keys.load();
            }
            try (var defs = new SupplyDefinitions(stage.resolve("definitions"), true);
                 var keys = new Consumption(stage.resolve("consumption"), defs, () -> null)) {
                require(defs.read().equals(d) && keys.approvals().equals(legacy.remote), "Candidate validation failed");
            }
            Files.move(stage, output);
        }
        return JSON.toJson(result);
    }

    public static void main(String[] args) {
        try {
            require(args.length == 3 || args.length == 5, "Usage: DEFINITIONS CONSUMPTION MANIFEST [OUTPUT CONFIRMATION]");
            System.out.println(run(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]),
                    args.length == 5 ? Path.of(args[3]) : null, args.length == 5 ? args[4] : null));
        } catch (Exception failure) {
            System.err.println(failure.getClass() == IllegalArgumentException.class
                    ? failure.getMessage() : "Migration failed. Verify source format, integrity, permissions and candidate path.");
            System.exit(1);
        }
    }
}
