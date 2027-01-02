package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.google.gson.Gson;
import com.xa.mass.server.api.AccessKeyFilter.ApplicationKey;
import com.xa.mass.server.api.AccessKeyFilter.ApplicationKey.Identity;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.user.ProjectEnrollment;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.charset.StandardCharsets;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneId;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** One deployment's consumer authorizations. Only management operations write to PostgreSQL. */
public final class Consumption implements ProjectEnrollment, ApplicationKey, TaskRpcStreamService.RoutePolicy, AutoCloseable {
    private static final String KEY_PREFIX = "xllm_";
    public static final String PROPERTY = "llm.qualifiedApiProvider";
    public record PersonalKey(String keyId, String name, long revision, String createdAt,
                              Map<String,String> assignments, Set<String> unavailable,
                              boolean enabled, String expiresAt, String dailyLimitPoints, String totalLimitPoints,
                              Integer maxConcurrency, long secretRevision, String secretResetAt) {
        public PersonalKey(String keyId, String name, long revision, String createdAt,
                           Map<String,String> assignments, Set<String> unavailable) {
            this(keyId,name,revision,createdAt,assignments,unavailable,true,null,null,null,null,1,null);
        }
        public PersonalKey {
            // Original schema-4 offline records predate credential generations.
            if (secretRevision == 0) {
                enabled = true;
                secretRevision = 1;
            }
            if (secretRevision < 1 || secretRevision > revision) throw invalid("secretRevision");
            if (maxConcurrency != null && (maxConcurrency < 1 || maxConcurrency > 1024)) throw invalid("maxConcurrency");
            expiresAt = instant(expiresAt);
            secretResetAt = instant(secretResetAt);
            dailyLimitPoints = limit(dailyLimitPoints);
            totalLimitPoints = limit(totalLimitPoints);
            assignments = Map.copyOf(ModelGroups.selections(assignments));
            unavailable = Set.copyOf(unavailable);
            if (!Collections.disjoint(assignments.keySet(), unavailable) || revision < 1) throw invalid("key");
        }
    }
    private static String instant(Object value) {
        if (value == null) return null;
        try { return Instant.ofEpochMilli(Instant.parse(text(value)).toEpochMilli()).toString(); }
        catch (RuntimeException error) { throw invalid("expiresAt"); }
    }

    private static String limit(Object value) {
        if (value == null) return null;
        if (!(value instanceof String v) || !v.matches("(0|[1-9][0-9]{0,17})([.][0-9]{1,6})?"))
            throw invalid("limitPoints");
        return new BigDecimal(v).stripTrailingZeros().toPlainString();
    }
    private static Integer concurrency(Object value) {
        if (value == null) return null;
        if (!(value instanceof Long n) || n < 1 || n > 1024) throw invalid("maxConcurrency");
        return n.intValue();
    }

    public record Issued(PersonalKey key, String token) {
        @Override public String toString() { return "Issued[redacted]"; }
    }
    public record EligibleChannel(String displayName, Map<String, String> models, String multiplier, Map<String,List<String>> modelsByProtocol,
                                  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                  Boolean videoDeleteSupported,
                                  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                                  List<String> videoDraftModels) {}
    public record Terms(UUID groupIdentity, String groupId, String groupName, int multiplierUnits,
                        boolean chargeCredits, int userConcurrency) {
        public Terms(UUID groupIdentity, String groupId, String groupName, int multiplierUnits) {
            this(groupIdentity,groupId,groupName,multiplierUnits,false,4);
        }
    }
    /** Called once after a durable resolution or a known failed create. Revocation is permanent. */
    public void resolveVideo(String user,String key,BigDecimal held,BigDecimal debit,long finished) {
        var index=snapshot();
        var meter=index.meters.get(key);
        var credential=index.state.keys.get(key);
        if (meter!=null && credential!=null && user.equals(credential.owner())) meter.resolve(held,debit,finished);
    }

    public record Billing(boolean chargeCredits, int userConcurrency) {}
    public Billing billing(String user) {
        var group=snapshot().state.policy.forUser(user);
        return group==null || !group.enabled() ? new Billing(false,0) : new Billing(group.chargeCredits(), group.userConcurrency());
    }
    public record Access(String groupName, boolean enabled, Map<String, EligibleChannel> channels,
                         Map<String,String> defaults, String authorization) {}
    public record Member(String id, String name, String groupId, int keys, String agentId, boolean customer, String eligibility) {}
    public record Policy(long revision, long definitionRevision, List<ModelGroups.Group> groups,
                         String recommended, List<Member> members) {}
    public record Change(String model, String from, String to) {}
    public record MultiplierChange(String channel, String from, String to) {}
    public record Review(String confirmation, List<Change> changes, int bound, List<String> users,
                         int keys, String recommended, int available, int boundKeys,
                         List<MultiplierChange> multipliers, int priceKeys, int reconfigureKeys) {}
    public record Approval(String providerUserId, String hostKey, String apiProvider, String definitionId,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            ChannelReview review) {}
    public record Approvals(long revision, List<Approval> approvals) {
        public Approvals { approvals = List.copyOf(approvals); }
    }
    record Credential(String owner, String hash, PersonalKey key) {
        @Override public String toString() { return "Credential[redacted]"; }
    }
    record State(int schemaVersion, long revision, ModelGroups policy, Map<String, Credential> keys,
                         Approvals remote) {
        State {
            keys = Map.copyOf(keys);
            if (schemaVersion != 4 || revision < 0 || remote == null || policy == null) throw invalid("consumption");
        }
        State withKeys(Map<String, Credential> next) {
            return new State(schemaVersion, revision + 1, policy, next, remote);
        }
    }
    private record Snapshot(State state, Map<String, Identity> tokens, Map<List<String>, Approval> providers,
                            Map<String,List<PersonalKey>> byOwner, Map<String,KeySpend> meters) {
        List<PersonalKey> keysOf(String owner) { return byOwner.getOrDefault(owner, List.of()); }
        private static Map<List<String>, Approval> indexApprovals(Approvals remote) {
            var index = new HashMap<List<String>, Approval>();
            for (var a : remote.approvals)
                if (index.put(List.of(a.providerUserId, a.hostKey, a.apiProvider), a) != null)
                    throw invalid("approval");
            return Map.copyOf(index);
        }

        static Snapshot indexKeys(State state, Map<String,KeySpend> existing, Clock clock,
                                  Map<List<String>,Approval> providers) {
            var meters = new HashMap<String,KeySpend>();
            var tokens = new HashMap<String, Identity>();
            var byOwner = new HashMap<String, List<PersonalKey>>();
            state.keys.forEach((id, c) -> {
                byOwner.computeIfAbsent(c.owner, k -> new ArrayList<>()).add(c.key);
                var meter = existing.get(id);
                meters.put(id, meter != null ? meter : new KeySpend(clock, Instant.parse(c.key.createdAt()).toEpochMilli()));
                if (!id.equals(c.key.keyId) || tokens.put(c.hash, new Identity(c.owner, id, c.key.secretRevision)) != null)
                    throw invalid("key");
            });
            byOwner.replaceAll((user, keys) -> keys.stream().sorted(Comparator.comparing(PersonalKey::createdAt)).toList());
            return new Snapshot(state, Map.copyOf(tokens), providers, Map.copyOf(byOwner), Map.copyOf(meters));
        }

        Snapshot update(State next, Clock clock) {
            var approvals = state.remote == next.remote ? providers : indexApprovals(next.remote);
            return state.keys == next.keys ? new Snapshot(next, tokens, approvals, byOwner, meters)
                    : indexKeys(next, meters, clock, approvals);
        }

        // A single authorized edit already identifies the only changed credential.
        // Copy the maps we change, retaining the same live meter across edits and resets.
        Snapshot editKey(String id, Credential replacement, Clock clock) {
            var previous = state.keys.get(id);
            var owner = previous == null ? replacement.owner : previous.owner;
            if (replacement != null && (!id.equals(replacement.key.keyId) || !owner.equals(replacement.owner)))
                throw invalid("key");
            var keys = new HashMap<>(state.keys);
            if (replacement == null) keys.remove(id);
            else keys.put(id, replacement);

            var owned = new ArrayList<>(keysOf(owner));
            if (previous == null) {
                owned.add(replacement.key);
                owned.sort(Comparator.comparing(PersonalKey::createdAt));
            } else if (replacement == null) owned.remove(previous.key);
            else owned.set(owned.indexOf(previous.key), replacement.key);
            var owners = new HashMap<>(byOwner);
            if (owned.isEmpty()) owners.remove(owner);
            else owners.put(owner, List.copyOf(owned));

            var credentials = tokens;
            if (previous == null || replacement == null || !previous.hash.equals(replacement.hash)) {
                var index = new HashMap<>(tokens);
                if (previous != null) index.remove(previous.hash);
                if (replacement != null && index.putIfAbsent(replacement.hash,
                        new Identity(owner, id, replacement.key.secretRevision)) != null) throw invalid("key");
                credentials = Collections.unmodifiableMap(index);
            }
            var spend = meters;
            if (previous == null || replacement == null) {
                var index = new HashMap<>(meters);
                if (replacement == null) index.remove(id);
                else index.put(id, new KeySpend(clock, Instant.parse(replacement.key.createdAt).toEpochMilli()));
                spend = Collections.unmodifiableMap(index);
            }
            return new Snapshot(state.withKeys(keys), credentials, providers, Collections.unmodifiableMap(owners), spend);
        }
        @Override public String toString() { return "Snapshot[redacted]"; }
    }

    private static final Gson JSON = new Gson();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SupplyDefinitions definitions;
    private final ReentrantLock edits = new ReentrantLock();
    private final Supplier<UserDirectory> users;
    private volatile UserDirectory accounts;
    private final RuntimeDatabase database;
    private final Clock clock;
    private volatile Snapshot current;

    private <T> T withConsumption(Supplier<T> operation) {
        edits.lock();
        try {
            return operation.get();
        } finally {
            edits.unlock();
        }
    }

    // Keep the control-plane order across JDBC and publication. A Java 21 monitor
    // here pins carriers while the pool hands a connection to another claimant.
    <T> T withPolicy(Supplier<T> action) {
        return withConsumption(() -> definitions.withDefinitions(action));
    }

    private UserDirectory accounts() {
        var result = accounts;
        if (result == null) accounts = result = users.get();
        return result;
    }

    public Consumption(RuntimeDatabase database, SupplyDefinitions definitions, Supplier<UserDirectory> users)
            throws java.sql.SQLException {
        this(database,definitions,users,Clock.system(ZoneId.of("Asia/Shanghai")));
    }

    public Consumption(RuntimeDatabase database, SupplyDefinitions definitions, Supplier<UserDirectory> users, Clock clock)
            throws java.sql.SQLException {
        this.clock = clock;
        this.definitions = definitions;
        this.database = database;
        this.users = users;
        definitions.lockMakers();
        var state = database.inTransaction(ConsumptionRows::load);
        var d = definitions.routing();
        state.policy.groups().values().forEach(g -> g.validate(d));
        for (var credential : state.keys.values()) {
            var group = state.policy.forUser(credential.owner);
            for (var selection : credential.key.assignments.entrySet()) {
                String id = selection.getValue();
                var provider = d.apiProviders().get(id);
                // A paused channel remains a valid saved selection, never a live grant.
                var grant=group==null?null:group.channels().get(id);
                if (provider == null || grant == null || grant.covered(provider).stream().noneMatch(model ->
                        selection.getKey().equals(d.actualModels().get(model).modelProvider())))
                    throw invalid("assignments");
            }
        }
        var meters = database.inTransaction(c -> ConsumptionRows.loadSpend(c, clock, state));
        current = Snapshot.indexKeys(state, meters, clock, Snapshot.indexApprovals(state.remote));
        for (var a : state.remote.approvals)
            if (a.review != null) validateReview(a.definitionId, a.review);
    }

    private Snapshot snapshot() {
        var value = current;
        if (value == null) throw new Failure(503, "consumption_unavailable");
        return value;
    }

    private State read() {
        definitions.read();
        return snapshot().state;
    }

    private void save(State state) {
        var prior = snapshot();
        publish(prior, prior.update(state, clock), null);
    }

    private void saveKey(String id, Credential replacement) {
        var prior = snapshot();
        publish(prior, prior.editKey(id, replacement, clock), id);
    }

    private void publish(Snapshot prior, Snapshot next, String editedKey) {
        try {
            database.inTransaction(connection -> {
                ConsumptionRows.save(connection, prior.state, next.state, editedKey);
                return null;
            });
        }
        catch (RuntimeDatabase.UnconfirmedCommit unknown) {
            current = null;
            throw new Failure(503, "consumption_unavailable");
        }
        catch (Exception failure) {
            read();
            throw new Failure(503, "save_failed");
        }
        current = next;
    }

    @Override public void close() {
        edits.lock();
        try {
            current = null;
        } finally {
            edits.unlock();
        }
    }

    @Override public String prefix() { return KEY_PREFIX; }

    private static final java.util.regex.Pattern DESKTOP = java.util.regex.Pattern.compile(
            "/api/v1/llm/desktop/[a-zA-Z0-9_-]{1,64}/v1/(models|messages)");

    public static final String VIDEO_TASKS = "/api/v1/llm/ark/v3/contents/generations/tasks";
    private static final java.util.regex.Pattern VIDEO_ID = java.util.regex.Pattern.compile(VIDEO_TASKS + "/cgt-[0-9a-f]{32}");

    public boolean admits(String method, String path) {
        if (path.equals(VIDEO_TASKS)) return method.equals("GET") || method.equals("POST");
        if (VIDEO_ID.matcher(path).matches()) return method.equals("GET") || method.equals("DELETE");
        if (method.equals("GET") && path.equals("/api/v1/llm/v1/models")
                || method.equals("POST") && (path.equals("/api/v1/llm/v1/messages") || path.equals("/api/v1/llm/v1/responses"))) return true;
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

    List<PersonalKey> keys(String owner) {
        return snapshot().keysOf(owner);
    }

    public record KeyAccess(@com.fasterxml.jackson.annotation.JsonUnwrapped PersonalKey key,
                            Map<String,String> effectiveAssignments, boolean expired, KeySpend.KeySpendView spend) {}

    public List<KeyAccess> keyAccess(String owner) {
        definitions.read();
        var index = snapshot();
        var group = index.state.policy.forUser(owner);
        boolean active = group != null && group.enabled();
        var choices=active ? group.choices(definitions.routing()) : Map.of();
        return index.keysOf(owner).stream()
                .map(key -> new KeyAccess(key, effective(key,choices),
                        expired(key), index.meters.get(key.keyId).view())).toList();
    }

    private static Map<String,String> effective(PersonalKey key, Map<?,?> choices) {
        if (choices.keySet().containsAll(key.assignments.values())) return key.assignments;
        var retained=new TreeMap<>(key.assignments);
        retained.values().retainAll(choices.keySet());
        return Map.copyOf(retained);
    }

    public void validateQueries(java.util.function.Consumer<com.xa.mass.kernel.assignment.WorkerQuery> validator) {
        definitions.validateQueries(validator);
    }

    public SupplyDefinitions.Catalog catalog() { return definitions.catalog(); }

    private static String authorization(ModelGroups.Group g, SupplyDefinitions.Directory d) {
        return hash(g.groupIdentity() + "|" + g.revision() + "|" + d.revision());
    }

    public Access access(String owner) {
        var group = read().policy.forUser(owner);
        if (group == null || !group.enabled())
            return new Access(group == null ? "" : group.name(), false, Map.of(), Map.of(), "");
        var d = definitions.routing();
        var choices=group.choices(d);
        var defaults=new TreeMap<>(group.defaults());
        defaults.values().removeIf(id->!choices.containsKey(id));
        return new Access(group.name(), true, choices, defaults, authorization(group, d));
    }

    public Map<String,List<String>> modelsByProtocol(String owner, SupplyDefinitions.Directory directory) {
        var group = snapshot().state.policy.forUser(owner);
        if (group == null || !group.enabled()) return Map.of();
        var models = new TreeMap<String,Set<String>>();
        for (var offer : group.choices(directory).values())
            offer.modelsByProtocol().forEach((name, ids) ->
                    models.computeIfAbsent(name, ignored -> new TreeSet<>()).addAll(ids));
        var result = new TreeMap<String,List<String>>();
        models.forEach((name,ids) -> result.put(name,List.copyOf(ids)));
        return result;
    }

    private static Set<String> modelIds(Map<String,EligibleChannel> channels) {
        var result = new HashSet<String>();
        channels.values().forEach(c -> result.addAll(c.models.keySet()));
        return result;
    }

    private static void version(Map<String, Object> input, long expected) {
        if (!Long.valueOf(expected).equals(input.get("revision"))) throw new Failure(409, "revision_conflict");
    }

    public Issued issue(String owner, String id, Map<String, Object> input) {
        return withPolicy(() -> issue(owner, id, input, read(), definitions.routing()));
    }

    private Issued issue(String owner, String id, Map<String,Object> input, State state, SupplyDefinitions.Directory d) {
        PersonalKey existing = null;
        if (id == null) {
            fields(input, "name", "assignments", "authorization", "expiresAt", "dailyLimitPoints", "totalLimitPoints", "maxConcurrency");
            if (snapshot().keysOf(owner).size() >= 32)
                throw new Failure(409, "key_limit");
        } else {
            fields(input, "revision", "name", "assignments", "authorization", "expiresAt", "dailyLimitPoints", "totalLimitPoints", "maxConcurrency");
            existing = owned(state, owner, id);
            version(input, existing.revision);
        }
        Map<String,String> assignments;
        Set<String> unavailable;
        if (existing != null && !input.containsKey("assignments")) {
            assignments = existing.assignments;
            unavailable = existing.unavailable;
        } else {
            var group = state.policy.forUser(owner);
            if (group == null || !group.enabled()) throw new Failure(403, "channel_denied");
            if (!authorization(group,d).equals(input.get("authorization"))) throw new Failure(409, "revision_conflict");
            assignments = ModelGroups.selections(input.get("assignments"));
            if (assignments.isEmpty()) throw invalid("assignments");
            var choices = group.choices(d);
            assignments.forEach((maker, channel) -> {
                if (!choices.containsKey(channel) || !choices.get(channel).models.containsValue(maker))
                    throw new Failure(403, "channel_denied");
            });
            unavailable = Set.of();
        }
        String name = existing != null && !input.containsKey("name") ? existing.name : text(input.get("name")).strip();
        if (name.isEmpty() || name.length() > 64 || name.chars().anyMatch(Character::isISOControl)) throw invalid("name");
        String token = null;
        var prior = id == null ? null : state.keys.get(id);
        if (prior == null) {
            id = UUID.randomUUID().toString();
            token = newSecret();
        }
        var key = new PersonalKey(id, name, prior == null ? 1 : prior.key.revision + 1,
                prior == null ? clock.instant().toString() : prior.key.createdAt, assignments, unavailable,
                existing == null || existing.enabled,
                instant(input.getOrDefault("expiresAt", existing == null ? null : existing.expiresAt)),
                limit(input.getOrDefault("dailyLimitPoints", existing == null ? null : existing.dailyLimitPoints)),
                limit(input.getOrDefault("totalLimitPoints", existing == null ? null : existing.totalLimitPoints)),
                input.containsKey("maxConcurrency") ? concurrency(input.get("maxConcurrency")) :
                        existing == null ? null : existing.maxConcurrency,
                existing == null ? 1 : existing.secretRevision, existing == null ? null : existing.secretResetAt);
        saveKey(id, new Credential(owner, prior == null ? hash(token) : prior.hash, key));
        return new Issued(key, token);
    }

    private static String newSecret() {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public Issued reset(String owner, String id, Map<String,Object> input) {
        fields(input, "revision");
        return change(owner,id,input,null);
    }
    public PersonalKey enable(String owner, String id, Map<String,Object> input) {
        fields(input, "revision","enabled");
        if (!(input.get("enabled") instanceof Boolean enabled)) throw invalid("enabled");
        return change(owner,id,input,enabled).key;
    }
    private Issued change(String owner, String id, Map<String,Object> input, Boolean enabled) {
        return withConsumption(() -> {
            var state = read();
            var key = owned(state, owner, id);
            version(input, key.revision);
            boolean reset = enabled == null;
            if (!reset && key.enabled == enabled) return new Issued(key,null);
            String token = reset ? newSecret() : null;
            var next = new PersonalKey(id, key.name, key.revision+1, key.createdAt, key.assignments, key.unavailable,
                    reset ? key.enabled : enabled, key.expiresAt, key.dailyLimitPoints, key.totalLimitPoints, key.maxConcurrency,
                    reset ? key.secretRevision+1 : key.secretRevision, reset ? clock.instant().toString() : key.secretResetAt);
            saveKey(id, new Credential(owner, reset ? hash(token) : state.keys.get(id).hash, next));
            return new Issued(next, token);
        });
    }

    public void revoke(String owner, String id, Map<String, Object> input) {
        edits.lock();
        try {
            fields(input, "revision");
            var state = read();
            version(input, owned(state, owner, id).revision);
            saveKey(id, null);
        } finally {
            edits.unlock();
        }
    }

    public record Grantable(String id, String name, boolean selected) {}
    public record OfferPolicy(String revision, List<Grantable> groups,
                              Invitations.InvitationSummary invitation) {}

    @Override public String projectId() { return "chat"; }

    private void requireAgent(String agent) {
        var actor = accounts().findUser(agent);
        if (actor == null || !actor.enabled() || !accounts().allowed(agent,"customers.create", projectId()))
            throw new Failure(403,"agent_unavailable");
    }

    /** Editing uses group names and IDs. The grant itself is bound to the non-reusable group identity. */
    public OfferPolicy agentPolicy(String agent, String revision, List<String> selected) {
        return withPolicy(() -> {
            requireAgent(agent);
            var state = read();
            var groups = state.policy.groups();
            try {
                return database.inTransaction(c -> {
                    var granted = ConsumptionRows.agentOffers(c, agent);
                    var version = agentRevision(agent, granted, state);
                    if (selected != null) {
                        if (!version.equals(revision)) throw new Failure(409,"revision_conflict");
                        var ids = new HashSet<UUID>();
                        for (var id:selected) {
                            var group = groups.get(id);
                            if (group == null || !group.enabled() || !ids.add(group.groupIdentity()))
                                throw new Failure(400,"invalid_group");
                        }
                        ConsumptionRows.saveOffers(c, agent, granted.keySet(), ids);
                        granted = ConsumptionRows.agentOffers(c, agent);
                        version = agentRevision(agent, granted, state);
                    }
                    var chosen = granted.keySet();
                    return new OfferPolicy(version, groups.values().stream().filter(ModelGroups.Group::enabled)
                            .sorted(Comparator.comparing(ModelGroups.Group::id))
                            .map(g -> new Grantable(g.id(), g.name(), chosen.contains(g.groupIdentity()))).toList(),
                            Invitations.summary(c,agent));
                });
            } catch (java.sql.SQLException e) { throw new Failure(503,"consumption_unavailable"); }
        });
    }

    private String agentRevision(String agent, Map<UUID, UUID> granted, State state) {
        var d = definitions.routing();
        var options = new TreeMap<String,String>();
        for (var group : state.policy.groups().values())
            if (group.enabled()) options.put(group.id(), offerRevision(group, d));
        return hash(JSON.toJson(List.of(agent, new TreeMap<>(granted), options)));
    }

    static String offerRevision(ModelGroups.Group group, SupplyDefinitions.Directory d) {
        var channels = new TreeMap<String,Object>();
        group.choices(d).forEach((channel, choice) -> channels.put(channel,
                List.of(new TreeMap<>(choice.models()), new TreeMap<>(choice.modelsByProtocol()), choice.multiplier())));
        return hash(JSON.toJson(List.of(group.groupIdentity(), group.revision(), channels)));
    }

    @Override public List<Offer> offers(String agent) {
        return withPolicy(() -> {
            accounts().requireActiveSponsor(agent, projectId());
            var policy = read().policy;
            var d = definitions.routing();
            Map<UUID, UUID> granted;
            try { granted = database.inTransaction(c -> ConsumptionRows.agentOffers(c, agent)); }
            catch (java.sql.SQLException e) { throw new ServerException(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE,"offers.read", null, e); }
            var result = new ArrayList<Offer>();
            result.add(new Offer("","暂不分组", 0, hash(agent+"|unassigned")));
            policy.groups().values().stream().filter(g -> g.enabled() && granted.containsKey(g.groupIdentity()))
                    .sorted(Comparator.comparing(ModelGroups.Group::id))
                    .map(g -> new Offer(g.id(), g.name(), modelIds(g.choices(d)).size(),
                            hash(agent+"|"+granted.get(g.groupIdentity())+"|"+offerRevision(g, d))))
                    .forEach(result::add);
            return List.copyOf(result);
        });
    }

    private volatile java.util.function.Consumer<String> activity = user -> {};

    /** Boot connects the existing observation index before accepting traffic. */
    public void observeActivity(java.util.function.Consumer<String> check) {
        activity = Objects.requireNonNull(check);
    }

    @Override public RuntimeDatabase.SqlTransaction<Void> checkExisting(String user) {
        return c -> {
            checkFirstJoin(c, user);
            return null;
        };
    }

    void checkFirstJoin(java.sql.Connection c, String user) throws java.sql.SQLException {
        var index = snapshot();
        if (ConsumptionRows.customer(c, user))
            throw new ServerException(ServerErrorCode.EXISTING_CUSTOMER, "offers.customer", null, null);
        if (index.state.policy.forUser(user) != null || !index.keysOf(user).isEmpty())
            throw new ServerException(ServerErrorCode.EXISTING_GRANT, "offers.customer", null, null);
        try (var q = c.prepareStatement("SELECT 1 FROM llm.usage_calls WHERE user_id=? "
                + "UNION ALL SELECT 1 FROM llm.video_tasks WHERE user_id=? AND state <> 'rejected' LIMIT 1")) {
            q.setString(1, user);
            q.setString(2, user);
            try (var rows = q.executeQuery()) {
                if (rows.next()) throw new ServerException(ServerErrorCode.EXISTING_USAGE, "offers.history", null, null);
            }
        }
        activity.accept(user);
    }

    @Override public UserDirectory.IssuedAccessKey activate(String agent, String user, boolean existing, Offer offer, Commit commit) {
        return withPolicy(() -> {
            if (!offers(agent).contains(offer)) throw new ServerException(ServerErrorCode.ENROLLMENT_CONFLICT,"offers.activate", null, null);
            var state = read();
            var publication = offer.id().isEmpty() ? current :
                    new Snapshot(new State(4, state.revision+1, state.policy.assign(user, offer.id()), state.keys, state.remote),
                            current.tokens, current.providers, current.byOwner, current.meters);
            return commit.apply(c -> {
                if (existing) checkFirstJoin(c, user);
                registerCustomer(c, user);
                if (publication != current) ConsumptionRows.save(c, state, publication.state);
                ConsumptionRows.assignCustomer(c, user, agent, agent);
                return null;
            }, () -> current = publication);
        });
    }

    RuntimeDatabase database() { return database; }

    ModelGroups invitationGroups() { return read().policy; }

    SupplyDefinitions.Directory invitationDirectory() { return definitions.routing(); }

    /** The caller holds the policy and definition locks through the application's single commit. */
    void enrollInvited(com.xa.mass.server.user.BrowserLogin.Applicant applicant, String name, String agent,
                       java.math.BigDecimal gift, com.xa.mass.server.credits.PlatformWallet wallets,
                       String group, UserDirectory.InvitationWrite receipt) {
        var state = read();
        var user = applicant.userId();
        var publication = new Snapshot(new State(4,state.revision+1,state.policy.assign(user,group),state.keys,state.remote),
                current.tokens,current.providers,current.byOwner,current.meters);
        applicant.enroll(name,agent,gift,wallets,(c,claims,day) -> {
            if (applicant.existing()) checkFirstJoin(c,user);
            registerCustomer(c,user);
            ConsumptionRows.save(c,state,publication.state);
            if (agent!=null) ConsumptionRows.assignCustomer(c,user,agent,agent);
            receipt.insert(c,claims,day);
        }, () -> current=publication);
    }

    public record EnrollmentGroup(String id, String name, int models, int channels, boolean recommended, String authorization) {}
    public record Enrollment(String accessKey, String groupId) {
        @Override public String toString() { return "Enrollment[redacted]"; }
    }

    public List<EnrollmentGroup> enrollmentGroups(com.xa.mass.server.task.access.TaskCaller caller) {
        return withConsumption(() -> {
            var policy = read().policy;
            var d = definitions.routing();
            boolean all = caller.allowed("projects.manage","chat");
            var own = policy.forUser(caller.userId());
            return policy.groups().values().stream().filter(g -> g.enabled() && (all || g == own))
                    .sorted(Comparator.comparing(ModelGroups.Group::name))
                    .map(g -> new EnrollmentGroup(g.id(), g.name(), modelIds(g.choices(d)).size(), g.channels().size(),
                            g.id().equals(policy.recommended()), authorization(g, d))).toList();
        });
    }

    public static Void registerCustomer(java.sql.Connection db, String id) throws java.sql.SQLException {
        try (var insert = db.prepareStatement("INSERT INTO llm.customers(user_id) VALUES(?)")) {
            insert.setString(1, id);
            insert.executeUpdate();
        }
        return null;
    }

    public static boolean assignedCustomer(java.sql.Connection db, String id, boolean toSupply) throws java.sql.SQLException {
        return ConsumptionRows.assignedCustomer(db, id, toSupply);
    }

    public Set<String> groupedUsers() {
        return snapshot().state.policy.members().keySet();
    }

    /** Only the administrator's directory views need the full list. */
    public Map<String,String> affiliations() {
        try { return database.inTransaction(ConsumptionRows::affiliations); }
        catch (java.sql.SQLException e) { throw new Failure(503, "consumption_unavailable"); }
    }

    public Enrollment enroll(com.xa.mass.server.task.access.TaskCaller caller, String id,
                                          String name, String groupId, String version, String agentId) {
        return withPolicy(() -> {
            if (agentId != null) {
                caller.require("projects.manage","chat");
            }
            var state = read();
            if (!groupId.isEmpty()) {
                var option = enrollmentGroups(caller).stream().filter(g -> g.id.equals(groupId)).findFirst()
                        .orElseThrow(() -> new Failure(403, "group_denied"));
                if (!option.authorization.equals(version)) throw new Failure(409, "revision_conflict");
            }
            var publication = groupId.isEmpty() ? current :
                    new Snapshot(new State(4, state.revision + 1, state.policy.assign(id, groupId), state.keys, state.remote),
                            current.tokens, current.providers, current.byOwner, current.meters);
            var issued = accounts().createMember(caller, id, name, connection -> {
                registerCustomer(connection, id);
                if (!groupId.isEmpty()) ConsumptionRows.save(connection, state, publication.state);
                // The directory serializes agent key changes and this callback, including ungrouped enrollments.
                if (agentId != null) {
                    var agent = accounts().findUser(agentId);
                    if (agent == null || !accounts().allowed(agentId,"chat.customers.view","chat") || !agent.enabled())
                        throw new Failure(409, "agent_unavailable");
                    ConsumptionRows.assignCustomer(connection, id, agentId, caller.userId());
                }
                return null;
            }, () -> current = publication);
            return new Enrollment(issued.accessKey(), groupId);
        });
    }

    public record Options(long revision, long definitionRevision, String recommended, List<ModelGroups.Group> groups,
                          Map<String,Integer> counts) {}

    public Options options(boolean includeDisabled) {
        var state = read();
        var counts = new HashMap<String,Integer>();
        if (includeDisabled) state.policy.members().values().forEach(id -> counts.merge(id, 1, Integer::sum));
        return new Options(state.revision, definitions.routing().revision(), state.policy.recommended(),
                state.policy.groups().values().stream().filter(g -> includeDisabled || g.enabled())
                        .sorted(Comparator.comparing(ModelGroups.Group::name)).toList(), counts);
    }

    public Map<String,Integer> customerCounts() {
        try { return database.inTransaction(ConsumptionRows::customerCounts); }
        catch (java.sql.SQLException e) { throw new Failure(503, "consumption_unavailable"); }
    }

    public Policy policy() {
        definitions.read();
        var index = snapshot();
        var state = index.state;
        var users = accounts().users();
        var agents = affiliations();
        Set<String> customers;
        try { customers = database.inTransaction(ConsumptionRows::customers); }
        catch (java.sql.SQLException e) { throw new Failure(503,"consumption_unavailable"); }
        var members = users.stream().map(u -> {
                    boolean granted = accounts().allowed(u.userId(), "chat.use", "chat");
                    var group = state.policy.members().get(u.userId());
                    if (!granted && group == null && !customers.contains(u.userId())) return null;
                    return new Member(u.userId(), u.displayName(), group == null ? "" : group, index.keysOf(u.userId()).size(),
                            agents.get(u.userId()), customers.contains(u.userId()),
                            !granted ? "no_project" : !u.enabled() ? "disabled" : "eligible");
                }).filter(Objects::nonNull)
                .sorted(Comparator.comparing(Member::id)).toList();
        return new Policy(state.revision, definitions.routing().revision(),
                state.policy.groups().values().stream().sorted(Comparator.comparing(ModelGroups.Group::name)).toList(),
                state.policy.recommended(), members);
    }

    /** A preview is stateless. Rebuild it from current facts before accepting its confirmation. */
    public record Expansion(List<String> groups, Set<String> added, int members, int keys, String confirmation,
                            Map<String,List<String>> addedByProtocol, List<String> upgradeHosts,
                            List<String> reviewHosts) {}

    private java.util.function.Function<String,List<String>> legacyHosts = ignored -> List.of();
    public void inspectLegacyHosts(java.util.function.Function<String,List<String>> observe) {
        legacyHosts = observe;
    }

    public Expansion expansion(Map<String,Object> input) {
        return withPolicy(() -> {
            var state = read();
            var d = definitions.routing();
            version(input, d.revision());
            var id = text(input.get("id"));
            var previous = d.apiProviders().get(id);
            if (previous == null) throw new Failure(404, "unknown_definition");
            var data = new HashMap<>(input);
            data.remove("confirmation");
            var next = SupplyDefinitions.proposal(d,id,data);
            var added = new TreeSet<String>();
            var additions = new TreeMap<String,List<String>>();
            var signature = new TreeMap<String,Object>();
            next.protocols().forEach((protocol, route) -> {
                var prior = previous.protocols().get(protocol);
                var ids = new TreeSet<>(route.modelMapping().keySet());
                if (prior != null) ids.removeAll(prior.modelMapping().keySet());
                if (!ids.isEmpty()) {
                    additions.put(protocol,List.copyOf(ids));
                    added.addAll(ids);
                }
                signature.put(protocol,List.of(route.addressMode(),route.hostAddress() ? "" : route.endpoint().toASCIIString(),
                        route.authentication(),new TreeMap<>(route.modelMapping())));
            });
            var groups = new TreeMap<String,String>();
            var makers = new HashMap<String,Set<String>>();
            if (!added.isEmpty()) state.policy.groups().forEach((groupId, group) -> {
                var grant = group.channels().get(id);
                if (grant == null) return;
                for (var model : added) if (grant.includes(model)
                        && (!d.actualModels().get(model).video() || grant.videoEnabled())) {
                    groups.put(groupId,group.name());
                    makers.computeIfAbsent(groupId, ignored -> new HashSet<>()).add(d.actualModels().get(model).modelProvider());
                }
            });
            int members = (int) state.policy.members().values().stream().filter(groups::containsKey).count();
            int keys = 0;
            for (var credential : state.keys.values()) {
                var affected = makers.get(state.policy.members().get(credential.owner));
                if (affected != null && affected.stream().anyMatch(maker ->
                        id.equals(credential.key.assignments.get(maker)))) keys++;
            }
            var reviews = new TreeSet<String>();
            if (additions.containsKey(ApiProviderConfig.MESSAGES) || additions.containsKey(ApiProviderConfig.RESPONSES))
                for (var approval : state.remote.approvals)
                    if (approval.definitionId.equals(id)) reviews.add(approval.hostKey);
            var upgrade = next.shared() && !previous.shared() ? legacyHosts.apply(id) : List.<String>of();
            var confirmation = hash(JSON.toJson(List.of(state.revision, state.remote.revision, d.revision(), id, signature)));
            return new Expansion(List.copyOf(groups.values()), added, members, keys, confirmation,
                    additions, upgrade, List.copyOf(reviews));
        });
    }

    public SupplyDefinitions.Directory extend(Map<String,Object> input) {
        return withPolicy(() -> {
            var impact = expansion(input);
            var data = new HashMap<>(input);
            var confirmation = data.remove("confirmation");
            if (!impact.upgradeHosts.isEmpty()) throw new Failure(409, "host_upgrade_required");
            boolean newProtocol = !definitions.read().apiProviders().get(input.get("id")).protocols()
                    .keySet().containsAll(impact.addedByProtocol.keySet());
            if ((newProtocol || !impact.groups.isEmpty() || confirmation != null) && !impact.confirmation.equals(confirmation))
                throw new Failure(409, "revision_conflict");
            return definitions.change(SupplyDefinitions.Kind.CHANNEL, data);
        });
    }

    public Review change(Map<String, Object> input, boolean apply) {
        return withPolicy(() -> {
            var state = read();
            var d = definitions.routing();
            version(input, state.revision);
            if (!Long.valueOf(d.revision()).equals(input.get("definitionRevision")))
                throw new Failure(409, "revision_conflict");
            var policy = state.policy;
            ModelGroups next;
            ModelGroups.Group before, after;
            var bound = new TreeSet<String>();
            String member = null;
            if (input.containsKey("deleteGroupId")) {
                fields(input, "revision", "definitionRevision", "deleteGroupId", "confirmation");
                String id = text(input.get("deleteGroupId"));
                next = policy.deleteEmpty(id);
                before = policy.groups().get(id);
                after = null;
            } else if (input.get("group") instanceof Map<?, ?> draft) {
                fields(input, "revision", "definitionRevision", "group", "confirmation");
                next = policy.edit(draft, d);
                String id = text(draft.get("id"));
                before = policy.groups().get(id);
                after = next.groups().get(id);
                policy.members().forEach((user, g) -> { if (id.equals(g)) bound.add(user); });
            } else {
                fields(input, "revision", "definitionRevision", "userId", "groupId", "confirmation");
                member = text(input.get("userId"));
                if (!(input.get("groupId") instanceof String id)) throw invalid("groupId");
                var account = accounts().findUser(member);
                if (account == null) throw new Failure(404, "unknown_user");
                if (id.isEmpty() ? policy.forUser(member) == null :
                        !accounts().allowed(member,"chat.use","chat") || !account.enabled())
                    throw new Failure(403,"group_denied");
                next = policy.assign(member, id);
                before = policy.forUser(member);
                after = next.forUser(member);
                bound.add(member);
            }
            var previous = before == null || !before.enabled() ? Map.<String,EligibleChannel>of() : before.choices(d);
            var retained = after == null ? Map.<String,EligibleChannel>of() : after.choices(d,true);
            var following = after == null || !after.enabled() ? Map.<String,EligibleChannel>of() : after.choices(d);
            var changes = changes(previous, following);
            var multipliers = new ArrayList<MultiplierChange>();
            if (after != null) after.channels().forEach((channel, grant) -> {
                var old = before == null ? null : before.channels().get(channel);
                if (old == null || !old.multiplier().equals(grant.multiplier()))
                    multipliers.add(new MultiplierChange(channel, old == null ? "" : old.multiplier(), grant.multiplier()));
            });
            var affected = new TreeSet<String>();
            if (!changes.isEmpty()) affected.addAll(bound);
            var updated = state.keys;
            // With the same grant revision, no Key needs pruning or a per-model comparison.
            boolean unchangedAccess = member == null && before != null && after != null
                    && before.revision() == after.revision();
            var repriced = new HashSet<String>();
            for (var change : multipliers) repriced.add(change.channel);
            int keys = 0, total = 0, priceKeys = 0, reconfigureKeys = 0;
            for (var entry : state.keys.entrySet()) {
                var c = entry.getValue();
                if (!bound.contains(c.owner)) continue;
                total++;
                if (unchangedAccess) {
                    if (before.enabled() && !Collections.disjoint(repriced, c.key.assignments.values())) priceKeys++;
                    continue;
                }
                var chosen = new TreeMap<>(c.key.assignments);
                var lost = new TreeSet<>(c.key.unavailable);
                boolean impact = false, priceImpact = false;
                for (var route : c.key.assignments.entrySet()) {
                    var channel = route.getValue();
                    var maker = route.getKey();
                    var oldModels = covered(previous, maker, channel);
                    var newModels = covered(following, maker, channel);
                    if (!oldModels.equals(newModels)) impact = true;
                    if (!Collections.disjoint(oldModels, newModels)
                            && !previous.get(channel).multiplier.equals(following.get(channel).multiplier))
                        priceImpact = true;
                    if (covered(retained, maker, channel).isEmpty()) {
                        chosen.remove(maker);
                        lost.add(maker);
                        impact = true;
                    }
                }
                if (impact) { keys++; affected.add(c.owner); }
                if (priceImpact) priceKeys++;
                if (chosen.size() != c.key.assignments.size()) {
                    reconfigureKeys++;
                    if (updated == state.keys) updated = new HashMap<>(state.keys);
                    updated.put(entry.getKey(), new Credential(c.owner, c.hash, new PersonalKey(c.key.keyId,
                            c.key.name, c.key.revision + 1, c.key.createdAt, chosen, lost,
                            c.key.enabled, c.key.expiresAt, c.key.dailyLimitPoints, c.key.totalLimitPoints,
                            c.key.maxConcurrency, c.key.secretRevision, c.key.secretResetAt)));
                }
            }
            int available = member == null ? 0 : modelIds(following).size();
            // A new group's random identity is assigned by the server, never supplied by the reviewer.
            Object reviewed = before == null && member == null
                    ? List.of(after.id(), after.name(), after.description(), after.enabled(), after.channels(), after.defaults(),
                              after.chargeCredits(), after.userConcurrency())
                    : after;
            var confirmation = hash(JSON.toJson(Arrays.asList(state.revision, d.revision(), member, before, reviewed,
                    next.recommended(), affected, keys, available, priceKeys, reconfigureKeys)));
            var review = new Review(confirmation, changes, bound.size(), List.copyOf(affected), keys,
                    next.recommended(), available, total, List.copyOf(multipliers), priceKeys, reconfigureKeys);
            if (apply) {
                if (!confirmation.equals(input.get("confirmation"))) throw new Failure(409, "revision_conflict");
                save(new State(state.schemaVersion, state.revision + 1, next, updated, state.remote));
            }
            return review;
        });
    }

    private static Set<String> covered(Map<String,EligibleChannel> options, String maker, String channel) {
        var choice = options.get(channel);
        if (choice == null) return Set.of();
        var ids = new HashSet<String>();
        choice.models.forEach((id, owner) -> { if (maker.equals(owner)) ids.add(id); });
        return ids;
    }

    private static List<Change> changes(Map<String,EligibleChannel> before, Map<String,EligibleChannel> after) {
        var changes = new ArrayList<Change>();
        var channels = new TreeSet<>(before.keySet());
        channels.addAll(after.keySet());
        for (String channel : channels) {
            var a = before.containsKey(channel) ? before.get(channel).models.keySet() : Set.<String>of();
            var b = after.containsKey(channel) ? after.get(channel).models.keySet() : Set.<String>of();
            for (String id : new TreeSet<>(a)) if (!b.contains(id)) changes.add(new Change(id, channel, ""));
            for (String id : new TreeSet<>(b)) if (!a.contains(id)) changes.add(new Change(id, "", channel));
        }
        return List.copyOf(changes);
    }

    private ChannelReview review(Map<String, Object> input) {
        if (!(input.get("review") instanceof Map<?, ?> m) || !(m.get("definitionRevision") instanceof Long revision))
            throw invalid("review");
        var id = text(m.get("definitionId"));
        var fingerprint = text(m.get("fingerprint"));
        ChannelReview review;
        if (m.containsKey("protocols")) {
            fields(m, "definitionId", "definitionRevision", "protocols", "fingerprint");
            if (!(m.get("protocols") instanceof Map<?,?> protocols)) throw invalid("review");
            var routes = new TreeMap<String,ChannelReview.Evidence>();
            protocols.forEach((name, value) -> {
                if (!(value instanceof Map<?,?> spec)) throw invalid("review");
                fields(spec,"addressMode","endpointDigest","authentication","modelMapping");
                routes.put(text(name),new ChannelReview.Evidence(text(spec.get("addressMode")),
                        text(spec.get("endpointDigest")),text(spec.get("authentication")),ApiProviderConfig.mapping(spec)));
            });
            review = new ChannelReview(id, revision, null, null, null, null, fingerprint, routes);
        } else {
            fields(m, "definitionId", "definitionRevision", "addressMode", "authentication",
                    "modelMapping", "endpointDigest", "fingerprint");
            review = new ChannelReview(id,revision,text(m.get("addressMode")),text(m.get("endpointDigest")),
                    text(m.get("authentication")),ApiProviderConfig.mapping(m),fingerprint,null);
        }
        validateReview(text(input.get("definitionId")), review);
        return review;
    }

    private void validateReview(String id, ChannelReview review) {
        var target = definitions.routing().apiProviders().get(id);
        if (!id.equals(review.definitionId()) || target == null || target.textRoutes() == 0
                || review.routes().containsKey(ApiProviderConfig.VIDEO) || !compatible(target, review)
                || !ChannelReview.fingerprint(id,review.definitionRevision(),review.routes()).equals(review.fingerprint()))
            throw new Failure(409, "invalid_review");
    }

    // Older adopted snapshots can continue serving exactly what was reviewed.
    private static boolean compatible(SupplyDefinitions.ApiProvider target, ChannelReview review) {
        if (review.definitionRevision() <= 0 || review.definitionRevision() > target.definitionRevision()) return false;
        boolean latest = review.definitionRevision() == target.definitionRevision();
        var routes = review.routes();
        // Files and remote approvals can adopt the complete text portion of a mixed template.
        int expected = routes.containsKey(ApiProviderConfig.VIDEO) ? target.protocols().size() : target.textRoutes();
        if (latest && routes.size() != expected) return false;
        for (var entry : routes.entrySet()) {
            var route = target.protocols().get(entry.getKey());
            var e = entry.getValue();
            if (route == null || !e.addressMode().equals(route.addressMode())
                    || !e.authentication().equals(route.authentication())
                    || !e.endpointDigest().matches("[a-f0-9]{64}")
                    || !route.hostAddress() && !ChannelReview.endpointDigest(route.endpoint()).equals(e.endpointDigest())
                    || e.modelMapping().isEmpty() || latest && !route.modelMapping().equals(e.modelMapping())
                    || !route.modelMapping().entrySet().containsAll(e.modelMapping().entrySet())) return false;
        }
        return true;
    }

    public Approvals approvals() { return read().remote; }

    public Approvals approve(Map<String, Object> input, boolean remove) {
        return withConsumption(() -> {
            if (!remove) fields(input, "revision", "providerUserId", "hostKey", "apiProvider", "definitionId", "review");
            else fields(input, "revision", "providerUserId", "hostKey", "apiProvider", "definitionId");
            var state = read();
            version(input, state.remote.revision);
            var list = new ArrayList<>(state.remote.approvals);
            var a = new Approval(text(input.get("providerUserId")), text(input.get("hostKey")),
                    text(input.get("apiProvider")), text(input.get("definitionId")),
                    !remove ? review(input) : null);
            if (remove) {
                var prior = snapshot().providers.get(List.of(a.providerUserId, a.hostKey, a.apiProvider));
                if (prior == null || !prior.definitionId.equals(a.definitionId) || !list.remove(prior)) throw new Failure(404, "unknown_approval");
            } else {
                if (!accounts().canSupply(a.providerUserId) || !ApiProviderConfig.validId(a.apiProvider)
                        || a.hostKey.length() > 128 || a.hostKey.contains("/") || a.hostKey.chars().anyMatch(Character::isISOControl)
                        || !definitions.routing().apiProviders().containsKey(a.definitionId)) throw invalid("approval");
                if (snapshot().providers.containsKey(List.of(a.providerUserId, a.hostKey, a.apiProvider)))
                    throw new Failure(409, "duplicate");
                list.add(a);
            }
            var next = new Approvals(state.remote.revision + 1, list);
            save(new State(state.schemaVersion, state.revision + 1, state.policy, state.keys, next));
            return next;
        });
    }

    private static PersonalKey owned(State state, String owner, String id) {
        var credential = id == null ? null : state.keys.get(id);
        if (credential == null || !owner.equals(credential.owner)) throw new Failure(403, "key_required");
        return credential.key;
    }

    public record Scope(PersonalKey key, ModelGroups.Group group, SupplyDefinitions.Catalog catalog) {
        public SupplyDefinitions.Directory directory() { return catalog.directory(); }
        public String maker(String model) {
            var registered = directory().actualModels().get(model);
            return registered == null ? null : registered.modelProvider();
        }
        public String channel(String model) {
            if (group == null || !group.enabled()) return null;
            var maker = maker(model);
            var channel = maker == null ? null : key.assignments.get(maker);
            return channel != null && group.covers(channel, model, directory()) ? channel : null;
        }
    }

    public Scope scope(String owner, String id) {
        return scope(owner,id,null,null);
    }

    /** Attribute a denial only to the owner's verified credential, never to an unchecked selector. */
    public Scope scope(String owner, String id, Long generation, java.util.function.Consumer<PersonalKey> verified) {
        var state = snapshot().state;
        var key = owned(state, owner, id);
        if (generation != null && generation != key.secretRevision) throw new Failure(401,"key_invalid");
        if (verified != null) verified.accept(key);
        requireUsable(key);
        return new Scope(key, state.policy.forUser(owner), definitions.catalog());
    }

    private boolean expired(PersonalKey key) {
        return key.expiresAt != null && clock.millis() >= Instant.parse(key.expiresAt).toEpochMilli();
    }
    private void requireUsable(PersonalKey key) {
        if (!key.enabled) throw new Failure(403, "key_paused");
        if (expired(key)) throw new Failure(403, "key_expired");
    }

    boolean trusted(MessagesProvider upstream) {
        var c = upstream.channel;
        if (c.definitionId == null || current == null) return false;
        SupplyDefinitions.ApiProvider target;
        try { target = definitions.routing().apiProviders().get(c.definitionId); }
        catch (Failure unavailable) { return false; }
        if (target == null) return false;
        if (!c.protocols.keySet().equals(Set.of(ApiProviderConfig.VIDEO))) return compatible(target, c.review);
        // Video-only snapshots predate protocol maps and never have remote approvals.
        if (!target.hasVideo()) return false;
        var route = c.single();
        var video = target.protocols().get(ApiProviderConfig.VIDEO);
        return c.definitionRevision <= target.definitionRevision() && video.sameTarget(route)
                && video.modelMapping().entrySet().containsAll(route.modelMapping().entrySet())
                && (c.definitionRevision < target.definitionRevision() || video.modelMapping().equals(route.modelMapping()));
    }

    @Override public String property() { return PROPERTY; }

    private record Route(String value, long version, Map<String,Set<String>> scope, Approval approval,
                         boolean legacy, String videoHost, String videoInstance)
            implements TaskRpcStreamService.Grant {
        boolean supports(String protocol, String model) { return scope.getOrDefault(protocol, Set.of()).contains(model); }
    }

    @Override public TaskRpcStreamService.Grant qualify(boolean local, String providerUser, Map<String, String> facts) {
        var index = current;
        var id = facts.get("llm.definitionId");
        if (index == null || id == null || !local && providerUser == null) return null;
        try {
            var target = definitions.routing().apiProviders().get(id);
            long version = Long.parseLong(facts.get("llm.definitionRevision"));
            if (target == null || version <= 0 || version > target.definitionRevision() || !local && target.textRoutes() == 0)
                return null;
            var fingerprint = text(facts.get(ChannelReview.PROPERTY));
            Approval approval = null;
            if (!local) {
                approval = index.providers.get(List.of(providerUser, text(facts.get("llm.hostKey")),
                        text(facts.get("llm.apiProvider"))));
                if (approval == null || !approval.definitionId.equals(id) || approval.review == null
                        || version != approval.review.definitionRevision() || !fingerprint.equals(approval.review.fingerprint()))
                    return null;
            }
            var models = Set.copyOf(MessagesProvider.advertisedModels(facts.get("chat.models")));
            var scope = new HashMap<String,Set<String>>();
            addScope(facts,scope,ApiProviderConfig.MESSAGES,ApiProviderConfig.MESSAGES_MODELS);
            addScope(facts,scope,ApiProviderConfig.RESPONSES,ApiProviderConfig.RESPONSES_MODELS);
            // Video model IDs are disjoint from text IDs. Only an installed local video
            // Handler may qualify through this branch, including after a template expands.
            boolean video = local && scope.isEmpty() && target.hasVideo() && target.videoMapping().keySet().containsAll(models);
            boolean legacy = scope.isEmpty() && !video;
            if (video) {
                scope.put(ApiProviderConfig.VIDEO, models);
            } else if (legacy) {
                if (target.shared()) return null;
                scope.put(target.protocols().keySet().iterator().next(), models);
            } else if (!models.equals(scope.values().stream().flatMap(Set::stream)
                    .collect(java.util.stream.Collectors.toSet()))) return null;
            if (fingerprint.startsWith("v3:")) {
                if (!target.shared()) return null;
            } else {
                var only = fingerprint.startsWith("v2:") ? ApiProviderConfig.RESPONSES
                        : video ? ApiProviderConfig.VIDEO : ApiProviderConfig.MESSAGES;
                if (!scope.keySet().equals(Set.of(only))) return null;
                // Only one adopted route uses a legacy fingerprint. A text-only file
                // can omit Seedance, but cannot omit another current text route.
                if (version == target.definitionRevision() && (video ? target.shared() : target.textRoutes() != 1))
                    return null;
            }
            var reviewed = approval == null ? null : approval.review.routes();
            for (var entry : scope.entrySet()) {
                var route = target.protocols().get(entry.getKey());
                if (route == null || !route.modelMapping().keySet().containsAll(entry.getValue())) return null;
                if (reviewed != null) {
                    var permitted = reviewed.get(entry.getKey());
                    if (permitted == null || !permitted.modelMapping().keySet().containsAll(entry.getValue())) return null;
                }
            }
            return new Route(id, version, Map.copyOf(scope), approval, legacy,
                    video ? text(facts.get("llm.hostKey")) : null,
                    video ? text(facts.get("llm.providerId")) : null);
        } catch (Failure | IllegalArgumentException invalid) { return null; }
    }

    private static void addScope(Map<String,String> facts, Map<String,Set<String>> scope, String protocol, String field) {
        if (facts.containsKey(field))
            scope.put(protocol, Set.copyOf(MessagesProvider.advertisedModels(facts.get(field))));
    }

    /** The grant is signed off by the qualified built-in route, not by the upstream response. */
    public static TaskRpcStreamService.Guard videoRoute(String channel, String model, String host,
            Set<String> instances, java.util.function.Predicate<String> live, Selection creation,
            java.util.function.Consumer<String> delivered) {
        return new TaskRpcStreamService.Guard() {
            @Override public boolean accepts(TaskRpcStreamService.Grant grant) {
                return grant instanceof Route r && host.equals(r.videoHost) && r.videoInstance != null
                        && instances.contains(r.videoInstance) && channel.equals(r.value) && r.supports(ApiProviderConfig.VIDEO,model)
                        && live.test(r.videoInstance) && (creation == null || creation.accepts(r));
            }
            @Override public void delivered(TaskRpcStreamService.Grant grant) {
                delivered.accept(((Route) grant).videoInstance);
            }
        };
    }

    public final class Selection implements TaskRpcStreamService.Guard {
        private final String owner, model;
        public final PersonalKey key;
        public final String maker, channel, channelName, protocol;
        public final boolean shared;
        private volatile Route actual;
        private KeySpend held;
        private final boolean bearer;
        private final ModelGroups.Group reviewedGroup;
        private final long reviewedDirectory;

        public Selection(String owner, Scope scope, String model) {
            this(owner,scope,model,true,ApiProviderConfig.MESSAGES);
        }

        public Selection(String owner, Scope scope, String model, boolean bearer, String protocol) {
            this(owner, scope, model, bearer, protocol, null);
        }

        public Selection(String owner, Scope scope, String model, boolean bearer, String protocol, String expectedAuthorization) {
            this.bearer = bearer;
            reviewedGroup = expectedAuthorization == null ? null : scope.group();
            reviewedDirectory = scope.directory().revision();
            if (expectedAuthorization != null && (reviewedGroup == null ||
                    !authorization(reviewedGroup, scope.directory()).equals(expectedAuthorization)))
                throw new Failure(403, "authorization_changed");
            this.protocol = protocol;
            this.owner = owner;
            this.model = model;
            key = scope.key;
            maker = scope.maker(model);
            channel = scope.channel(model);
            if (channel == null) throw new Failure(403, "channel_denied");
            // Capture the already-authorized label alongside the ID. Later edits do not relabel past calls.
            var target = scope.directory().apiProviders().get(channel);
            if (!target.supports(protocol,model)) throw new Failure(403, "protocol_mismatch");
            shared = target.shared();
            channelName = target.displayName();
        }

        private ModelGroups.Group authorized(Snapshot index) {
            var credential = index.state.keys.get(key.keyId);
            if (credential == null || !owner.equals(credential.owner) || !credential.key.enabled || expired(credential.key)
                    || bearer && credential.key.secretRevision != key.secretRevision) return null;
            var fresh = new Scope(credential.key,
                    index.state.policy.forUser(owner), definitions.catalog());
            // A tool round may outlive its reviewed group, even if the new group uses the same channel.
            if (reviewedGroup != null && (fresh.group == null ||
                    !reviewedGroup.groupIdentity().equals(fresh.group.groupIdentity()) ||
                    reviewedGroup.revision() != fresh.group.revision() ||
                    reviewedDirectory != fresh.directory().revision())) return null;
            return channel.equals(fresh.channel(model))
                    && fresh.directory().apiProviders().get(channel).supports(protocol,model) ? fresh.group : null;
        }

        /** A slow client may still be uploading the body at revocation time. */
        public Terms requireActive() {
            return requireActive(snapshot());
        }

        private Terms requireActive(Snapshot index) {
            var group = authorized(index);
            if (group == null) throw new Failure(403, "channel_denied");
            return new Terms(group.groupIdentity(), group.id(), group.name(), group.channels().get(channel).units(),group.chargeCredits(),group.userConcurrency());
        }

        // A single request holds its original meter, even after rotation, reconfiguration or removal.
        public void admit(Terms expected, boolean paid, Runnable reserve) {
            admit(expected,paid,reserve,BigDecimal.ZERO);
        }
        public void admitVideo(Terms expected,BigDecimal units) {
            admit(expected,units.signum()>0,()->{},units);
        }
        private void admit(Terms expected,boolean paid,Runnable reserve,BigDecimal units) {
            var meter = snapshot().meters.get(key.keyId);
            if (meter == null) throw new Failure(403, "key_required");
            synchronized (meter) {
                var current = snapshot();
                var latest = owned(current.state,owner,key.keyId);
                if (bearer && latest.secretRevision != key.secretRevision) throw new Failure(401,"key_invalid");
                requireUsable(latest);
                if (current.meters.get(key.keyId)!=meter || !expected.equals(requireActive(current)))
                    throw new Failure(403,"channel_changed");
                if (held != null) throw new IllegalStateException("Duplicate Key admission");
                meter.acquire(latest,paid,reserve);
                if (units.signum()>0) meter.hold(units);
                held = meter;
            }
        }
        public void debit(long finished, BigDecimal amount) {
            if (held == null) throw new IllegalStateException("Missing Key admission");
            held.debit(finished, amount);
        }
        public void release() {
            var meter = held;
            if (meter != null) {
                held = null;
                meter.release();
            }
        }

        @Override public boolean accepts(TaskRpcStreamService.Grant grant) {
            if (!(grant instanceof Route r) || !channel.equals(r.value) || !r.supports(protocol,model)) return false;
            var index = current;
            try {
                if (index == null || authorized(index) == null
                        || r.legacy && definitions.routing().apiProviders().get(channel).shared()) return false;
            } catch (Failure unavailable) { return false; }
            var a = r.approval;
            // Object identity fences a removed approval even if an identical tuple is re-added later.
            return a == null || index.providers.get(List.of(a.providerUserId, a.hostKey, a.apiProvider)) == a;
        }

        @Override public void delivered(TaskRpcStreamService.Grant grant) { actual = (Route) grant; }
        public String actualChannel() { return actual == null ? null : actual.value; }
        public Long appliedRevision() { return actual == null ? null : actual.version; }
    }
}
