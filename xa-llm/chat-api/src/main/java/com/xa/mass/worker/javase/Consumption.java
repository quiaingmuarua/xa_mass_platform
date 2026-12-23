package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.google.gson.Gson;
import com.xa.mass.server.api.AccessKeyFilter.ApplicationKey;
import com.xa.mass.server.api.AccessKeyFilter.ApplicationKey.Identity;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.shortsse.ChatResources;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** One deployment's consumer authorizations. Only management operations verify or mutate disk. */
public final class Consumption implements TaskRpcStreamService.RoutePolicy, AutoCloseable {
    private static final String KEY_PREFIX = "xllm_";
    public static final String PROPERTY = "llm.qualifiedApiProvider";
    public record PersonalKey(String keyId, String name, long revision, String createdAt) {}
    public record Issued(PersonalKey key, String token) {
        @Override public String toString() { return "Issued[redacted]"; }
    }
    public record Channel(String displayName, Map<String, String> models) {}
    public record Access(String groupName, boolean enabled, Map<String, Channel> channels) {}
    public record Member(String id, String name, String groupId, int keys) {}
    public record Policy(long revision, long definitionRevision, List<ModelGroups.Group> groups,
                         String recommended, List<Member> members) {}
    public record Change(String model, String from, String to) {}
    public record Review(String confirmation, List<Change> changes, int bound, List<String> users,
                         int keys, String recommended, int available) {}
    public record Approval(String providerUserId, String hostKey, String apiProvider, String definitionId,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            ChannelReview review) {}
    public record Approvals(long revision, List<Approval> approvals) {
        public Approvals { approvals = List.copyOf(approvals); }
    }
    private record Credential(String owner, String hash, PersonalKey key) {
        @Override public String toString() { return "Credential[redacted]"; }
    }
    private record State(int schemaVersion, long revision, ModelGroups policy, Map<String, Credential> keys,
                         Approvals remote) {
        State {
            keys = Map.copyOf(keys);
            if (schemaVersion != 2 && schemaVersion != 3 || revision < 0 || remote == null || policy == null) throw invalid("consumption");
        }
        State withKeys(Map<String, Credential> next) {
            return new State(schemaVersion, revision + 1, policy, next, remote);
        }
    }
    private record Snapshot(State state, Map<String, Identity> tokens, Map<List<String>, Approval> providers) {
        static Snapshot of(State state) {
            var tokens = new HashMap<String, Identity>();
            var providers = new HashMap<List<String>, Approval>();
            state.keys.forEach((id, c) -> {
                if (!id.equals(c.key.keyId) || tokens.put(c.hash, new Identity(c.owner, id)) != null)
                    throw invalid("key");
            });
            for (var a : state.remote.approvals)
                if (providers.put(List.of(a.providerUserId, a.hostKey, a.apiProvider), a) != null)
                    throw invalid("approval");
            return new Snapshot(state, Map.copyOf(tokens), Map.copyOf(providers));
        }
        @Override public String toString() { return "Snapshot[redacted]"; }
    }

    private static final Gson JSON = new Gson();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SupplyDefinitions definitions;
    private final ChatResources resources;
    private final Supplier<UserDirectory> users;
    private volatile UserDirectory accounts;

    private UserDirectory accounts() {
        var result = accounts;
        if (result == null) accounts = result = users.get();
        return result;
    }
    private final ManagedSupplyStore store;
    private volatile Snapshot current;

    public Consumption(Path path, SupplyDefinitions definitions, ChatResources resources, Supplier<UserDirectory> users) {
        this(path, definitions, resources, users, false);
    }

    public Consumption(Path path, SupplyDefinitions definitions, ChatResources resources, Supplier<UserDirectory> users,
                       boolean retireLegacyAccess) {
        this(path, definitions, resources, users, retireLegacyAccess, true, false);
    }

    private final boolean personal, strict;
    public boolean strict() { return strict; }
    public boolean platformOnly() { return !personal; }

    public Consumption(Path path, SupplyDefinitions definitions, ChatResources resources, Supplier<UserDirectory> users,
                       boolean retireLegacyAccess, boolean personal, boolean strict) {
        this.personal = personal;
        this.strict = strict;
        this.definitions = definitions;
        this.resources = resources;
        this.users = users;
        ManagedSupplyStore opened = null;
        try {
            if (personal) definitions.lockMakers();
            opened = ManagedSupplyStore.consumption(path, encode(empty(new Approvals(0, List.of()))));
            String document = new String(opened.load(), StandardCharsets.UTF_8);
            var json = com.google.gson.JsonParser.parseString(document).getAsJsonObject();
            if ("1".equals(json.get("schemaVersion").toString())) {
                boolean legacy = !json.getAsJsonObject("grants").isEmpty() || !json.getAsJsonObject("keys").isEmpty();
                if (legacy && !retireLegacyAccess) {
                    System.getLogger(Consumption.class.getName()).log(System.Logger.Level.WARNING,
                            "Legacy consumption data requires explicit retirement. See the XA LLM deployment guide.");
                    throw invalid("legacy access");
                }
                var state = empty(JSON.fromJson(json.get("remote"), Approvals.class));
                var next = Snapshot.of(state);
                opened.backupLegacy();
                opened.write(encode(state));
                current = next;
            } else {
                var state = JSON.fromJson(json, State.class);
                if (state.schemaVersion == 3 && !strict) throw invalid("strict approval store");
                current = Snapshot.of(state);
                if (state.schemaVersion == 2 && state.remote.approvals.stream().anyMatch(a -> a.review != null))
                    throw invalid("legacy review");
                if (strict && state.schemaVersion == 2) {
                    opened.backup("v2");
                    // A legacy approval remains visible for removal but never grants access.
                    var migrated = new State(3, state.revision, state.policy, state.keys, state.remote);
                    opened.write(encode(migrated));
                    current = Snapshot.of(migrated);
                }
                if (strict) for (var a : state.remote.approvals)
                    if (a.review != null) validateReview(a.definitionId, a.review);
            }
        } catch (Exception failure) {
            if (opened != null) opened.close();
            opened = null;
            unavailable();
        }
        store = opened;
    }

    private State empty(Approvals approvals) {
        return new State(strict ? 3 : 2, 0, ModelGroups.EMPTY, Map.of(), approvals);
    }

    private static byte[] encode(State state) { return JSON.toJson(state).getBytes(StandardCharsets.UTF_8); }

    private void unavailable() {
        current = null;
        System.getLogger(Consumption.class.getName()).log(System.Logger.Level.WARNING,
                "XA LLM consumption unavailable. Check definitions and restore matching protected files.");
    }

    private Snapshot snapshot() {
        var value = current;
        if (value == null) throw new Failure(503, "consumption_unavailable");
        return value;
    }

    private synchronized State read() {
        definitions.read();
        if (current != null) try { store.verify(); }
        catch (Exception failure) { unavailable(); }
        return snapshot().state;
    }

    private void save(State state) {
        var next = Snapshot.of(state);
        try { store.write(encode(state)); }
        catch (Exception failure) {
            read();
            throw new Failure(503, "save_failed");
        }
        current = next;
    }

    @Override public synchronized void close() {
        current = null;
        if (store != null) store.close();
    }

    /** Registered with Server only when personal credentials are enabled. */
    public ApplicationKey applicationKey() {
        if (!personal) throw new IllegalStateException("Personal consumption disabled");
        return new ApplicationKey() {
            @Override public String prefix() { return KEY_PREFIX; }
            public boolean admits(String method, String path) { return Consumption.this.admits(method, path); }
            public Identity resolve(String token) { return Consumption.this.resolve(token); }
        };
    }

    private static final java.util.regex.Pattern DESKTOP = java.util.regex.Pattern.compile(
            "/api/v1/llm/desktop/[a-zA-Z0-9_-]{1,64}/v1/(models|messages)");

    public boolean admits(String method, String path) {
        if (method.equals("GET") && path.equals("/api/v1/llm/v1/models")
                || method.equals("POST") && path.equals("/api/v1/llm/v1/messages")) return true;
        var match = DESKTOP.matcher(path);
        return match.matches() && method.equals(match.group(1).equals("models") ? "GET" : "POST");
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    public Identity resolve(String token) {
        if (token.length() != 48) return null;
        var index = current;
        if (index == null) throw new IllegalStateException("Consumption unavailable");
        return index.tokens.get(hash(token));
    }

    public List<PersonalKey> keys(String owner) {
        return read().keys.values().stream().filter(k -> owner.equals(k.owner)).map(Credential::key)
                .sorted(Comparator.comparing(PersonalKey::createdAt)).toList();
    }

    public Access access(String owner) {
        var group = read().policy.forUser(owner);
        return new Access(group == null ? "" : group.name(), group != null && group.enabled(),
                choices(group, owner, definitions.routing()));
    }

    private Map<String, Channel> choices(ModelGroups.Group group, String owner, SupplyDefinitions.Directory directory) {
        var result = new TreeMap<String, Channel>();
        if (group == null || !group.enabled()) return result;
        for (var model : resources.models()) {
            if (!model.allows(owner)) continue;
            String name = model.modelId();
            String channel = group.channel(name, directory);
            if (channel != null) result.computeIfAbsent(channel, id ->
                    new Channel(directory.apiProviders().get(id).displayName(), new TreeMap<>()))
                    .models.put(name, directory.actualModels().get(name).modelProvider());
        }
        return result;
    }

    /** Used only to narrow the workspace catalog. Discovery and submission use the request's Scope. */
    public Set<String> allowedModels(String owner) {
        var group = snapshot().state.policy.forUser(owner);
        var directory = definitions.routing();
        if (group == null) return Set.of();
        var ids = new HashSet<String>();
        for (var model : resources.models()) {
            if (model.allows(owner) && group.channel(model.modelId(), directory) != null) ids.add(model.modelId());
        }
        return ids;
    }

    private static void version(Map<String, Object> input, long expected) {
        if (!Long.valueOf(expected).equals(input.get("revision"))) throw new Failure(409, "revision_conflict");
    }

    public synchronized Issued issue(String owner, String id, Map<String, Object> input) {
        var state = read();
        if (id == null) {
            fields(input, "name");
            if (choices(state.policy.forUser(owner), owner, definitions.routing()).isEmpty())
                throw new Failure(403, "channel_denied");
            if (state.keys.values().stream().filter(k -> owner.equals(k.owner)).count() >= 32)
                throw new Failure(409, "key_limit");
        } else {
            fields(input, "revision", "name");
            version(input, owned(state, owner, id).revision);
        }
        String name = text(input.get("name")).strip();
        if (name.isEmpty() || name.length() > 64 || name.chars().anyMatch(Character::isISOControl)) throw invalid("name");
        var keys = new HashMap<>(state.keys);
        String token = null;
        var prior = id == null ? null : keys.get(id);
        if (prior == null) {
            id = UUID.randomUUID().toString();
            var bytes = new byte[32];
            RANDOM.nextBytes(bytes);
            token = KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }
        var key = new PersonalKey(id, name, prior == null ? 1 : prior.key.revision + 1,
                prior == null ? Instant.now().toString() : prior.key.createdAt);
        keys.put(id, new Credential(owner, prior == null ? hash(token) : prior.hash, key));
        save(state.withKeys(keys));
        return new Issued(key, token);
    }

    public synchronized void revoke(String owner, String id, Map<String, Object> input) {
        fields(input, "revision");
        var state = read();
        version(input, owned(state, owner, id).revision);
        var keys = new HashMap<>(state.keys);
        keys.remove(id);
        save(state.withKeys(keys));
    }

    public Policy policy() {
        var state = read();
        var counts = new HashMap<String, Integer>();
        state.keys.values().forEach(k -> counts.merge(k.owner, 1, Integer::sum));
        var members = accounts().users().stream().map(u -> new Member(u.userId(), u.displayName(),
                state.policy.members().getOrDefault(u.userId(), ""), counts.getOrDefault(u.userId(), 0)))
                .sorted(Comparator.comparing(Member::id)).toList();
        return new Policy(state.revision, definitions.routing().revision(),
                state.policy.groups().values().stream().sorted(Comparator.comparing(ModelGroups.Group::name)).toList(),
                state.policy.recommended(), members);
    }

    /** A preview is stateless. Rebuild it from current facts before accepting its confirmation. */
    public synchronized Review change(Map<String, Object> input, boolean apply) {
        var state = read();
        synchronized (definitions) {
            var d = definitions.routing();
            version(input, state.revision);
            if (!Long.valueOf(d.revision()).equals(input.get("definitionRevision")))
                throw new Failure(409, "revision_conflict");
            var policy = state.policy;
            ModelGroups next;
            ModelGroups.Group before, after;
            var bound = new TreeSet<String>();
            String member = null;
            if (input.get("group") instanceof Map<?, ?> draft) {
                fields(input, "revision", "definitionRevision", "group", "confirmation");
                next = policy.edit(draft, d);
                String id = text(draft.get("id"));
                before = policy.groups().get(id);
                after = next.groups().get(id);
                policy.members().forEach((user, g) -> { if (id.equals(g)) bound.add(user); });
            } else {
                fields(input, "revision", "definitionRevision", "userId", "groupId", "confirmation");
                member = text(input.get("userId"));
                if (!accounts().containsUser(member)) throw new Failure(404, "unknown_user");
                if (!(input.get("groupId") instanceof String id)) throw invalid("groupId");
                next = policy.assign(member, id);
                before = policy.forUser(member);
                after = next.forUser(member);
                bound.add(member);
            }
            var changes = changes(before, after);
            var affected = new TreeSet<String>();
            if (!changes.isEmpty()) {
                for (String user : bound)
                    if (!choices(before, user, d).equals(choices(after, user, d))) affected.add(user);
            }
            int keys = (int) state.keys.values().stream().filter(k -> affected.contains(k.owner)).count();
            int available = member == null ? 0 : choices(after, member, d).values().stream()
                    .mapToInt(c -> c.models.size()).sum();
            var confirmation = hash(JSON.toJson(Arrays.asList(state.revision, d.revision(), member, before, after,
                    next.recommended(), affected, keys, available)));
            var review = new Review(confirmation, changes, bound.size(), List.copyOf(affected), keys,
                    next.recommended(), available);
            if (apply) {
                if (!confirmation.equals(input.get("confirmation"))) throw new Failure(409, "revision_conflict");
                save(new State(state.schemaVersion, state.revision + 1, next, state.keys, state.remote));
            }
            return review;
        }
    }

    private static List<Change> changes(ModelGroups.Group before, ModelGroups.Group after) {
        var previous = configured(before);
        var following = configured(after);
        var ids = new TreeSet<>(previous.keySet());
        ids.addAll(following.keySet());
        return ids.stream().filter(id -> !Objects.equals(previous.get(id), following.get(id)))
                .map(id -> new Change(id, previous.getOrDefault(id, ""), following.getOrDefault(id, ""))).toList();
    }

    private static Map<String, String> configured(ModelGroups.Group group) {
        var models = new HashMap<String, String>();
        if (group != null && group.enabled()) group.routes().values().forEach(route ->
                route.models().forEach(id -> models.put(id, route.channel())));
        return models;
    }

    private ChannelReview review(Map<String, Object> input) {
        if (!(input.get("review") instanceof Map<?, ?> m)) throw invalid("review");
        fields(m, "definitionId", "definitionRevision", "addressMode", "authentication",
                "modelMapping", "endpointDigest", "fingerprint");
        if (!(m.get("definitionRevision") instanceof Long revision)) throw invalid("review");
        var r = new ChannelReview(text(m.get("definitionId")), revision, text(m.get("addressMode")),
                text(m.get("endpointDigest")), text(m.get("authentication")), ApiProviderConfig.mapping(m),
                text(m.get("fingerprint")));
        validateReview(text(input.get("definitionId")), r);
        return r;
    }

    private void validateReview(String id, ChannelReview r) {
        var target = definitions.routing().apiProviders().get(id);
        if (!id.equals(r.definitionId()) || target == null || !r.endpointDigest().matches("[a-f0-9]{64}")
                || !r.addressMode().equals(target.addressMode()) || !r.authentication().equals(target.authentication())
                || target.endpoint() != null && !r.endpointDigest().equals(ChannelReview.endpointDigest(java.net.URI.create(target.endpoint())))
                || !compatible(target, r.definitionRevision(), r.modelMapping())
                || !ChannelReview.fingerprint(id, r.definitionRevision(), r.addressMode(), r.endpointDigest(),
                        r.authentication(), r.modelMapping()).equals(r.fingerprint()))
            throw new Failure(409, "invalid_review");
    }

    private static boolean compatible(SupplyDefinitions.ApiProvider target, long revision, Map<String, String> mapping) {
        return revision > 0 && (revision == target.definitionRevision() ? mapping.equals(target.modelMapping())
                : revision < target.definitionRevision() && target.modelMapping().entrySet().containsAll(mapping.entrySet()));
    }

    public Approvals approvals() { return read().remote; }

    public synchronized Approvals approve(Map<String, Object> input, boolean remove) {
        if (strict && !remove) fields(input, "revision", "providerUserId", "hostKey", "apiProvider", "definitionId", "review");
        else fields(input, "revision", "providerUserId", "hostKey", "apiProvider", "definitionId");
        var state = read();
        version(input, state.remote.revision);
        var list = new ArrayList<>(state.remote.approvals);
        var a = new Approval(text(input.get("providerUserId")), text(input.get("hostKey")),
                text(input.get("apiProvider")), text(input.get("definitionId")),
                strict && !remove ? review(input) : null);
        if (remove) {
            var prior = snapshot().providers.get(List.of(a.providerUserId, a.hostKey, a.apiProvider));
            if (prior == null || !prior.definitionId.equals(a.definitionId) || !list.remove(prior)) throw new Failure(404, "unknown_approval");
        } else {
            if (!accounts().activeProvider(a.providerUserId) || !ApiProviderConfig.validId(a.apiProvider)
                    || a.hostKey.length() > 128 || a.hostKey.contains("/") || a.hostKey.chars().anyMatch(Character::isISOControl)
                    || !definitions.routing().apiProviders().containsKey(a.definitionId)) throw invalid("approval");
            if (snapshot().providers.containsKey(List.of(a.providerUserId, a.hostKey, a.apiProvider)))
                throw new Failure(409, "duplicate");
            list.add(a);
        }
        var next = new Approvals(state.remote.revision + 1, list);
        save(new State(state.schemaVersion, state.revision + 1, state.policy, state.keys, next));
        return next;
    }

    private static PersonalKey owned(State state, String owner, String id) {
        var credential = id == null ? null : state.keys.get(id);
        if (credential == null || !owner.equals(credential.owner)) throw new Failure(403, "key_required");
        return credential.key;
    }

    public record Scope(PersonalKey key, ModelGroups.Group group, SupplyDefinitions.Directory directory) {
        public String maker(String model) {
            var registered = directory.actualModels().get(model);
            return registered == null ? null : registered.modelProvider();
        }
        public String channel(String model) {
            return group == null ? null : group.channel(model, directory);
        }
    }

    public Scope scope(String owner, String id) {
        var state = snapshot().state;
        return new Scope(owned(state, owner, id), state.policy.forUser(owner), definitions.routing());
    }

    boolean trusted(MessagesProvider upstream) {
        var c = upstream.channel;
        if (c.definitionId == null || current == null) return false;
        SupplyDefinitions.ApiProvider target;
        try { target = (strict ? definitions.routing() : definitions.presentation()).apiProviders().get(c.definitionId); }
        catch (Failure unavailable) { return false; }
        return target != null && target.authentication().equals(upstream.authenticationMode())
                && (target.addressMode().equals("host") || c.endpoint.toASCIIString().equals(target.endpoint()))
                && (strict ? c.review.addressMode().equals(target.addressMode())
                        && compatible(target, c.definitionRevision, c.modelMapping)
                        : c.definitionRevision < target.definitionRevision() ||
                          c.definitionRevision == target.definitionRevision() && c.modelMapping.equals(target.modelMapping()));
    }

    @Override public String property() { return PROPERTY; }

    private record Route(String value, long version, Set<String> models, Approval approval)
            implements TaskRpcStreamService.Grant {}

    @Override public TaskRpcStreamService.Grant qualify(boolean local, String providerUser, Map<String, String> facts) {
        var index = current;
        var id = facts.get("llm.definitionId");
        if (index == null || id == null || !local && providerUser == null) return null;
        try {
            var target = definitions.routing().apiProviders().get(id);
            long version = Long.parseLong(facts.get("llm.definitionRevision"));
            if (target == null || version <= 0 || version > target.definitionRevision()) return null;
            Approval approval = null;
            if (!local) {
                approval = index.providers.get(List.of(providerUser, text(facts.get("llm.hostKey")),
                        text(facts.get("llm.apiProvider"))));
                if (approval == null || !approval.definitionId.equals(id) || !accounts().activeProvider(providerUser))
                    return null;
            }
            var models = MessagesProvider.advertisedModels(facts);
            if (strict) {
                String fingerprint = facts.get(ChannelReview.PROPERTY);
                if (fingerprint == null || !target.modelMapping().keySet().containsAll(models)) return null;
                if (!local && (approval.review == null || version != approval.review.definitionRevision()
                        || !fingerprint.equals(approval.review.fingerprint())
                        || !approval.review.modelMapping().keySet().containsAll(models))) return null;
            }
            return new Route(id, version, Set.copyOf(models), approval);
        } catch (Failure | IllegalArgumentException invalid) { return null; }
    }

    public final class Selection implements TaskRpcStreamService.Guard {
        private final String owner, model;
        public final PersonalKey key;
        public final String maker, channel, channelName;
        private volatile Route actual;

        public Selection(String owner, Scope scope, String model) {
            this.owner = owner;
            this.model = model;
            if (scope == null) {
                if (!strict || personal) throw new Failure(403, "channel_denied");
                key = null;
                maker = channel = channelName = null;
                return;
            }
            key = scope.key;
            maker = scope.maker(model);
            channel = scope.channel(model);
            if (channel == null) throw new Failure(403, "channel_denied");
            // Capture the already-authorized label alongside the ID. Later edits do not relabel past calls.
            channelName = scope.directory.apiProviders().get(channel).displayName();
        }

        private boolean authorized(Snapshot index) {
            if (key == null) return strict && !personal && definitions.routing().actualModels().containsKey(model);
            var credential = index.state.keys.get(key.keyId);
            if (credential == null || !owner.equals(credential.owner)) return false;
            var fresh = new Scope(credential.key,
                    index.state.policy.forUser(owner), definitions.routing());
            return channel.equals(fresh.channel(model));
        }

        /** A slow client may still be uploading the body at revocation time. */
        public void requireActive() {
            if (!authorized(snapshot())) throw new Failure(403, "channel_denied");
        }

        @Override public boolean accepts(TaskRpcStreamService.Grant grant) {
            if (!(grant instanceof Route r) || channel != null && !channel.equals(r.value) || !r.models.contains(model)) return false;
            var index = current;
            try {
                if (index == null || !authorized(index)) return false;
            } catch (Failure unavailable) { return false; }
            var a = r.approval;
            // Object identity fences a removed approval even if an identical tuple is re-added later.
            return a == null || index.providers.get(List.of(a.providerUserId, a.hostKey, a.apiProvider)) == a
                    && accounts().activeProvider(a.providerUserId);
        }

        @Override public void delivered(TaskRpcStreamService.Grant grant) { actual = (Route) grant; }
        public String actualChannel() { return actual == null ? null : actual.value; }
        public Long appliedRevision() { return actual == null ? null : actual.version; }
    }
}
