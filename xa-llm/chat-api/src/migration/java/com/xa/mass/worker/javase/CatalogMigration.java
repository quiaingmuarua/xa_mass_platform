package com.xa.mass.worker.javase;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Offline, operator-reviewed conversion. The normal runtime never loads either legacy schema. */
public final class CatalogMigration {
    private CatalogMigration() {}
    private static final Gson JSON = new Gson();

    private record Route(String channel, Set<String> models) {}
    private record OldGroup(String name, String description, boolean enabled, Map<String, Route> routes) {}
    private record OldPolicy(Map<String, OldGroup> groups, Map<String, String> members, String recommended) {}
    private record OldKey(String keyId, String name, long revision, String createdAt) {}
    private record Owner(String owner,String hash,OldKey key) {}
    private record Legacy(int schemaVersion, long revision, OldPolicy policy, Map<String, Owner> keys,
                          Consumption.Approvals remote) {}
    record Converted(SupplyDefinitions.Directory directory, Consumption.State state) {
        @Override public String toString() { return "Converted[private]"; }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    static SupplyDefinitions.Directory directory(JsonObject root) {
        // Legacy files have exactly one route. Convert once, before validating the live contract.
        for (var value : root.getAsJsonObject("apiProviders").entrySet()) {
            var channel = value.getValue().getAsJsonObject();
            if (channel.has("protocols")) throw new IllegalArgumentException("Expected a single legacy protocol");
            var protocol = channel.has("protocol") ? channel.remove("protocol").getAsString() : ApiProviderConfig.MESSAGES;
            var protocols = new JsonObject();
            var route = new JsonObject();
            for (String key : List.of("addressMode","endpoint","authentication","modelMapping"))
                if (channel.has(key)) route.add(key,channel.remove(key));
            protocols.add(protocol,route);
            channel.add("protocols",protocols);
        }
        return JSON.fromJson(root, SupplyDefinitions.Directory.class);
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
            require(Set.of("id", "allowed-user-ids", "aliases", "model-provider", "refill-count")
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
            target.add("aliases", model.has("aliases") ? model.get("aliases") : JSON.toJsonTree(List.of()));
        }
        for (String id : models.keySet()) {
            var target = models.getAsJsonObject(id);
            if (id.contains("/")) review.add(id + " (preserved literal ID)");
            if (!access.containsKey(id)) {
                review.add(id + " (previously unlisted, no automatic grant)");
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
        var d = directory(root);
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
                if (channel == null || !channel.modelIds().contains(model) || !access.containsKey(model)
                        || !maker.equals(d.actualModels().get(model).modelProvider())) continue;
                var allowed = access.get(model);
                if (allowed == null || allowed.contains(owner))
                    result.computeIfAbsent(route.channel, ignored -> new TreeSet<>()).add(model);
            }
        });
        return result;
    }

    static Converted translate(byte[] definitions, byte[] consumption, JsonObject manifest) {
        var old = JSON.fromJson(new String(consumption, UTF_8), Legacy.class);
        require(old.schemaVersion == 2 || old.schemaVersion == 3, "Unknown legacy authorization");
        require(manifest.has("models"), "Missing complete legacy model declaration");
        var access = new TreeMap<String, Set<String>>();
        var d = convert(definitions, manifest, access, new ArrayList<>());
        var previous = old.policy;
        require(previous.groups.keySet().containsAll(previous.members.values()), "Invalid legacy membership");
        var groups = new TreeMap<String,ModelGroups.Group>();
        for (var entry : previous.groups.entrySet()) {
            var group = entry.getValue();
            var combined = new TreeMap<String,Set<String>>();
            var defaults = new TreeMap<String,String>();
            for (var route : group.routes.entrySet()) {
                var channel = d.apiProviders().get(route.getValue().channel);
                require(channel != null, "Missing legacy channel");
                for (var model : route.getValue().models) {
                    // A registered exit missing from the old static catalog was unreachable.
                    // Only an explicitly reviewed policy may omit this dormant declaration.
                    require((access.containsKey(model) || manifest.has("policy"))
                            && channel.modelIds().contains(model)
                            && route.getKey().equals(d.actualModels().get(model).modelProvider()),
                            "Unresolved model or exit in group " + entry.getKey());
                    combined.computeIfAbsent(route.getValue().channel,k -> new TreeSet<>()).add(model);
                }
                defaults.put(route.getKey(),route.getValue().channel);
            }
            var grants = new TreeMap<String,ModelGroups.Grant>();
            combined.forEach((channel,models) -> grants.put(channel,new ModelGroups.Grant("selected",models)));
            groups.put(entry.getKey(),new ModelGroups.Group(entry.getKey(),group.name,group.description,
                    group.enabled,1,grants,defaults));
        }
        var policy = manifest.has("policy") ? JSON.fromJson(manifest.get("policy"),ModelGroups.class)
                : new ModelGroups(groups,previous.members,previous.recommended);
        policy.groups().forEach((id, g) -> {
            require(id.equals(g.id()), "Mismatched reviewed group identity");
            g.validate(d);
            if (manifest.has("policy")) {
                for (var entry : g.channels().entrySet()) {
                    require("selected".equals(entry.getValue().scope())
                            && access.keySet().containsAll(entry.getValue().models()),
                            "Reviewed grant includes an unlisted model or an open-ended channel");
                }
            }
        });
        require(policy.groups().keySet().containsAll(previous.groups.keySet())
                && policy.members().keySet().equals(previous.members.keySet())
                && Objects.equals(policy.recommended(),previous.recommended),
                "Reviewed policy must preserve groups, users and recommendation");
        var differences = new TreeSet<String>();
        var people = new TreeSet<>(previous.members.keySet());
        people.addAll(policy.members().keySet());
        old.keys.values().forEach(k -> people.add(k.owner));
        var migrated = new TreeMap<String,Consumption.Credential>();
        for (String owner : people) {
            var source = previous.groups.get(previous.members.get(owner));
            var before = eligible(owner,source,d,access);
            var target = policy.forUser(owner);
            var after = new TreeMap<String,Set<String>>();
            if (target != null && target.enabled()) target.choices(d).forEach((id,channel) ->
                    after.put(id,new TreeSet<>(channel.models().keySet())));
            var assignments = new TreeMap<String,String>();
            boolean equivalent = before.equals(after) && (source == null ? target == null :
                    target != null && source.enabled == target.enabled());
            for (var route : after.entrySet()) for (var model : route.getValue()) {
                var maker = d.actualModels().get(model).modelProvider();
                String prior = assignments.put(maker,route.getKey());
                equivalent &= prior == null || prior.equals(route.getKey());
            }
            if (!equivalent) differences.add("user=" + owner + " old=" + before + " new=" + after);
            for (var entry : old.keys.entrySet()) {
                var value = entry.getValue();
                if (!owner.equals(value.owner)) continue;
                var key = value.key;
                if (!equivalent || !entry.getKey().equals(key.keyId) || !value.hash.matches("[a-f0-9]{64}")) {
                    differences.add("key=" + entry.getKey() + " user=" + owner);
                    continue;
                }
                migrated.put(key.keyId,new Consumption.Credential(owner,value.hash,new Consumption.PersonalKey(
                        key.keyId,key.name,key.revision,key.createdAt,assignments,Set.of())));
            }
        }
        if (!differences.isEmpty()) throw new ScopeConflict(String.join(" / ",differences));
        require(migrated.size() == old.keys.size(), "Legacy key count mismatch");
        return new Converted(d,new Consumption.State(4,old.revision,policy,migrated,old.remote));
    }

    static final class ScopeConflict extends IllegalArgumentException {
        ScopeConflict(String message) { super(message); }
    }
}
