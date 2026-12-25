package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.SupplyDefinitions.Directory;
import java.util.*;

/** Grants are per channel. A maker choice belongs to a personal key, never to membership. */
public record ModelGroups(Map<String, Group> groups, Map<String, String> members, String recommended) {
    static final ModelGroups EMPTY = new ModelGroups(Map.of(), Map.of(), "");

    public record Grant(String scope, Set<String> models) {
        public Grant {
            models = Collections.unmodifiableSet(new TreeSet<>(models));
            if (!("all".equals(scope) && models.isEmpty() || "selected".equals(scope) && !models.isEmpty())
                    || models.size() > 100 || !models.stream().allMatch(MessagesModelToken::validName))
                throw invalid("models");
        }
        public Set<String> covered(SupplyDefinitions.ApiProvider target) {
            return scope.equals("all") ? target.modelMapping().keySet() : models;
        }
        boolean includes(String model) { return scope.equals("all") || models.contains(model); }
    }

    public record Group(String id, String name, String description, boolean enabled, long revision,
                        Map<String, Grant> channels, Map<String, String> defaults) {
        public Group {
            if (!ApiProviderConfig.validId(id) || revision < 1 || text(name).length() > 64 ||
                    description.length() > 180 || name.chars().anyMatch(Character::isISOControl) ||
                    description.chars().anyMatch(Character::isISOControl) || channels.isEmpty() ||
                    channels.size() > 100 || defaults.size() > 100 ||
                    !channels.keySet().stream().allMatch(ApiProviderConfig::validId)) throw invalid("group");
            channels = Collections.unmodifiableMap(new TreeMap<>(channels));
            defaults = Collections.unmodifiableMap(new TreeMap<>(defaults));
        }

        boolean covers(String channel, String model, Directory d) {
            var grant = channels.get(channel);
            var target = d.apiProviders().get(channel);
            return grant != null && target != null && grant.includes(model) && target.modelMapping().containsKey(model);
        }

        Map<String, Consumption.Channel> choices(Directory d) {
            var result = new TreeMap<String, Consumption.Channel>();
            channels.forEach((channel, grant) -> {
                var target = d.apiProviders().get(channel);
                if (target == null) throw new Failure(409, "invalid_group_mapping");
                var models = new TreeMap<String,String>();
                for (String id : grant.covered(target)) {
                    var actual = d.actualModels().get(id);
                    if (actual == null || actual.modelProvider() == null || !target.modelMapping().containsKey(id))
                        throw new Failure(409, "invalid_group_mapping");
                    models.put(id, actual.modelProvider());
                }
                result.put(channel, new Consumption.Channel(target.displayName(), Map.copyOf(models)));
            });
            return Map.copyOf(result);
        }

        void validate(Directory d) {
            var options = choices(d);
            defaults.forEach((maker, channel) -> {
                var choice = options.get(channel);
                if (choice == null || !choice.models().containsValue(maker)) throw invalid("defaults");
            });
        }
    }

    public ModelGroups {
        groups = Map.copyOf(groups);
        members = Map.copyOf(members);
        var names = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (var entry : groups.entrySet()) {
            if (!entry.getKey().equals(entry.getValue().id) || !names.add(entry.getValue().name))
                throw invalid("group");
        }
        if (groups.size() > 128 || !groups.keySet().containsAll(members.values()) ||
                !recommended.isEmpty() && (!groups.containsKey(recommended) || !groups.get(recommended).enabled))
            throw invalid("membership");
    }

    Group forUser(String user) {
        String id = members.get(user);
        return id == null ? null : groups.get(id);
    }

    ModelGroups deleteEmpty(String id) {
        if (!groups.containsKey(id)) throw new Failure(404, "group_unavailable");
        if (members.containsValue(id)) throw new Failure(409, "group_not_empty");
        var next = new HashMap<>(groups);
        next.remove(id);
        return new ModelGroups(next, members, recommended.equals(id) ? "" : recommended);
    }

    ModelGroups assign(String user, String id) {
        var next = new HashMap<>(members);
        if (id.isEmpty()) next.remove(user);
        else {
            if (!groups.containsKey(id) || !groups.get(id).enabled) throw new Failure(409, "group_unavailable");
            next.put(user, id);
        }
        return new ModelGroups(groups, next, recommended);
    }

    static Map<String,String> selections(Object value) {
        if (!(value instanceof Map<?,?> raw) || raw.size() > 100) throw invalid("selections");
        var result = new TreeMap<String,String>();
        raw.forEach((maker, channel) -> {
            if (!ApiProviderConfig.validId(text(maker)) || !ApiProviderConfig.validId(text(channel)))
                throw invalid("selections");
            result.put(text(maker), text(channel));
        });
        return result;
    }

    ModelGroups edit(Map<?, ?> input, Directory directory) {
        fields(input, "id", "name", "description", "revision", "enabled", "channels", "defaults", "recommended");
        var id = text(input.get("id"));
        var prior = groups.get(id);
        if (!Long.valueOf(prior == null ? 0L : prior.revision).equals(input.get("revision")))
            throw new Failure(409, "revision_conflict");
        if (!(input.get("enabled") instanceof Boolean enabled) ||
                !(input.get("recommended") instanceof Boolean suggest) || suggest && !enabled ||
                !(input.get("description") instanceof String description) ||
                !(input.get("channels") instanceof Map<?, ?> raw)) throw invalid("group");
        var channels = new TreeMap<String, Grant>();
        raw.forEach((channel, value) -> {
            if (!(value instanceof Map<?, ?> grant)) throw invalid("grant");
            fields(grant, "scope", "models");
            var ids = new TreeSet<String>();
            if (grant.containsKey("models")) {
                if (!(grant.get("models") instanceof List<?> models)) throw invalid("models");
                for (Object model : models) if (!ids.add(text(model))) throw invalid("duplicate model");
            }
            channels.put(text(channel), new Grant(text(grant.get("scope")), ids));
        });
        var group = new Group(id, text(input.get("name")).strip(), description.strip(), enabled,
                prior == null ? 1 : prior.revision + 1, channels, selections(input.get("defaults")));
        group.validate(directory);
        var next = new HashMap<>(groups);
        next.put(id, group);
        return new ModelGroups(next, members, suggest ? id : id.equals(recommended) ? "" : recommended);
    }
}
