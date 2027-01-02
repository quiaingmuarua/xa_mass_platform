package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.google.gson.Gson;
import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkerHost;
import com.xa.mass.shortsse.ChatResources;
import com.xa.mass.shortsse.InstanceCooldownController;
import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.Dns;

/** Single local configuration writer. Execution never calls back into the management plane. */
public final class ManagedBuiltInChatHost implements BuiltInWorkerHost, AutoCloseable {
    public enum UpstreamAccess {
        PUBLIC_ONLY, PRIVATE, PRIVATE_HTTP;
        String setting() { return name().toLowerCase(Locale.ROOT).replace('_', '-'); }
    }
    private final ManagedOrigin origin;
    private final Map<String, String> blocked = new ConcurrentHashMap<>();
    private final ChatResources resources;
    private final String host;
    private final AtomicBoolean discovering = new AtomicBoolean();
    private final AtomicBoolean writing = new AtomicBoolean();
    private final Set<String> verifying = ConcurrentHashMap.newKeySet();
    private final com.xa.mass.server.assembly.controlplane.RuntimeDatabase database;
    private final InstanceRows store;
    private final boolean readOnly;
    private volatile Routes routes;
    private volatile Snapshot saved;
    private volatile boolean available;

    public record Channel(String endpoint, String authentication, Map<String, String> modelMapping,
                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                          String definitionId,
                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                          Long definitionRevision,
                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                          String addressMode) {
        @Override public String toString() { return "Channel[redacted]"; }
    }
    public record Instance(String apiProvider, String usageType, List<String> models, int maxParallel,
                           boolean credentialConfigured, boolean enabled, int installedWorkers,
                           int activeExecutions, String state, boolean verifying, QuotaSettings quota,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           String restriction,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           VideoStatus video) {}
    public record VideoStatus(boolean stopped, int queued, int running, int uncertain, Long checkedAt,
                              int largestBatch, long ignoredResults) {
        // Disabling credentials also stops lookups. Preserve the last known states in the task ledger.
        VideoStatus visible(boolean enabled) {
            return enabled || queued + running == 0 ? this :
                    new VideoStatus(stopped, 0, 0, uncertain + queued + running, checkedAt, largestBatch, ignoredResults);
        }
    }

    private volatile java.util.function.BiFunction<String,Boolean,VideoStatus> videoStatus =
            (id, stopped) -> new VideoStatus(stopped, 0, 0, 0, null, 0, 0);
    public void observeVideo(java.util.function.BiFunction<String,Boolean,VideoStatus> observation) {
        videoStatus = Objects.requireNonNull(observation);
    }

    public String hostKey() { return host; }

    /** Only local, enabled, trusted instances can be selected. Rechecked again at private delivery. */
    public boolean videoEnabled(String id, String definition, String model, boolean create) {
        var current = saved;
        if (!available || !strict || current == null || !database.admitting()) return false;
        var instance = current.providers.get(id);
        if (instance == null || !current.enabled(id) ||
                create && Boolean.TRUE.equals(current.specs.get(id).get("stopVideo"))) return false;
        var provider = instance.upstream();
        return provider.channel.video() && definition.equals(provider.channel.definitionId)
                && provider.models().contains(model) && consumption.trusted(provider);
    }

    /** Only the reviewed Ark origin documents queue cancellation. Compatible relays may delete terminal tasks only. */
    public boolean cancelsQueuedVideo(String id) {
        var instance = saved.providers.get(id);
        return instance != null && instance.upstream().channel.video() && !instance.upstream().channel.singleVideoLookup()
                && "ark.cn-beijing.volces.com".equalsIgnoreCase(instance.upstream().channel.endpoint.getHost());
    }

    public Set<String> videoInstances(String definition, String model) {
        checkStore();
        var active = new TreeSet<String>();
        for (var id : saved.providers.keySet()) if (videoEnabled(id, definition, model, true)) active.add(id);
        return Set.copyOf(active);
    }

    private void checkVideoDrained(String id) {
        var channel = saved.providers.get(id).upstream().channel;
        if (!channel.video()) return;
        try {
            // A create intent precedes dispatch. An unresolved intent without a confirmed account fences
            // retirement for its channel. The instance is already disabled and drained before this check.
            boolean busy = database.inTransaction(c -> {
                try (var q = c.prepareStatement("""
                    SELECT 1 FROM llm.video_tasks WHERE channel=? AND
                    state IN ('submitting','uncertain','queued','running') AND
                    (host IS NULL OR (host=? AND instance=?)) LIMIT 1
                    """)) {
                    q.setString(1, channel.definitionId);
                    q.setString(2, host);
                    q.setString(3, id);
                    try (var r = q.executeQuery()) { return r.next(); }
                }
            });
            if (busy) throw new Failure(409, "video_unfinished");
        } catch (java.sql.SQLException error) {
            throw new Failure(503, "storage_unavailable");
        }
    }
    public record View(String hostKey, long revision, boolean available, String capturedAt,
                       Map<String, Channel> apiProviders, Map<String, Instance> providers,
                       boolean officialEnabled, Map<String, String> quotaPresets,
                       List<com.xa.mass.shortsse.SupplyPolicy.Threshold> thresholds, String upstreamAccess,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                       boolean requireQualifiedChannels,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                       Set<String> retiredIds) {}
    public record Verification(boolean passed, String result, int status, String model,
                               String upstreamRequestModel, String upstreamModel, long durationMillis) {}

    public static final class Failure extends RuntimeException {
        public final int status;
        public final String reason;
        public Failure(int status, String reason) {
            super("errorCode=" + reason + " operation=llm.supply");
            this.status = status;
            this.reason = reason;
        }
    }

    record Snapshot(long revision, Map<String, ApiProviderConfig> channels,
                            Map<String, Map<String, Object>> specs, Map<String, ProviderConfig> providers, Set<String> retired,
                            String capturedAt) {
        @Override public String toString() { return "Supply[revision=" + revision + "]"; }
        boolean enabled(String id) { return Boolean.TRUE.equals(specs.get(id).get("enabled")); }
    }

    private final Consumption consumption;
    private final boolean strict;
    private final OfficialQuotas quotas;

    public ManagedBuiltInChatHost(ChatResources resources, String host,
            com.xa.mass.server.assembly.controlplane.RuntimeDatabase database, Path keyFile, String deployment,
            Consumption consumption, OfficialQuotas quotas, UpstreamAccess access) throws IOException, java.sql.SQLException {
        this(resources,host,database,keyFile,deployment,consumption,quotas,
                new ManagedOrigin(Objects.requireNonNullElse(access,UpstreamAccess.PUBLIC_ONLY),Dns.SYSTEM));
    }

    ManagedBuiltInChatHost(ChatResources resources,String host,
            com.xa.mass.server.assembly.controlplane.RuntimeDatabase database, Path keyFile, String deployment,
            Consumption consumption, OfficialQuotas quotas, ManagedOrigin origin) throws IOException, java.sql.SQLException {
        this.origin = origin;
        this.quotas = quotas;
        this.consumption = Objects.requireNonNull(consumption);
        strict = true;
        if (host == null || host.length() > 128 || host.contains("/") || host.isBlank()
                || host.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Expected managed-supply host-key");
        this.resources = resources;
        this.host = host;
        this.database = database;
        store = new InstanceRows(host,deployment,keyFile);
        var loaded = database.inTransaction(store::load);
        saved = snapshot(loaded.revision(),loaded.channels(),loaded.specs(),Set.copyOf(loaded.retired()));
        readOnly = loaded.readOnly();
        available = true;
    }

    private static void warn(String operation) {
        System.getLogger(ManagedBuiltInChatHost.class.getName()).log(System.Logger.Level.WARNING,
                "Managed supply unavailable during " + operation + ". Check protected storage and registration.");
    }

    static Map<String, Channel> channels(Map<String, ApiProviderConfig> channels) {
        var result = new TreeMap<String, Channel>();
        channels.forEach((id, c) -> result.put(id, new Channel(c.endpoint.toASCIIString(), c.authentication,
                c.modelMapping, c.definitionId, c.definitionRevision, c.hostAddress ? "host" : null)));
        return result;
    }

    private Snapshot snapshot(long version, Map<String, ApiProviderConfig> channels, Map<String, Map<String, Object>> specs) {
        return snapshot(version, channels, specs, saved.retired);
    }

    private Snapshot snapshot(long version, Map<String, ApiProviderConfig> channels,
                              Map<String, Map<String, Object>> specs, Set<String> retired) {
        if (!Collections.disjoint(retired, specs.keySet())) throw new Failure(409, "retired");
        channels.values().forEach(c -> ManagedOrigin.validate(c.endpoint, c.hostAddress));
        var providers = new LinkedHashMap<String, ProviderConfig>();
        int total = 0;
        for (var e : specs.entrySet()) {
            var p = e.getValue();
            fields(p, "apiProvider", "models", "maxParallel", "apiKey", "usageType", "enabled", "quota", "quotaBinding", "stopVideo");
            if (!p.containsKey("apiProvider") || !(p.get("enabled") instanceof Boolean)) throw invalid("instance");
            var prior = saved == null ? null : saved.providers.get(e.getKey());
            var config = prior != null && saved.specs.get(e.getKey()).equals(p)
                    && prior.upstream().channel == channels.get(p.get("apiProvider"))
                    ? prior : configured(host, e.getKey(), p, channels, total,
                            p.containsKey("apiKey") ? text(p.get("apiKey")) : null);
            if (total + config.count() > MAX_REPLICAS) throw invalid("maxParallel");
            if (config.quota().magpie() && MagpieAllowance.provider(config.upstream()) == null)
                throw invalid("quota.modelMapping");
            if (config.quota().magpie() && config.quota().mode().equals("protect")) {
                if (!text(p.get("quotaBinding")).matches("[0-9a-f]{64}")) throw invalid("quotaBinding");
            } else if (p.containsKey("quotaBinding")) throw invalid("quotaBinding");
            quotas.validate(host, e.getKey(), config.quota());
            total += config.count();
            providers.put(e.getKey(), config);
        }
        return new Snapshot(version, Map.copyOf(channels), Map.copyOf(specs), Map.copyOf(providers), retired,
                Instant.now().toString());
    }

    @Override public boolean supports(String group, String event) {
        return resources.workerGroupId().equals(group) && resources.eventCode().equals(event);
    }

    @Override public Set<String> priorDeclarations() {
        var names = new HashSet<String>();
        if (available) {
            saved.providers.keySet().forEach(id -> names.add(name(id)));
            saved.retired.forEach(id -> names.add(name(id)));
        }
        return names;
    }

    @Override public void started(Routes adapter) {
        routes = adapter;
        if (available) for (var id : saved.providers.keySet()) {
            if (saved.enabled(id)) try { install(id); }
            catch (Failure failure) { blocked.put(id, failure.reason); warn("restore"); }
            catch (RuntimeException unavailable) { warn("restore"); }
        }
        publishQuotas();
    }

    private void publishQuotas() {
        if (available && routes != null) {
            var current = saved;
            quotas.install(host, current.providers, id -> current.enabled(id) && observe(id).accepting() > 0,
                    id -> (String) current.specs.get(id).get("quotaBinding"));
        } else quotas.install(host, Map.of(), id -> false);
    }

    private String name(String id) { return "xa-llm/" + host + "/" + id; }

    private void requireTrusted(ProviderConfig provider) {
        if (strict && !consumption.trusted(provider.upstream())) throw new Failure(409, "channel_unqualified");
    }

    private void install(String id) {
        requireTrusted(saved.providers.get(id));
        var channel = saved.providers.get(id).upstream().channel;
        var http = origin.client(channel.endpoint, channel.hostAddress);
        var workers = BuiltInChatHost.workers(resources.workerGroupId(), host, id, saved.providers.get(id), http, consumption);
        try {
            routes.install(workers, () -> MessagesProvider.close(http));
            blocked.remove(id);
        } catch (RuntimeException failed) {
            MessagesProvider.close(http);
            throw new Failure(503, "install_failed");
        }
    }

    private Observation observe(String id) {
        return routes == null ? Observation.ABSENT : routes.observe(name(id));
    }

    private void failClosed() {
        available = false;
        publishQuotas();
        if (routes != null && saved != null) for (String id : saved.providers.keySet()) {
            try { routes.withdraw(name(id), false); }
            catch (RuntimeException unavailable) { warn("withdraw"); }
        }
        warn("storage");
    }

    private void checkStore() {
        if (!available || !database.admitting()) throw new Failure(503, "storage_unavailable");
    }

    public View view() {
        if (!available) return new View(host, 0, false, "", Map.of(), Map.of(), false, Map.of(), List.of(), origin.access().setting(), strict, Set.of());
        var current = saved;
        var instances = new TreeMap<String, Instance>();
        current.providers.forEach((id, p) -> {
            var running = observe(id);
            boolean enabled = current.enabled(id);
            String state = InstanceChange.state(enabled, running.accepting(), p.count(), running.draining(), writing.get());
            var instance = p.upstream().declaration(p.count());
            var c = p.upstream().channel;
            String restriction = strict && !consumption.trusted(p.upstream()) ? "channel_unqualified"
                    : origin.restriction(c.endpoint, c.hostAddress);
            if (restriction == null && enabled && running.accepting() == 0) restriction = blocked.get(id);
            instances.put(id, new Instance(instance.apiProvider(), instance.usageType(), instance.models(), p.count(),
                    instance.credentialConfigured(), enabled, running.accepting(), running.active(), state,
                    verifying.contains(id), p.quota(), restriction, c.video()
                    ? videoStatus.apply(id, Boolean.TRUE.equals(current.specs.get(id).get("stopVideo"))).visible(enabled) : null));
        });
        var presets = new TreeMap<>(QuotaSettings.TARGETS);
        for (var channel : current.channels.values()) {
            if (quotas.magpieAllowed(channel)) presets.put(ManagedOrigin.origin(channel.endpoint) + "/v1/messages", "magpie");
        }
        return new View(host, current.revision, true, current.capturedAt, channels(current.channels), instances,
                quotas.officialEnabled(), presets, quotas.thresholds(), origin.access().setting(), strict, current.retired);
    }

    public Optional<SupplySummary> effective() {
        if (!available) return Optional.empty();
        var current = saved;
        var providers = new LinkedHashMap<String, SupplySummary.SupplyInstance>();
        current.providers.forEach((id, p) -> {
            if (current.enabled(id) && observe(id).accepting() == p.count())
                providers.put(id, p.upstream().declaration(p.count()));
        });
        return providers.isEmpty() ? Optional.empty() :
                Optional.of(SupplySummary.capture(host, "built-in", current.channels, providers));
    }

    public MagpieCatalog discoverMagpie(Map<String, Object> input) {
        if (!available) throw new Failure(503, "storage_unavailable");
        if (!discovering.compareAndSet(false, true)) throw new Failure(409, "discovery_busy");
        try {
            return MagpieCatalog.discover(input, origin);
        } finally {
            discovering.set(false);
        }
    }

    public enum Operation { REFERENCE, LINK, ADOPT, CHANNEL, REMOVE_CHANNEL, CREATE, CONFIGURE, ENABLE, DISABLE, VERIFY, RETIRE }

    public static Map<String, Object> parse(String json) { return object(json); }

    // A conflicting management request never waits for a disk operation or another Host installation.
    public Object apply(Operation op, String id, Map<String, Object> input) {
        return apply(op, id, input, null);
    }

    public Object apply(Operation op, String id, Map<String, Object> input, SupplyDefinitions definitions) {
        if (!writing.compareAndSet(false, true)) throw new Failure(409, "management_busy");
        String model;
        ProviderConfig verifyingProvider;
        try {
            checkStore();
            if (readOnly) throw new Failure(409,"immutable_instance");
            if (routes == null) throw new Failure(503, "host_unavailable");
            if (!(input.get("revision") instanceof Long revision)) throw invalid("revision");
            if (revision != saved.revision) throw new Failure(409, "revision_conflict");
            if (op == Operation.CHANNEL || op == Operation.CREATE || op == Operation.REFERENCE) id = text(input.get("id"));
            if (!ApiProviderConfig.validId(id)) throw invalid("id");
            if (strict && (op == Operation.ADOPT || op == Operation.CHANNEL))
                throw new Failure(409, "immutable_instance");
            if (op == Operation.REFERENCE || op == Operation.LINK || op == Operation.ADOPT) {
                if (definitions == null) throw new Failure(404, "definitions_disabled");
                reference(op, id, input, definitions);
                return view();
            }
            if (op == Operation.REMOVE_CHANNEL) {
                fields(input, "revision", "confirmation");
                if (!id.equals(input.get("confirmation"))) throw invalid("confirmation");
                var channels = new LinkedHashMap<>(saved.channels);
                if (channels.remove(id) == null) throw new Failure(404, "unknown_channel");
                for (var instance : saved.specs.values())
                    if (id.equals(instance.get("apiProvider"))) throw new Failure(409, "channel_not_empty");
                save(snapshot(revision + 1, channels, saved.specs), null);
                return view();
            }
            if (op == Operation.CHANNEL) {
                fields(input, "revision", "id", "endpoint", "authentication", "modelMapping");
                if (saved.channels.containsKey(id)) throw new Failure(409, "duplicate");
                var raw = new LinkedHashMap<>(input);
                raw.remove("revision");
                raw.remove("id");
                var channel = ApiProviderConfig.read(Map.of("apiProviders", Map.of(id, raw))).get(id);
                origin.check(channel.endpoint, false);
                var channels = new LinkedHashMap<>(saved.channels);
                channels.put(id, channel);
                save(snapshot(revision + 1, channels, saved.specs), null);
                return view();
            }
            var prior = saved.specs.get(id);
            if (op == Operation.CREATE && prior != null) throw new Failure(409, "duplicate");
            if (op != Operation.CREATE && prior == null) throw new Failure(404, "unknown_instance");
            var route = observe(id);
            if (route.draining() && op != Operation.DISABLE || verifying.contains(id)) throw new Failure(409, "busy");
            if (op == Operation.RETIRE) {
                if (!strict) throw new Failure(404, "strict_disabled");
                fields(input, "revision", "confirmation");
                if (!id.equals(input.get("confirmation"))) throw invalid("confirmation");
                if (saved.enabled(id) || route.active() != 0 || route.accepting() != 0) throw new Failure(409, "busy");
                checkVideoDrained(id);
                var retired = new TreeSet<>(saved.retired);
                retired.add(id);
                var specs = new LinkedHashMap<>(saved.specs);
                specs.remove(id);
                save(snapshot(revision + 1, saved.channels, specs, Set.copyOf(retired)), null);
                blocked.remove(id);
                publishQuotas();
                return view();
            }
            if (op == Operation.CONFIGURE && saved.providers.get(id).upstream().channel.video()) {
                // A replacement credential may address a different upstream account. Never rebind old IDs.
                if (input.containsKey("apiKey")) throw new Failure(409, "video_account_immutable");
                if (input.containsKey("stopVideo")) {
                    fields(input, "revision", "stopVideo");
                    if (!(input.get("stopVideo") instanceof Boolean stopped)) throw invalid("stopVideo");
                    var spec = new LinkedHashMap<>(prior);
                    if (stopped) spec.put("stopVideo", true);
                    else spec.remove("stopVideo");
                    var specs = new LinkedHashMap<>(saved.specs);
                    specs.put(id, Map.copyOf(spec));
                    save(snapshot(revision + 1, saved.channels, specs), null);
                    return view();
                }
            }
            if (strict && op == Operation.CONFIGURE) {
                var keys = input.keySet();
                if (!keys.equals(Set.of("revision", "maxParallel")) && !keys.equals(Set.of("revision", "apiKey"))
                        && !keys.equals(Set.of("revision", "quota")) && !keys.equals(Set.of("revision", "quota", "confirmation")))
                    throw new Failure(409, "immutable_instance");
            }
            if (op == Operation.ENABLE || op == Operation.VERIFY) requireTrusted(saved.providers.get(id));
            if (op != Operation.VERIFY) {
                try { change(op, id, input, prior, route); }
                finally { publishQuotas(); }
                return view();
            }
            fields(input, "revision", "model");
            model = text(input.get("model"));
            verifyingProvider = saved.providers.get(id);
            if (saved.enabled(id) || !verifyingProvider.upstream().models().contains(model))
                throw new Failure(409, "not_verifiable");
            verifying.add(id);
        } finally { writing.set(false); }
        var target = verifyingProvider.upstream().channel;
        try { return verify(verifyingProvider, model, origin.client(target.endpoint, target.hostAddress)); }
        finally { verifying.remove(id); }
    }

    // Under the existing Host writer. Replacement changes only the selected channel and its model subsets.
    private void reference(Operation op, String id, Map<String, Object> input, SupplyDefinitions definitions) {
        var previous = saved.channels.get(id);
        var specs = new LinkedHashMap<>(saved.specs);
        switch (op) {
            case REFERENCE -> {
                fields(input, "id", "revision", "definitionId", "definitionRevision", "endpoint");
                if (previous != null) throw new Failure(409, "duplicate");
            }
            case LINK -> fields(input, "revision", "definitionId", "definitionRevision");
            case ADOPT -> fields(input, "revision", "definitionId", "definitionRevision",
                    "currentDefinitionRevision", "modelsByProvider");
            default -> throw invalid("operation");
        }
        if (op != Operation.REFERENCE && previous == null) throw new Failure(404, "unknown_channel");
        var target = definitions.reference(id, input, previous);
        if (op == Operation.REFERENCE) origin.check(target.endpoint, target.hostAddress);
        else {
            if (!previous.endpoint.toASCIIString().equals(target.endpoint.toASCIIString())
                    || !previous.authentication.equals(target.authentication)) throw new Failure(409, "fixed_target");
            if (op == Operation.LINK) {
                if (consumption != null) for (var entry : specs.entrySet()) {
                    if (!id.equals(entry.getValue().get("apiProvider"))) continue;
                    var route = observe(entry.getKey());
                    if (saved.enabled(entry.getKey()) || route.draining() || verifying.contains(entry.getKey()))
                        throw new Failure(409, "busy");
                }
                if (previous.definitionId != null || !previous.modelMapping.equals(target.modelMapping))
                    throw new Failure(409, "incompatible_channel");
            } else {
                if (!target.definitionId.equals(previous.definitionId)
                        || !previous.definitionRevision.equals(input.get("currentDefinitionRevision"))
                        || previous.definitionRevision >= target.definitionRevision)
                    throw new Failure(409, "revision_conflict");
                for (var entry : specs.entrySet()) {
                    if (!id.equals(entry.getValue().get("apiProvider"))) continue;
                    var provider = entry.getKey();
                    var route = observe(provider);
                    if (saved.enabled(provider) || route.accepting() != 0 || route.active() != 0
                            || route.draining() || verifying.contains(provider)) throw new Failure(409, "busy");
                }
                if (!(input.getOrDefault("modelsByProvider", Map.of()) instanceof Map<?, ?> changes))
                    throw invalid("modelsByProvider");
                changes.forEach((key, value) -> {
                    String provider = text(key);
                    var before = saved.specs.get(provider);
                    if (before == null || !id.equals(before.get("apiProvider"))) throw invalid("provider");
                    var updated = new LinkedHashMap<>(before);
                    updated.put("models", models(value));
                    specs.put(provider, Map.copyOf(updated));
                });
            }
        }
        if (op == Operation.ADOPT) specs.replaceAll((provider, spec) -> {
            if (!id.equals(spec.get("apiProvider")) || !saved.providers.get(provider).quota().magpie()) return spec;
            var copy = new LinkedHashMap<>(spec);
            copy.remove("quotaBinding");
            copy.put("quota", Map.of("mode", "observe", "source", "magpie"));
            if (models(spec.get("models")).stream().anyMatch(model -> {
                String mapped = target.modelMapping.get(model);
                return mapped == null || !mapped.split("/", 2)[0].equals(MagpieAllowance.provider(saved.providers.get(provider).upstream()));
            })) copy.remove("quota");
            return Map.copyOf(copy);
        });
        var channels = new LinkedHashMap<>(saved.channels);
        channels.put(id, target);
        save(snapshot(saved.revision + 1, channels, specs), null);
    }

    private void change(Operation op, String id, Map<String, Object> input, Map<String, Object> prior, Observation route) {
        var p = new LinkedHashMap<String, Object>();
        switch (op) {
            case CREATE, CONFIGURE -> {
                if (op == Operation.CREATE) {
                    fields(input, "revision", "id", "models", "usageType", "apiProvider", "apiKey", "maxParallel", "quota");
                    p.put("enabled", false);
                    p.putAll(input);
                } else {
                    fields(input, "revision", "models", "usageType", "apiKey", "maxParallel", "quota", "confirmation");
                    p.putAll(InstanceChange.apply(prior, op.name(), input));
                    for (String key : List.of("usageType", "apiKey", "quota"))
                        if (input.containsKey(key)) p.put(key, input.get(key));
                }
                p.remove("revision");
                p.remove("id");
                p.remove("confirmation");
                if (input.containsKey("quota")) {
                    p.remove("quotaBinding");
                    var channel = saved.channels.get(text(p.get("apiProvider")));
                    if (channel == null) throw invalid("apiProvider");
                    var settings = QuotaSettings.read(p, channel);
                    if (settings.magpie() && settings.mode().equals("protect")) {
                        if (!input.keySet().equals(Set.of("revision", "quota", "confirmation")))
                            throw invalid("quota.confirmation");
                        var reader = quotas.readers().get(new InstanceCooldownController.Instance(host, id, true));
                        if (reader == null || !reader.settings().magpie()) throw new Failure(409, "magpie_confirmation");
                        p.put("quotaBinding", reader.confirm(settings.accountWindows(), input.get("confirmation")));
                    } else if (input.containsKey("confirmation")) throw invalid("confirmation");
                } else if (input.containsKey("confirmation")) throw invalid("confirmation");
                else if (prior != null && saved.providers.get(id).quota().magpie()
                        && (input.containsKey("apiKey") || !models(p.get("models")).equals(models(prior.get("models"))))) {
                    p.remove("quotaBinding");
                    p.put("quota", Map.of("mode", "observe", "source", "magpie"));
                }
                if ("".equals(p.get("usageType"))) p.remove("usageType");
                if (p.containsValue(null)) throw invalid("instance");
            }
            case ENABLE, DISABLE -> {
                fields(input, "revision");
                if (saved.enabled(id) == (op == Operation.ENABLE)) {
                    if (op == Operation.ENABLE && route.accepting() == 0) install(id);
                    return;
                }
                p.putAll(InstanceChange.apply(prior, op.name(), input));
            }
            default -> throw invalid("action");
        }
        var specs = new LinkedHashMap<>(saved.specs);
        specs.put(id, Map.copyOf(p));
        var next = snapshot(saved.revision + 1, saved.channels, specs);
        var config = next.providers.get(id);
        if (op != Operation.DISABLE) requireTrusted(config);
        if (op != Operation.DISABLE) {
            var channel = config.upstream().channel;
            origin.check(channel.endpoint, channel.hostAddress);
        }
        if (input.containsKey("quota") && !quotas.enabled(config) && !config.quota().mode().equals("off"))
            throw new Failure(409, config.quota().magpie() ? "magpie_disabled" : "official_disabled");
        if (op == Operation.CONFIGURE && input.containsKey("quota")
                && Set.of("revision", "quota", "confirmation").containsAll(input.keySet())) {
            save(next, null);
            return;
        }
        boolean live = route.accepting() > 0;
        if (live && !routes.withdraw(name(id), op != Operation.DISABLE)) throw new Failure(409, "busy");
        save(next, live ? id : null);
        if (next.enabled(id)) install(id);
    }

    private void save(Snapshot next, String restore) {
        try {
            database.inTransaction(connection -> {
                store.save(connection,saved,next);
                return null;
            });
            // Invalidate the old reader before publishing a changed credential or mode.
            quotas.retireChanged(host, next.providers);
            saved = next;
        } catch (Exception error) {
            checkStore();
            if (restore != null && !observe(restore).draining()) install(restore);
            throw new Failure(503, "save_failed");
        }
    }

    static Verification verify(ProviderConfig p, String model, okhttp3.OkHttpClient client) {
        long start = System.nanoTime();
        String upstream = null, reported = null, result = "invalid_response";
        int status = 0;
        try {
            String body = new Gson().toJson(Map.of("model", model, "messages",
                    List.of(Map.of("role", "user", "content", "Reply OK")), "max_tokens", 8));
            boolean video = p.upstream().channel.video();
            boolean responses = ApiProviderConfig.RESPONSES.equals(p.upstream().channel.protocol());
            var request = video ? SeedanceHandler.probe(p.upstream(), model)
                    : responses ? p.upstream().request(Map.of("protocol", ApiProviderConfig.RESPONSES,
                            "responsesBody", new Gson().toJson(Map.of("model", model, "input", "Reply OK",
                                    "stream", true, "store", false, "max_output_tokens", 128))), "")
                    : p.upstream().request(Map.of("messagesBody", body, "headers",
                    Map.of("anthropic-version", "2023-06-01")), "");
            upstream = request.tag(String.class);
            var call = (video ? ManagedOrigin.singleGet(client, 15) : client).newCall(request);
            call.timeout().timeout(15, TimeUnit.SECONDS);
            try (var response = call.execute()) {
                status = response.code();
                if (status == 200) {
                    var source = response.body().source();
                    if (responses && !source.request(65537)
                            && "text/event-stream".equalsIgnoreCase(response.header("content-type", "").split(";")[0].trim())) {
                        String value = com.xa.mass.shortsse.ResponsesEvents.verifyProbe(response.body().string());
                        if (MessagesModelToken.validName(value) && !("Bearer " + value).equals(request.header("Authorization"))) {
                            reported = value;
                            result = "verified";
                        }
                    } else if (!responses && !source.request(65537)) {
                        var message = object(response.body().string());
                        if (video) {
                            if (response.header("content-type", "").split(";")[0].trim().equalsIgnoreCase("application/json")) {
                                if (p.upstream().channel.singleVideoLookup()) {
                                    if (message.get("data") instanceof List<?> rows) {
                                        String expected = upstream;
                                        result = rows.stream().anyMatch(row -> row instanceof Map<?,?> item
                                                && expected.equals(item.get("id"))) ? "verified" : "not_found";
                                    }
                                } else if (message.get("items") instanceof List<?> && message.get("total") instanceof Number)
                                    result = "verified";
                            }
                        } else if ("message".equals(message.get("type")) && message.get("content") instanceof List<?>
                                && message.get("stop_reason") instanceof String stop && !stop.isBlank()
                                && response.header("content-type", "").split(";")[0].trim().equalsIgnoreCase("application/json")) {
                            result = "verified";
                            if (message.get("model") instanceof String value && MessagesModelToken.validName(value)
                                    && !value.equals(request.header("x-api-key"))
                                    && !("Bearer " + value).equals(request.header("Authorization")))
                                reported = value;
                        }
                    }
                } else result = switch (status) {
                    case 401, 403 -> "authentication";
                    case 404 -> "not_found";
                    case 429 -> "rate_limit";
                    default -> status >= 500 ? "upstream" : "rejected";
                };
            }
        } catch (UnknownHostException error) { result = ManagedOrigin.reason(error); }
        catch (javax.net.ssl.SSLException tls) { result = "tls"; }
        catch (java.io.InterruptedIOException timeout) { result = "timeout"; }
        catch (IOException error) { result = "network"; }
        catch (RuntimeException malformed) { result = "invalid_response"; }
        finally { MessagesProvider.close(client); }
        return new Verification(result.equals("verified"), result, status, model, upstream, reported,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    @Override public void close() {
        available = false;
        publishQuotas();
    }
}
