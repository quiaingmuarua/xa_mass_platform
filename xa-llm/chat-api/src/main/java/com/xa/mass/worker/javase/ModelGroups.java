package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.SupplyDefinitions.Directory;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/** Grants are per channel. A maker choice belongs to a personal key, never to membership. */
public record ModelGroups(Map<String, Group> groups, Map<String, String> members, String recommended) {
    static final ModelGroups EMPTY = new ModelGroups(Map.of(), Map.of(), "");

    private static final Pattern MULTIPLIER = Pattern.compile("(0|[1-9][0-9]{0,2})(\\.[0-9]{1,4})?");
    static final String STANDARD = "1.0000";

    public static String multiplier(long units) {
        if (units < 0 || units > 1_000_000) throw invalid("multiplier");
        return BigDecimal.valueOf(units, 4).toPlainString();
    }

    public record Grant(String scope, Set<String> models, String multiplier,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                        boolean videoEnabled) {
        public Grant(String scope,Set<String> models,String multiplier) { this(scope,models,multiplier,false); }
        public Grant(String scope, Set<String> models) { this(scope, models, STANDARD); }

        public Grant {
            // Legacy encrypted policies predate pricing. Explicit null in an API draft is rejected below.
            if (multiplier == null) multiplier = STANDARD;
            if (!MULTIPLIER.matcher(multiplier).matches()) throw invalid("multiplier");
            multiplier = ModelGroups.multiplier(new BigDecimal(multiplier).movePointRight(4).longValueExact());
            models = Collections.unmodifiableSet(new TreeSet<>(models));
            if (!("all".equals(scope) && models.isEmpty() || "selected".equals(scope) && !models.isEmpty())
                    || models.size() > 100 || !models.stream().allMatch(MessagesModelToken::validName))
                throw invalid("models");
        }
        int units() { return new BigDecimal(multiplier).unscaledValue().intValueExact(); }
        boolean sameAccess(Grant other) {
            return other != null && scope.equals(other.scope) && models.equals(other.models) && videoEnabled==other.videoEnabled;
        }
        public Set<String> covered(SupplyDefinitions.ApiProvider target) {
            return scope.equals("all") ? target.modelIds() : models;
        }
        boolean includes(String model) { return scope.equals("all") || models.contains(model); }
    }

    public record Group(String id, String name, String description, boolean enabled, long revision,
                        Map<String, Grant> channels, Map<String, String> defaults, UUID groupIdentity,
                        boolean chargeCredits, int userConcurrency) {
        public Group(String id, String name, String description, boolean enabled, long revision,
                     Map<String, Grant> channels, Map<String, String> defaults, UUID identity) {
            this(id, name, description, enabled, revision, channels, defaults, identity, false, 4);
        }
        public Group(String id, String name, String description, boolean enabled, long revision,
                     Map<String, Grant> channels, Map<String, String> defaults) {
            this(id, name, description, enabled, revision, channels, defaults, null);
        }

        public Group {
            if (userConcurrency == 0 && !chargeCredits) userConcurrency=4;
            if (userConcurrency < 1 || userConcurrency > 1024) throw invalid("userConcurrency");
            // Only legacy offline imports lack an identity. Re-verification must derive the same UUID.
            if (groupIdentity == null) groupIdentity = UUID.nameUUIDFromBytes(
                    ("xa-llm:legacy-group:" + id).getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
            if (grant == null || target == null || !grant.includes(model)) return false;
            if (target.supports(ApiProviderConfig.VIDEO, model)) return grant.videoEnabled();
            return target.supports(ApiProviderConfig.MESSAGES, model) || target.supports(ApiProviderConfig.RESPONSES, model);
        }

        Map<String, Consumption.EligibleChannel> choices(Directory d) {
            return choices(d,false);
        }

        // Keep the configured route while stopped. Existing Keys retain their selection,
        // but discovery, new Key validation and execution all use the effective choices.
        Map<String, Consumption.EligibleChannel> choices(Directory d,boolean includeStopped) {
            var result = new TreeMap<String, Consumption.EligibleChannel>();
            channels.forEach((channel, grant) -> {
                var target = d.apiProviders().get(channel);
                if (target == null) throw new Failure(409, "invalid_group_mapping");
                if (!target.hasVideo() && grant.videoEnabled()) throw invalid("videoEnabled");
                var models = new TreeMap<String,String>();
                var available = target.modelIds();
                for (String id : grant.covered(target)) {
                    var actual = d.actualModels().get(id);
                    if (actual == null || actual.modelProvider() == null || !available.contains(id))
                        throw new Failure(409, "invalid_group_mapping");
                    if (!actual.video() || grant.videoEnabled() || includeStopped) models.put(id, actual.modelProvider());
                }
                if (models.isEmpty()) return;
                var drafts = target.doubaoVideo()
                        ? models.keySet().stream().filter(target::supportsVideoDraft).toList() : List.<String>of();
                var protocols = new TreeMap<String,List<String>>();
                target.protocols().forEach((protocol,route) -> {
                    var subset = models.keySet().stream().filter(route.modelMapping()::containsKey).toList();
                    if (!subset.isEmpty()) protocols.put(protocol,subset);
                });
                result.put(channel, new Consumption.EligibleChannel(target.displayName(), Map.copyOf(models), grant.multiplier, Map.copyOf(protocols),
                        protocols.containsKey(ApiProviderConfig.VIDEO) ? !target.doubaoVideo() : null, drafts));
            });
            return Map.copyOf(result);
        }

        void validate(Directory d) {
            var options = choices(d,true);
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
        var identities = new HashSet<UUID>();
        for (var entry : groups.entrySet()) {
            if (!entry.getKey().equals(entry.getValue().id) || !names.add(entry.getValue().name)
                    || !identities.add(entry.getValue().groupIdentity))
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
        fields(input, "id", "name", "description", "revision", "enabled", "channels", "defaults", "recommended", "chargeCredits", "userConcurrency");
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
            fields(grant, "scope", "models", "multiplier","videoEnabled");
            var old = prior == null ? null : prior.channels.get(channel);
            var multiplier = old == null ? STANDARD : old.multiplier;
            if (grant.containsKey("multiplier")) {
                if (!(grant.get("multiplier") instanceof String s)) throw invalid("multiplier");
                multiplier = s;
            }
            var ids = new TreeSet<String>();
            if (grant.containsKey("models")) {
                if (!(grant.get("models") instanceof List<?> models)) throw invalid("models");
                for (Object model : models) if (!ids.add(text(model))) throw invalid("duplicate model");
            }
            Object enabledVideo=grant.containsKey("videoEnabled")?grant.get("videoEnabled"):old!=null && old.videoEnabled();
            if (!(enabledVideo instanceof Boolean permitted)) throw invalid("videoEnabled");
            channels.put(text(channel), new Grant(text(grant.get("scope")), ids, multiplier,permitted));
        });
        String name = text(input.get("name")).strip();
        var defaults = selections(input.get("defaults"));
        Object charging = input.containsKey("chargeCredits") ? input.get("chargeCredits") : prior != null && prior.chargeCredits;
        Object limit = input.containsKey("userConcurrency") ? input.get("userConcurrency") : prior == null ? 4L : (long)prior.userConcurrency;
        if (!(charging instanceof Boolean paid) || !(limit instanceof Long n) || n < 1 || n > 1024)
            throw invalid("billing");
        boolean unchangedAccess = prior != null && prior.enabled == enabled && prior.name.equals(name)
                && prior.chargeCredits == paid && prior.userConcurrency == n
                && prior.description.equals(description.strip()) && prior.defaults.equals(defaults)
                && prior.channels.size() == channels.size()
                && channels.entrySet().stream().allMatch(e -> e.getValue().sameAccess(prior.channels.get(e.getKey())));
        var group = new Group(id, name, description.strip(), enabled,
                prior == null ? 1 : unchangedAccess ? prior.revision : prior.revision + 1, channels, defaults,
                prior == null ? UUID.randomUUID() : prior.groupIdentity, paid, n.intValue());
        group.validate(directory);
        var next = new HashMap<>(groups);
        next.put(id, group);
        return new ModelGroups(next, members, suggest ? id : id.equals(recommended) ? "" : recommended);
    }
}
