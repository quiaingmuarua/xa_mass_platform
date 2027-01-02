package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** A Host-local route. Credentials and capacity belong to individual instances. */
public final class ApiProviderConfig {
    public static final String RESPONSES = "openai_responses";
    public static final String MESSAGES = "anthropic_messages";
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final Set<String> TYPES = Set.of("subscription", "pay-as-you-go", "self-hosted");

    final ChannelReview review;
    final String id;
    final String definitionId;
    final Long definitionRevision;
    public static final String VIDEO = "seedance";
    public static final String MESSAGES_MODELS = "chat.messages.models";
    public static final String RESPONSES_MODELS = "chat.responses.models";
    final Map<String, Route> protocols;

    /** The endpoint is absent only on a global Host-addressed definition. */
    public record Route(String addressMode, URI endpoint, String authentication, Map<String, String> modelMapping) {
        public Route {
            if (!Set.of("fixed", "host").contains(addressMode)) throw invalid("addressMode");
            modelMapping = Map.copyOf(modelMapping);
        }
        public boolean hostAddress() { return "host".equals(addressMode); }
        boolean sameTarget(Route other) {
            return other != null && addressMode.equals(other.addressMode) && authentication.equals(other.authentication)
                    && java.util.Objects.equals(endpoint, other.endpoint)
                    && (endpoint == null || endpoint.toASCIIString().equals(other.endpoint.toASCIIString()));
        }
        @Override public String toString() { return "Route[redacted]"; }
    }

    static void checkProtocols(Map<String, ?> routes) {
        if (routes.isEmpty() || !Set.of(MESSAGES, RESPONSES, VIDEO).containsAll(routes.keySet()))
            throw invalid("protocols");
    }

    static void checkInstanceScope(Map<String, ?> selection) {
        checkProtocols(selection);
        if (selection.containsKey(VIDEO) && selection.size() > 1)
            throw invalid("modelsByProtocol must select text or video per instance");
    }

    static String protocolOf(URI endpoint) {
        return videoEndpoint(endpoint) ? VIDEO : responsesEndpoint(endpoint) ? RESPONSES : MESSAGES;
    }

    Route single() {
        if (protocols.size() != 1) throw invalid("specify protocol");
        return protocols.values().iterator().next();
    }

    public static boolean validId(String value) { return value != null && ID.matcher(value).matches(); }
    public static boolean validUsageType(String value) { return value != null && TYPES.contains(value); }

    ApiProviderConfig(String id, URI endpoint, String authentication, Map<String, String> mapping,
                      String definitionId, Long definitionRevision) {
        this(id, endpoint, authentication, mapping, definitionId, definitionRevision, false);
    }

    ApiProviderConfig(String id, URI endpoint, String authentication, Map<String, String> mapping,
                      String definitionId, Long definitionRevision, boolean hostAddress) {
        this(id, Map.of(protocolOf(endpoint), new Route(hostAddress ? "host" : "fixed", endpoint, authentication, mapping)),
                definitionId, definitionRevision);
    }

    ApiProviderConfig(String id, Map<String, Route> protocols, String definitionId, Long definitionRevision) {
        checkProtocols(protocols);
        if ((definitionId != null || definitionRevision != null || protocols.size() > 1)
                && (!validId(definitionId) || definitionRevision == null || definitionRevision < 1))
            throw invalid("definition reference");
        this.id = id;
        this.definitionId = definitionId;
        this.definitionRevision = definitionRevision;
        this.protocols = Map.copyOf(protocols);
        this.protocols.forEach(this::validate);
        review = definitionId == null ? null : ChannelReview.capture(this);
    }

    private void validate(String protocol, Route route) {
        URI endpoint = route.endpoint();
        String authentication = route.authentication();
        boolean hostAddress = route.hostAddress();
        if (hostAddress && definitionId == null) throw invalid("definition reference");
        if (endpoint == null || !protocol.equals(protocolOf(endpoint))) throw invalid("protocol");
        boolean local = "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
                && endpoint.getPort() > 0 && localPath(endpoint);
        boolean validTransport = "https".equals(endpoint.getScheme()) || local ||
                hostAddress && "http".equals(endpoint.getScheme());
        if (!validTransport || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                || endpoint.getPort() == 0 || endpoint.getPort() > 65535
                || !(endpoint.getRawPath().endsWith("/v1/messages")
                    || definitionId != null && "bearer".equals(authentication) &&
                       (responsesEndpoint(endpoint) || !hostAddress && videoEndpoint(endpoint))))
            throw invalid("use /v1/messages, a linked Bearer /responses channel or a managed fixed HTTPS Seedance task endpoint");
        if (!Set.of("bearer", "x-api-key").contains(authentication)
                && !(definitionId != null && (local || hostAddress) && "none".equals(authentication))) throw invalid("authentication");
    }

    private static final String VIDEO_TASKS = "/api/v3/contents/generations/tasks";
    static final String DOUBAO_TASKS = "/doubao" + VIDEO_TASKS;

    private static boolean localPath(URI uri) {
        return "/v1/messages".equals(uri.getRawPath()) || responsesEndpoint(uri);
    }

    static boolean responsesEndpoint(URI uri) {
        String path = uri.getRawPath();
        return path != null && path.endsWith("/responses") && uri.normalize().equals(uri)
                && !path.contains("%") && !path.contains("//");
    }

    static boolean videoEndpoint(URI endpoint) {
        return "https".equals(endpoint.getScheme()) &&
                (VIDEO_TASKS.equals(endpoint.getRawPath()) || DOUBAO_TASKS.equals(endpoint.getRawPath()));
    }


    static ApiProviderConfig inline(List<String> models, URI endpoint, String authentication) {
        var mapping = new LinkedHashMap<String, String>();
        models.forEach(name -> mapping.put(name, name));
        return new ApiProviderConfig(null, endpoint, authentication, mapping, null, null);
    }

    static Map<String, ApiProviderConfig> read(Map<String, Object> config) {
        return read(config, false);
    }

    static Map<String, ApiProviderConfig> read(Map<String, Object> config, boolean managed) {
        if (!config.containsKey("apiProviders")) return Map.of();
        if (!(config.get("apiProviders") instanceof Map<?, ?> channels)) throw invalid("apiProviders");
        var result = new LinkedHashMap<String, ApiProviderConfig>();
        for (var entry : channels.entrySet()) {
            String id = text(entry.getKey());
            if (!validId(id) || !(entry.getValue() instanceof Map<?, ?> spec)) throw invalid("apiProviders ID or object");
            try {
                boolean linked = spec.containsKey("definitionId") || spec.containsKey("definitionRevision");
                String definition = linked ? text(spec.get("definitionId")) : null;
                Long revision = spec.get("definitionRevision") instanceof Long n ? n : null;
                boolean strict = managed || Boolean.TRUE.equals(config.get("requireQualifiedChannels"));
                var routes = new LinkedHashMap<String, Route>();
                if (spec.containsKey("protocols")) {
                    fields(spec, "definitionId", "definitionRevision", "protocols");
                    if (!linked || !(spec.get("protocols") instanceof Map<?, ?> entries)) throw invalid("protocols");
                    entries.forEach((name, value) -> {
                        if (!(value instanceof Map<?, ?> route)) throw invalid("protocol");
                        fields(route, "addressMode", "endpoint", "authentication", "modelMapping");
                        routes.put(text(name), installed(route, true, strict, managed));
                    });
                } else {
                    fields(spec, "addressMode", "endpoint", "authentication", "modelMapping", "definitionId", "definitionRevision");
                    var route = installed(spec, linked, strict, managed);
                    routes.put(protocolOf(route.endpoint()), route);
                }
                result.put(id, new ApiProviderConfig(id, routes, definition, revision));
            } catch (InvalidSetting error) {
                throw invalid("apiProviders." + id + " " + error.field);
            }
        }
        return Map.copyOf(result);
    }

    private static Route installed(Map<?, ?> value, boolean linked, boolean strict, boolean managed) {
        URI uri = endpoint(value);
        String mode = value.containsKey("addressMode") ? text(value.get("addressMode")) : "fixed";
        if (videoEndpoint(uri) && !managed) throw invalid("video requires the managed built-in Host");
        if (mode.equals("host") && (!strict || !managed && !"https".equals(uri.getScheme())
                && !("http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost())
                && uri.getPort() > 0 && localPath(uri)))) throw invalid("file Host address");
        return new Route(mode, uri, linked ? text(value.get("authentication")) : authentication(value, uri), mapping(value));
    }

    static Map<String, String> mapping(Map<?, ?> spec) {
        if (!(spec.get("modelMapping") instanceof Map<?, ?> raw) || raw.isEmpty() || raw.size() > 100)
            throw invalid("modelMapping");
        var mapping = new LinkedHashMap<String, String>();
        raw.forEach((key, value) -> {
            if (!(key instanceof String model) || !(value instanceof String upstream)
                    || !MessagesModelToken.validName(model) || !MessagesModelToken.validName(upstream))
                throw invalid("modelMapping name");
            mapping.put(model, upstream);
        });
        for (String upstream : mapping.values()) {
            String next = mapping.get(upstream);
            if (next != null && !upstream.equals(next)) throw invalid("modelMapping chain");
        }
        return Map.copyOf(mapping);
    }

    static URI endpoint(Map<?, ?> spec) {
        try { return URI.create(text(spec.get("endpoint"))); }
        catch (IllegalArgumentException error) { throw invalid("endpoint"); }
    }

    static String authentication(Map<?, ?> spec, URI endpoint) {
        if (!spec.containsKey("authentication") && "http".equals(endpoint.getScheme())) return "bearer";
        if (!(spec.get("authentication") instanceof String mode)) throw invalid("authentication");
        return mode;
    }
}
