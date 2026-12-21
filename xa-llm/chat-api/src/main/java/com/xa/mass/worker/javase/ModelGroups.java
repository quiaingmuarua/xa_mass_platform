package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.SupplyDefinitions.Directory;
import java.util.*;

/** Immutable membership and explicit model subsets. A channel is selected once per maker. */
public record ModelGroups(Map<String, Group> groups, Map<String, String> members, String recommended) {
    static final ModelGroups EMPTY = new ModelGroups(Map.of(), Map.of(), "");

    public record Route(String channel, Set<String> models) {
        public Route {
            if (!ApiProviderConfig.validId(channel) || models.isEmpty() || models.size() > 100
                    || !models.stream().allMatch(MessagesModelToken::validName)) throw invalid("models");
            models = Collections.unmodifiableSet(new TreeSet<>(models));
        }
    }

    public record Group(String id, String name, String description, boolean enabled, long revision,
                        Map<String, Route> routes) {
        public Group {
            if (!ApiProviderConfig.validId(id) || revision < 1 || text(name).length() > 64 ||
                    description.length() > 180 || description.chars().anyMatch(Character::isISOControl) ||
                    routes.isEmpty() || routes.size() > 100) throw invalid("group");
            var seen = new HashSet<String>();
            routes.forEach((maker, route) -> {
                if (!ApiProviderConfig.validId(maker) || !route.models.stream().allMatch(seen::add))
                    throw invalid("duplicate model");
            });
            routes = Collections.unmodifiableMap(new TreeMap<>(routes));
        }

        String channel(String model, Directory directory) {
            if (!enabled) return null;
            var actual = directory.actualModels().get(model);
            if (actual == null || actual.modelProvider() == null) return null;
            var route = routes.get(actual.modelProvider());
            if (route == null || !route.models.contains(model)) return null;
            var target = directory.apiProviders().get(route.channel);
            return target != null && target.modelMapping().containsKey(model) ? route.channel : null;
        }

        private void validateMappings(Directory directory, Group prior) {
            routes.forEach((maker, route) -> {
                var target = directory.apiProviders().get(route.channel);
                var previous = prior == null ? null : prior.routes.get(maker);
                for (String id : route.models) {
                    var model = directory.actualModels().get(id);
                    // A lost mapping may be retained only while suspending an existing selection.
                    if (!enabled && previous != null && route.channel.equals(previous.channel)
                            && previous.models.contains(id)) continue;
                    if (model == null || !maker.equals(model.modelProvider()) || target == null ||
                            !target.modelMapping().containsKey(id)) throw new Failure(409, "invalid_group_mapping");
                }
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

    ModelGroups assign(String user, String id) {
        var next = new HashMap<>(members);
        if (id.isEmpty()) next.remove(user);
        else {
            if (!groups.containsKey(id) || !groups.get(id).enabled) throw new Failure(409, "group_unavailable");
            next.put(user, id);
        }
        return new ModelGroups(groups, next, recommended);
    }

    ModelGroups edit(Map<?, ?> input, Directory directory) {
        fields(input, "id", "name", "description", "revision", "enabled", "routes", "recommended");
        var id = text(input.get("id"));
        var prior = groups.get(id);
        if (!Long.valueOf(prior == null ? 0L : prior.revision).equals(input.get("revision")))
            throw new Failure(409, "revision_conflict");
        if (!(input.get("enabled") instanceof Boolean enabled) ||
                !(input.get("recommended") instanceof Boolean suggest) || suggest && !enabled ||
                !(input.get("description") instanceof String description) ||
                !(input.get("routes") instanceof Map<?, ?> raw)) throw invalid("group");
        var routes = new TreeMap<String, Route>();
        raw.forEach((maker, value) -> {
            if (!(value instanceof Map<?, ?> route) || !(route.get("models") instanceof List<?> models))
                throw invalid("route");
            fields(route, "channel", "models");
            var unique = new TreeSet<String>();
            for (Object model : models) if (!unique.add(text(model))) throw invalid("duplicate model");
            routes.put(text(maker), new Route(text(route.get("channel")), unique));
        });
        var group = new Group(id, text(input.get("name")).strip(), description.strip(), enabled,
                prior == null ? 1 : prior.revision + 1, routes);
        group.validateMappings(directory, prior);
        var next = new HashMap<>(groups);
        next.put(id, group);
        return new ModelGroups(next, members, suggest ? id : id.equals(recommended) ? "" : recommended);
    }
}
