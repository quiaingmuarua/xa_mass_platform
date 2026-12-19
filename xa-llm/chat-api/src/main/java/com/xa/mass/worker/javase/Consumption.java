package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.google.gson.Gson;
import com.xa.mass.server.api.AccessKeyFilter.ApplicationKey;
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
public final class Consumption implements ApplicationKey, TaskRpcStreamService.RoutePolicy, AutoCloseable {
    public static final String PROPERTY = "llm.qualifiedApiProvider";
    public record PersonalKey(String keyId, String name, long revision, String createdAt,
                              Map<String, String> assignments) {
        public PersonalKey { assignments = Map.copyOf(assignments); }
    }
    public record Issued(PersonalKey key, String token) {
        @Override public String toString() { return "Issued[redacted]"; }
    }
    public record Channel(String displayName, Map<String, String> models) {}
    public record GrantList(long revision, Set<String> channels) {
        public GrantList { channels = Set.copyOf(channels); }
    }
    public record Approval(String providerUserId, String hostKey, String apiProvider, String definitionId) {}
    public record Approvals(long revision, List<Approval> approvals) {
        public Approvals { approvals = List.copyOf(approvals); }
    }
    private record Credential(String owner, String hash, PersonalKey key) {
        @Override public String toString() { return "Credential[redacted]"; }
    }
    private record State(int schemaVersion, Map<String, GrantList> grants, Map<String, Credential> keys,
                         Approvals remote) {
        State {
            grants = Map.copyOf(grants);
            keys = Map.copyOf(keys);
            if (schemaVersion != 1 || remote == null) throw invalid("consumption");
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

    private static final GrantList EMPTY = new GrantList(0, Set.of());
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
        this.definitions = definitions;
        this.resources = resources;
        this.users = users;
        ManagedSupplyStore opened = null;
        try {
            definitions.lockMakers();
            opened = ManagedSupplyStore.consumption(path, encode(new State(1, Map.of(), Map.of(), new Approvals(0, List.of()))));
            current = Snapshot.of(JSON.fromJson(new String(opened.load(), StandardCharsets.UTF_8), State.class));
        } catch (Exception failure) {
            if (opened != null) opened.close();
            opened = null;
            unavailable();
        }
        store = opened;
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

    @Override public String prefix() { return "xllm_"; }

    private static final java.util.regex.Pattern DESKTOP = java.util.regex.Pattern.compile(
            "/api/v1/llm/desktop/[a-zA-Z0-9_-]{1,64}/v1/(models|messages)");

    @Override public boolean admits(String method, String path) {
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

    @Override public Identity resolve(String token) {
        if (token.length() != 48) return null;
        var index = current;
        if (index == null) throw new IllegalStateException("Consumption unavailable");
        return index.tokens.get(hash(token));
    }

    public List<PersonalKey> keys(String owner) {
        return read().keys.values().stream().filter(k -> owner.equals(k.owner)).map(Credential::key)
                .sorted(Comparator.comparing(PersonalKey::createdAt)).toList();
    }

    public Map<String, Channel> channels(String owner) {
        return choices(read(), owner);
    }

    private Map<String, Channel> choices(State state, String owner) {
        var directory = definitions.routing();
        var result = new TreeMap<String, Channel>();
        for (var id : state.grants.getOrDefault(owner, EMPTY).channels) {
            var channel = directory.apiProviders().get(id);
            if (channel == null) continue;
            var models = new TreeMap<String, String>();
            for (var model : resources.models()) {
                String name = model.modelId();
                if (model.allows(owner) && channel.modelMapping().containsKey(name)) {
                    String maker = directory.actualModels().get(name).modelProvider();
                    if (maker != null) models.put(name, maker);
                }
            }
            if (!models.isEmpty()) result.put(id, new Channel(channel.displayName(), models));
        }
        return result;
    }

    private static void version(Map<String, Object> input, long expected) {
        if (!Long.valueOf(expected).equals(input.get("revision"))) throw new Failure(409, "revision_conflict");
    }

    public synchronized Issued issue(String owner, String id, Map<String, Object> input) {
        var state = read();
        if (id == null) {
            fields(input, "name", "assignments");
            if (state.keys.values().stream().filter(k -> owner.equals(k.owner)).count() >= 32)
                throw new Failure(409, "key_limit");
        } else {
            fields(input, "revision", "name", "assignments");
            version(input, owned(state, owner, id).revision);
        }
        String name = text(input.get("name")).strip();
        if (name.isEmpty() || name.length() > 64 || name.chars().anyMatch(Character::isISOControl)) throw invalid("name");
        var channels = choices(state, owner);
        if (!(input.get("assignments") instanceof Map<?, ?> raw) || raw.isEmpty() || raw.size() > 100)
            throw invalid("assignments");
        var assignments = new TreeMap<String, String>();
        raw.forEach((k, v) -> {
            String maker = text(k), channel = text(v);
            var allowed = channels.get(channel);
            if (allowed == null || !allowed.models.containsValue(maker)) throw new Failure(403, "channel_denied");
            assignments.put(maker, channel);
        });
        var keys = new HashMap<>(state.keys);
        String token = null;
        var prior = id == null ? null : keys.get(id);
        if (prior == null) {
            id = UUID.randomUUID().toString();
            var bytes = new byte[32];
            RANDOM.nextBytes(bytes);
            token = prefix() + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }
        var key = new PersonalKey(id, name, prior == null ? 1 : prior.key.revision + 1,
                prior == null ? Instant.now().toString() : prior.key.createdAt, assignments);
        keys.put(id, new Credential(owner, prior == null ? hash(token) : prior.hash, key));
        save(new State(1, state.grants, keys, state.remote));
        return new Issued(key, token);
    }

    public synchronized void revoke(String owner, String id, Map<String, Object> input) {
        fields(input, "revision");
        var state = read();
        version(input, owned(state, owner, id).revision);
        var keys = new HashMap<>(state.keys);
        keys.remove(id);
        save(new State(1, state.grants, keys, state.remote));
    }

    public GrantList grants(String owner) {
        if (!accounts().containsUser(owner)) throw new Failure(404, "unknown_user");
        return read().grants.getOrDefault(owner, EMPTY);
    }

    public synchronized GrantList grant(String owner, Map<String, Object> input) {
        fields(input, "channels", "revision");
        var before = grants(owner);
        version(input, before.revision);
        var state = snapshot().state;
        if (!(input.get("channels") instanceof List<?> raw)) throw invalid("channels");
        var channels = new TreeSet<String>();
        for (var item : raw)
            if (!channels.add(text(item)) || !definitions.routing().apiProviders().containsKey(item))
                throw invalid("channels");
        var grants = new HashMap<>(state.grants);
        var result = new GrantList(before.revision + 1, channels);
        grants.put(owner, result);
        save(new State(1, grants, state.keys, state.remote));
        return result;
    }

    public Approvals approvals() { return read().remote; }

    public synchronized Approvals approve(Map<String, Object> input, boolean remove) {
        fields(input, "revision", "providerUserId", "hostKey", "apiProvider", "definitionId");
        var state = read();
        version(input, state.remote.revision);
        var list = new ArrayList<>(state.remote.approvals);
        var a = new Approval(text(input.get("providerUserId")), text(input.get("hostKey")),
                text(input.get("apiProvider")), text(input.get("definitionId")));
        if (remove) {
            if (!list.remove(a)) throw new Failure(404, "unknown_approval");
        } else {
            if (!accounts().activeProvider(a.providerUserId) || !ApiProviderConfig.validId(a.apiProvider)
                    || a.hostKey.length() > 128 || a.hostKey.contains("/") || a.hostKey.chars().anyMatch(Character::isISOControl)
                    || !definitions.routing().apiProviders().containsKey(a.definitionId)) throw invalid("approval");
            if (snapshot().providers.containsKey(List.of(a.providerUserId, a.hostKey, a.apiProvider)))
                throw new Failure(409, "duplicate");
            list.add(a);
        }
        var next = new Approvals(state.remote.revision + 1, list);
        save(new State(1, state.grants, state.keys, next));
        return next;
    }

    private static PersonalKey owned(State state, String owner, String id) {
        var credential = id == null ? null : state.keys.get(id);
        if (credential == null || !owner.equals(credential.owner)) throw new Failure(403, "key_required");
        return credential.key;
    }

    public record Scope(PersonalKey key, GrantList grants, SupplyDefinitions.Directory directory) {
        public String maker(String model) {
            var registered = directory.actualModels().get(model);
            return registered == null ? null : registered.modelProvider();
        }
        public String channel(String model) {
            String maker = maker(model);
            String id = maker == null ? null : key.assignments.get(maker);
            if (id == null || !grants.channels.contains(id)) return null;
            var channel = directory.apiProviders().get(id);
            return channel != null && channel.modelMapping().containsKey(model) ? id : null;
        }
    }

    public Scope scope(String owner, String id) {
        var state = snapshot().state;
        return new Scope(owned(state, owner, id), state.grants.getOrDefault(owner, EMPTY), definitions.routing());
    }

    boolean trusted(MessagesProvider upstream) {
        var c = upstream.channel;
        if (c.definitionId == null || current == null) return false;
        var target = definitions.presentation().apiProviders().get(c.definitionId);
        return target != null && target.authentication().equals(upstream.authenticationMode())
                && (target.addressMode().equals("host") || c.endpoint.toASCIIString().equals(target.endpoint()))
                && (c.definitionRevision < target.definitionRevision() ||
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
            return new Route(id, version, Set.copyOf(models), approval);
        } catch (Failure | IllegalArgumentException invalid) { return null; }
    }

    public final class Selection implements TaskRpcStreamService.Guard {
        private final String owner, model;
        public final PersonalKey key;
        public final String maker, channel;
        private volatile Route actual;

        public Selection(String owner, Scope scope, String model) {
            this.owner = owner;
            this.model = model;
            key = scope.key;
            maker = scope.maker(model);
            channel = scope.channel(model);
            if (channel == null) throw new Failure(403, "channel_denied");
        }

        private boolean authorized(Snapshot index) {
            var credential = index.state.keys.get(key.keyId);
            if (credential == null || !owner.equals(credential.owner)) return false;
            var fresh = new Scope(credential.key,
                    index.state.grants.getOrDefault(owner, EMPTY), definitions.routing());
            return channel.equals(fresh.channel(model));
        }

        /** A slow client may still be uploading the body at revocation time. */
        public void requireActive() {
            if (!authorized(snapshot())) throw new Failure(403, "channel_denied");
        }

        @Override public boolean accepts(TaskRpcStreamService.Grant grant) {
            if (!(grant instanceof Route r) || !channel.equals(r.value) || !r.models.contains(model)) return false;
            var index = current;
            if (index == null || !authorized(index)) return false;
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
