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
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final Set<String> TYPES = Set.of("subscription", "pay-as-you-go", "self-hosted");

    final ChannelReview review;
    final String id;
    final String definitionId;
    final Long definitionRevision;
    final URI endpoint;
    final String authentication;
    // Only managed references and reviewed strict Host files support Host-local addressing.
    final boolean hostAddress;
    final Map<String, String> modelMapping;

    public static boolean validId(String value) { return value != null && ID.matcher(value).matches(); }
    public static boolean validUsageType(String value) { return value != null && TYPES.contains(value); }

    ApiProviderConfig(String id, URI endpoint, String authentication, Map<String, String> mapping,
                      String definitionId, Long definitionRevision) {
        this(id, endpoint, authentication, mapping, definitionId, definitionRevision, false);
    }

    ApiProviderConfig(String id, URI endpoint, String authentication, Map<String, String> mapping,
                      String definitionId, Long definitionRevision, boolean hostAddress) {
        this.hostAddress = hostAddress;
        if (hostAddress && definitionId == null) throw invalid("definition reference");
        if ((definitionId != null || definitionRevision != null)
                && (!validId(definitionId) || definitionRevision == null || definitionRevision < 1))
            throw invalid("definition reference");
        this.definitionId = definitionId;
        this.definitionRevision = definitionRevision;
        boolean local = "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
                && endpoint.getPort() > 0 && "/v1/messages".equals(endpoint.getRawPath());
        boolean validTransport = "https".equals(endpoint.getScheme()) || local ||
                hostAddress && "http".equals(endpoint.getScheme());
        if (!validTransport || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                || endpoint.getPort() == 0 || endpoint.getPort() > 65535
                || !endpoint.getRawPath().endsWith("/v1/messages") && !(videoEndpoint(endpoint)
                && !hostAddress && definitionId != null && "bearer".equals(authentication)))
            throw invalid("use /v1/messages for chat or a managed fixed HTTPS video task endpoint");
        if (!Set.of("bearer", "x-api-key").contains(authentication)
                && !(definitionId != null && (local || hostAddress) && "none".equals(authentication))) throw invalid("authentication");
        this.id = id;
        this.endpoint = endpoint;
        this.authentication = authentication;
        modelMapping = Map.copyOf(mapping);
        review = definitionId == null ? null : ChannelReview.capture(this);
    }

    static String videoProtocol(URI endpoint) {
        if (!"https".equals(endpoint.getScheme())) return null;
        return switch (endpoint.getRawPath()) {
            case "/api/v3/contents/generations/tasks" -> "seedance";
            case "/v1/video/generations" -> "newapi_video";
            default -> null;
        };
    }

    static boolean videoEndpoint(URI endpoint) { return videoProtocol(endpoint) != null; }
    boolean newApiVideo() { return "newapi_video".equals(videoProtocol(endpoint)); }

    boolean video() { return videoEndpoint(endpoint); }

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
                boolean hostAddress = (managed || Boolean.TRUE.equals(config.get("requireQualifiedChannels"))) && spec.containsKey("addressMode");
                if (hostAddress) {
                    fields(spec, "endpoint", "authentication", "modelMapping", "definitionId", "definitionRevision", "addressMode");
                    if (!"host".equals(spec.get("addressMode"))) throw invalid("addressMode");
                } else fields(spec, "endpoint", "authentication", "modelMapping", "definitionId", "definitionRevision");
                var endpoint = endpoint(spec);
                if (videoEndpoint(endpoint) && !managed) throw invalid("video requires the managed built-in Host");
                if (hostAddress && !managed && !"https".equals(endpoint.getScheme())
                        && !("http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
                        && endpoint.getPort() > 0 && "/v1/messages".equals(endpoint.getRawPath())))
                    throw invalid("file Host address");
                boolean linked = spec.containsKey("definitionId") || spec.containsKey("definitionRevision");
                String definition = linked ? text(spec.get("definitionId")) : null;
                Long revision = spec.get("definitionRevision") instanceof Long n ? n : null;
                String auth = linked ? text(spec.get("authentication")) : authentication(spec, endpoint);
                result.put(id, new ApiProviderConfig(id, endpoint, auth, mapping(spec), definition, revision, hostAddress));
            } catch (InvalidSetting error) {
                throw invalid("apiProviders." + id + " " + error.field);
            }
        }
        return Map.copyOf(result);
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
