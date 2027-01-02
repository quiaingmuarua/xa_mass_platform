package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.xa.mass.shortsse.ChatResources;
import com.xa.mass.worker.javase.ApiProviderConfig.Route;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import com.xa.mass.kernel.assignment.WorkerQuery;

/** Deployment definitions. No Worker, installed route or secret belongs to this directory. */
public final class SupplyDefinitions implements AutoCloseable {
    public enum Kind { MAKER, MODEL, CHANNEL }
    public record Maker(String displayName) {}
    public record ActualModel(String displayName, String modelProvider, List<String> aliases, String kind,
                              @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) ModelProfile profile) {
        public ActualModel(String displayName, String modelProvider, List<String> aliases) {
            this(displayName, modelProvider, aliases, "chat", null);
        }
        public boolean video() { return "video".equals(kind); }
        boolean sameAccess(ActualModel other) {
            return other != null && Objects.equals(modelProvider, other.modelProvider) && kind.equals(other.kind)
                    && aliases.equals(other.aliases);
        }
        public ActualModel { aliases = List.copyOf(aliases); if (kind == null) kind = "chat";
            if (profile != null) profile.validateKind(kind.equals("video"));
        }
    }

    /** Published with the directory in one volatile write. Never serialized. */
    public record Catalog(Directory directory, Map<String, ChatResources.Model> names, List<ChatResources.Model> models) {
        static Catalog build(Directory d, Consumer<WorkerQuery> validateQuery) {
            validate(d);
            var names = new HashMap<String, ChatResources.Model>();
            var models = new ArrayList<ChatResources.Model>();
            new TreeMap<>(d.actualModels()).forEach((id, m) -> {
                var model = new ChatResources.Model(id, "worker.chat.model", Map.of("model", List.of(id)),
                        m.aliases(), m.modelProvider());
                if (names.putIfAbsent(id, model) != null) throw new Failure(409, "alias_conflict");
                for (var alias : m.aliases()) {
                    if (!MessagesModelToken.validName(alias)) throw invalid("alias");
                    if (names.putIfAbsent(alias, model) != null) throw new Failure(409, "alias_conflict");
                }
                model.validateQuery(validateQuery);
                models.add(model);
            });
            if (d.apiProviders().values().stream().anyMatch(ApiProvider::shared))
                models.getFirst().validateShared(validateQuery);
            if (!d.defaultModel().isEmpty() && (!d.actualModels().containsKey(d.defaultModel()) || d.actualModels().get(d.defaultModel()).video())) throw invalid("defaultModel");
            return new Catalog(d, Map.copyOf(names), List.copyOf(models));
        }
    }
    public record ApiProvider(String displayName, Map<String, Route> protocols, long definitionRevision) {
        public ApiProvider {
            ApiProviderConfig.checkProtocols(protocols);
            protocols = Map.copyOf(protocols);
        }
        public boolean hasVideo() { return protocols.containsKey(ApiProviderConfig.VIDEO); }
        int textRoutes() { return protocols.size() - (hasVideo() ? 1 : 0); }
        public boolean shared() { return protocols.size() > 1; }
        public boolean supports(String protocol, String model) {
            var route = protocols.get(protocol);
            return route != null && route.modelMapping().containsKey(model);
        }
        public Set<String> modelIds() {
            if (!shared()) return protocols.values().iterator().next().modelMapping().keySet();
            var union = new HashSet<String>();
            protocols.values().forEach(r -> union.addAll(r.modelMapping().keySet()));
            return Set.copyOf(union);
        }
        public Map<String,String> videoMapping() { return protocols.get(ApiProviderConfig.VIDEO).modelMapping(); }
        public boolean doubaoVideo() {
            return hasVideo() && protocols.get(ApiProviderConfig.VIDEO).endpoint().getRawPath().endsWith(ApiProviderConfig.DOUBAO_TASKS);
        }
        public boolean supportsVideoDraft(String model) {
            return doubaoVideo() && "doubao-seedance-2-5-260628".equals(videoMapping().get(model));
        }
        @Override public String toString() { return "ApiProvider[redacted]"; }
    }
    /** An ordered namespace per maker. Client labels never participate in supply qualification. */
    public record DesktopMapping(boolean enabled, Map<String, String> models) {
        public DesktopMapping {
            models = Collections.unmodifiableMap(new LinkedHashMap<>(models));
        }
    }

    public record Directory(int schemaVersion, long revision, Map<String, Maker> modelProviders,
                            Map<String, ActualModel> actualModels, Map<String, ApiProvider> apiProviders, boolean makersLocked,
                            Map<String, DesktopMapping> desktopMappings, String defaultModel, long profileRevision) {
        public Directory {
            modelProviders = Map.copyOf(modelProviders);
            actualModels = Map.copyOf(actualModels);
            apiProviders = Map.copyOf(apiProviders);
            desktopMappings = Map.copyOf(desktopMappings);
        }
        public String provider(ChatResources.Model model) {
            var registered = actualModels.get(model.modelId());
            return registered == null ? model.modelProvider() : registered.modelProvider();
        }
        @Override public String toString() { return "Directory[revision=" + revision + "]"; }
    }

    private final RuntimeDatabase database;
    private final ReentrantLock edits = new ReentrantLock();
    private Consumer<WorkerQuery> queryValidator = ignored -> {};
    private volatile Catalog saved = Catalog.build(new Directory(3, 0, Map.of(), Map.of(), Map.of(), false, Map.of(), "", 0), queryValidator);
    private volatile boolean healthy;

    <T> T withDefinitions(Supplier<T> action) {
        edits.lock();
        try {
            return action.get();
        } finally {
            edits.unlock();
        }
    }

    public SupplyDefinitions(RuntimeDatabase database) throws java.sql.SQLException {
        this.database = database;
        saved = Catalog.build(database.inTransaction(DefinitionRows::load), queryValidator);
        healthy = true;
    }

    private static String label(Object raw) {
        var value = text(raw);
        if (value.length() > 128) throw invalid("displayName");
        return value;
    }

    private static void validate(Directory directory) {
        if (directory.schemaVersion != 3 || directory.revision < 0) throw invalid("document");
        directory.desktopMappings.forEach((maker, mapping) -> {
            if (!directory.modelProviders.containsKey(maker) || mapping.models.isEmpty() || mapping.models.size() > 100)
                throw invalid("desktopMappings");
            mapping.models.forEach((alias, id) -> {
                var model = directory.actualModels.get(id);
                if (!MessagesModelToken.validName(alias) || model == null || model.video() || !maker.equals(model.modelProvider))
                    throw invalid("desktopModel");
            });
        });
        directory.modelProviders.forEach((id, maker) -> {
            if (!ApiProviderConfig.validId(id)) throw invalid("modelProvider");
            label(maker.displayName);
        });
        directory.actualModels.forEach((id, model) -> {
            if (!MessagesModelToken.validName(id) ||
                    model.modelProvider == null || !directory.modelProviders.containsKey(model.modelProvider))
                throw invalid("actualModel");
            if (model.displayName != null) label(model.displayName);
            if (!Set.of("chat","video").contains(model.kind)) throw invalid("kind");
        });
        directory.apiProviders.forEach((id, channel) -> validateChannel(directory, id, channel));
    }

    private static void validateChannel(Directory d, String id, ApiProvider channel) {
        if (!ApiProviderConfig.validId(id) || channel.definitionRevision < 1) throw invalid("apiProvider");
        label(channel.displayName);
        channel.protocols.forEach((protocol, route) -> {
            if (route.modelMapping().keySet().stream().anyMatch(model -> !d.actualModels.containsKey(model)
                    || d.actualModels.get(model).video() != ApiProviderConfig.VIDEO.equals(protocol))) throw invalid("protocol");
            ApiProviderConfig.mapping(Map.of("modelMapping", route.modelMapping()));
            if (!ApiProviderConfig.MESSAGES.equals(protocol) && !"bearer".equals(route.authentication()))
                throw invalid("authentication");
            if (route.hostAddress()) {
                if (route.endpoint() != null || ApiProviderConfig.VIDEO.equals(protocol)) throw invalid("addressMode");
            } else {
                if (route.endpoint() == null || !protocol.equals(ApiProviderConfig.protocolOf(route.endpoint())))
                    throw invalid("protocol");
                ManagedOrigin.validate(route.endpoint());
            }
            if (!Set.of("bearer", "x-api-key").contains(route.authentication())
                    && !(route.hostAddress() && "none".equals(route.authentication()))) throw invalid("authentication");
        });
    }

    private static Route route(Map<?,?> input) {
        return new Route(text(input.get("addressMode")),
                input.get("endpoint") == null ? null : ApiProviderConfig.endpoint(input),
                text(input.get("authentication")), ApiProviderConfig.mapping(input));
    }

    // Review and commit resolve exactly the same append-only change.
    static ApiProvider proposal(Directory directory, String id, Map<String,Object> input) {
        var old = directory.apiProviders.get(id);
        var routes = new TreeMap<String,Route>();
        if (input.containsKey("protocols")) {
            fields(input, "revision", "operation", "id", "displayName", "protocols");
            if (!(input.get("protocols") instanceof Map<?,?> protocols)) throw invalid("protocols");
            protocols.forEach((name, value) -> {
                if (!(value instanceof Map<?,?> spec)) throw invalid("protocol");
                fields(spec, "addressMode", "endpoint", "authentication", "modelMapping");
                routes.put(text(name), route(spec));
            });
        } else {
            fields(input, "revision", "operation", "id", "displayName", "addressMode",
                    "endpoint", "authentication", "modelMapping", "protocol");
            if (old != null && old.shared()) throw new Failure(409, "fixed_target");
            var protocol = text(input.getOrDefault("protocol", old == null ? ApiProviderConfig.MESSAGES
                    : old.protocols.keySet().iterator().next()));
            routes.put(protocol, route(input));
        }
        if (old != null) old.protocols.forEach((name, prior) -> {
            var next = routes.get(name);
            if (!prior.sameTarget(next)) throw new Failure(409, "fixed_target");
            if (!next.modelMapping().entrySet().containsAll(prior.modelMapping().entrySet()))
                throw new Failure(409, "append_only");
        });
        long revision = old == null ? 1 : old.definitionRevision + (old.protocols.equals(routes) ? 0 : 1);
        var next = new ApiProvider(label(input.get("displayName")), routes, revision);
        validateChannel(directory, id, next);
        return next;
    }

    /** Catalog presentation only. Never consult storage on the inference path. */
    public Directory presentation() { return saved.directory(); }

    public Directory read() { return routing(); }

    public Directory routing() {
        if (!healthy) throw new Failure(503, "definitions_unavailable");
        return saved.directory();
    }

    public Catalog catalog() {
        if (!healthy) throw new Failure(503, "definitions_unavailable");
        return saved;
    }

    void validateQueries(Consumer<WorkerQuery> validator) {
        edits.lock();
        try {
            queryValidator = validator;
            if (healthy) saved = Catalog.build(saved.directory(), validator);
        } finally {
            edits.unlock();
        }
    }

    void lockMakers() {
        edits.lock();
        try {
            var d = read();
            if (!d.makersLocked) save(new Directory(d.schemaVersion, d.revision + 1, d.modelProviders,
                    d.actualModels, d.apiProviders, true, d.desktopMappings, d.defaultModel, d.profileRevision));
        } finally {
            edits.unlock();
        }
    }

    ApiProviderConfig reference(String localId, Map<String, Object> input, ApiProviderConfig previous) {
        var id = text(input.get("definitionId"));
        var c = read().apiProviders.get(id);
        if (c == null) throw new Failure(404, "unknown_definition");
        if (!Long.valueOf(c.definitionRevision).equals(input.get("definitionRevision")))
            throw new Failure(409, "revision_conflict");
        if (!(input.getOrDefault("endpoints", Map.of()) instanceof Map<?,?> supplied)) throw invalid("endpoints");
        var endpoints = new HashMap<Object,Object>(supplied);
        if (input.containsKey("endpoint")) {
            if (c.shared() || input.containsKey("endpoints")) throw invalid("endpoint");
            endpoints.put(c.protocols.keySet().iterator().next(), input.get("endpoint"));
        }
        var routes = new TreeMap<String,Route>();
        c.protocols.forEach((protocol, route) -> {
            var prior = previous == null ? null : previous.protocols.get(protocol);
            if (prior != null && prior.hostAddress() != route.hostAddress()) throw new Failure(409, "fixed_target");
            if (!route.hostAddress()) routes.put(protocol, route);
            else if (prior == null && !endpoints.containsKey(protocol)) throw new Failure(400, "host_address");
            else routes.put(protocol, new Route("host", prior != null ? prior.endpoint() :
                    ApiProviderConfig.endpoint(Map.of("endpoint", text(endpoints.remove(protocol)))),
                    route.authentication(), route.modelMapping()));
        });
        if (!endpoints.isEmpty()) throw new Failure(400, "fixed_target");
        return new ApiProviderConfig(localId, routes, id, c.definitionRevision);
    }

    public Directory change(Kind kind, Map<String, Object> input) {
        return withDefinitions(() -> {
            var current = read();
            if (!(input.get("revision") instanceof Long version)) throw invalid("revision");
            if (current.revision != version) throw new Failure(409, "revision_conflict");
            var id = text(input.get("id"));
            var exists = switch (kind) {
                case MAKER -> current.modelProviders.containsKey(id);
                case MODEL -> current.actualModels.containsKey(id);
                case CHANNEL -> current.apiProviders.containsKey(id);
            };
            switch (text(input.get("operation"))) {
                case "create" -> { if (exists) throw new Failure(409, "duplicate"); }
                case "update" -> { if (!exists) throw new Failure(404, "unknown_definition"); }
                case "delete" -> {
                    if (kind != Kind.MODEL) throw invalid("operation");
                    fields(input, "revision", "operation", "id");
                    if (!exists) throw new Failure(404, "unknown_definition");
                    if (current.apiProviders.values().stream().anyMatch(p -> p.modelIds().contains(id)))
                        throw new Failure(409, "model_in_channel");
                    if (current.desktopMappings.values().stream().anyMatch(m -> m.models.containsValue(id)))
                        throw new Failure(409, "model_in_desktop");
                    var remaining = new HashMap<>(current.actualModels);
                    remaining.remove(id);
                    return save(new Directory(current.schemaVersion, current.revision + 1, current.modelProviders,
                            remaining, current.apiProviders, current.makersLocked, current.desktopMappings,
                            id.equals(current.defaultModel) ? "" : current.defaultModel, current.profileRevision));
                }
                default -> throw invalid("operation");
            }
            var makers = new HashMap<>(current.modelProviders);
            var models = new HashMap<>(current.actualModels);
            var channels = new HashMap<>(current.apiProviders);
            var preferred = current.defaultModel;
            switch (kind) {
                case MAKER -> {
                    fields(input, "revision", "profileRevision", "operation", "id", "displayName");
                    makers.put(id, new Maker(label(input.get("displayName"))));
                }
                case MODEL -> {
                    fields(input, "revision", "profileRevision", "operation", "id", "displayName", "modelProvider", "aliases", "defaultModel", "kind");
                    if (current.makersLocked && exists && models.get(id).modelProvider != null
                            && !models.get(id).modelProvider.equals(input.get("modelProvider")))
                        throw new Failure(409, "model_provider_locked");
                    var prior = models.get(id);
                    if (!(input.getOrDefault("aliases", exists ? prior.aliases() : List.of()) instanceof List<?> aliases)
                            || aliases.size() > 100) throw invalid("model");
                    models.put(id, new ActualModel(input.containsKey("displayName") ? label(input.get("displayName")) : null,
                            text(input.get("modelProvider")), aliases.stream().map(ProviderConfig::text).toList(),
                            text(input.getOrDefault("kind", exists ? prior.kind : "chat")), exists ? prior.profile : null));
                    if (exists && !prior.kind.equals(models.get(id).kind)) throw new Failure(409, "model_kind_locked");
                    if (input.containsKey("defaultModel")) {
                        if (!(input.get("defaultModel") instanceof Boolean selected)) throw invalid("defaultModel");
                        if (selected) preferred = id;
                        else if (preferred.equals(id)) preferred = "";
                    }
                }
                case CHANNEL -> channels.put(id, proposal(current, id, input));
            }
            boolean presentation = exists && (kind == Kind.MAKER || kind == Kind.MODEL);
            if (presentation && !Long.valueOf(current.profileRevision).equals(input.getOrDefault("profileRevision", 0L)))
                throw new Failure(409, "revision_conflict");
            boolean access = !presentation || kind == Kind.MODEL && (!models.get(id).sameAccess(current.actualModels.get(id))
                    || !preferred.equals(current.defaultModel));
            boolean renamed = presentation && (kind == Kind.MAKER ? !makers.get(id).equals(current.modelProviders.get(id))
                    : !Objects.equals(models.get(id).displayName, current.actualModels.get(id).displayName));
            if (!access && !renamed) return current;
            return save(new Directory(current.schemaVersion, current.revision + (access ? 1 : 0), makers, models, channels,
                    current.makersLocked, current.desktopMappings, preferred, current.profileRevision + (renamed ? 1 : 0)));
        });
    }

    public Directory desktop(String maker, Map<String, Object> input) {
        return withDefinitions(() -> {
            var current = read();
            fields(input, "revision", "enabled", "models", "confirmChange");
            if (!current.modelProviders.containsKey(maker) || !(input.get("revision") instanceof Long version)
                    || !(input.get("enabled") instanceof Boolean enabled)
                    || !(input.get("models") instanceof Map<?, ?> raw) || raw.size() > 100
                    || enabled && raw.isEmpty() || !(input.getOrDefault("confirmChange", false) instanceof Boolean))
                throw invalid("desktopMappings");
            if (version != current.revision) throw new Failure(409, "revision_conflict");
            var models = new LinkedHashMap<String, String>();
            raw.forEach((alias, id) -> models.put(text(alias), text(id)));
            var previous = current.desktopMappings.get(maker);
            if (previous != null && !Boolean.TRUE.equals(input.get("confirmChange"))
                    && (previous.enabled && !enabled || !models.entrySet().containsAll(previous.models.entrySet())))
                throw new Failure(409, "confirm_desktop_change");
            var all = new HashMap<>(current.desktopMappings);
            if (models.isEmpty()) all.remove(maker);
            else all.put(maker, new DesktopMapping(enabled, models));
            return save(new Directory(3, current.revision + 1, current.modelProviders, current.actualModels,
                    current.apiProviders, current.makersLocked, all, current.defaultModel, current.profileRevision));
        });
    }

    public ModelLibrary.LibraryReview reviewLibrary(Map<String, Object> input) {
        var plan = ModelLibrary.prepare(read(), input, false);
        if (plan.next().revision() != plan.review().revision()) Catalog.build(plan.next(), queryValidator);
        return plan.review();
    }

    public Directory applyLibrary(Map<String, Object> input) {
        return withDefinitions(() -> {
            var current = read();
            var plan = ModelLibrary.prepare(current, input, true);
            return current == plan.next() ? current : save(plan.next());
        });
    }

    private Directory save(Directory next) {
        // A profile edit cannot change any routing input, including the alias index.
        var catalog = next.revision == saved.directory.revision
                ? new Catalog(next, saved.names, saved.models) : Catalog.build(next, queryValidator);
        try {
            database.publishTransaction(connection -> {
                DefinitionRows.save(connection, saved.directory(), next);
                return null;
            });
        }
        catch (Exception error) {
            if (error instanceof RuntimeDatabase.UnconfirmedCommit) healthy = false;
            throw new Failure(503, "save_failed");
        }
        saved = catalog;
        return next;
    }

    @Override public void close() {
        edits.lock();
        try {
            healthy = false;
        } finally {
            edits.unlock();
        }
    }
}
