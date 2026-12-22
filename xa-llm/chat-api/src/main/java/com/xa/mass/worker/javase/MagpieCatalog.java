package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import static com.xa.mass.worker.javase.ProviderConfig.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Transient directory for the management wizard. No upstream account, key or route is installed here. */
public record MagpieCatalog(String endpoint, List<MagpieProvider> providers, int excluded) {
    public record MagpieProvider(String id, List<MagpieModel> models) {}
    public record MagpieModel(String id, String displayName) {}

    private static final int LIMIT = 4 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    static MagpieCatalog discover(Map<String, Object> input) {
        fields(input, "gatewayUrl", "apiKey");
        URI origin = endpoint(text(input.get("gatewayUrl")));
        String key = text(input.get("apiKey"));
        validateToken(key);
        var http = ManagedOrigin.singleGet(ManagedOrigin.client(), 10);
        try {
            return fetch(http, origin, key);
        } finally {
            MessagesProvider.close(http);
        }
    }

    public static String origin(String address) {
        return "https://" + endpoint(address).getHost();
    }

    static URI endpoint(String address) {
        URI origin = URI.create(address);
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !Set.of("", "/").contains(origin.getRawPath())
                || origin.getPort() != -1 && origin.getPort() != 443
                || !origin.getRawAuthority().equals(origin.getHost() + (origin.getPort() == 443 ? ":443" : "")))
            throw invalid("gatewayUrl");
        var endpoint = URI.create("https://" + origin.getHost().toLowerCase(Locale.ROOT) + "/v1/messages");
        ManagedOrigin.validate(endpoint);
        return endpoint;
    }

    static MagpieCatalog fetch(OkHttpClient http, URI endpoint, String key) {
        var request = new Request.Builder().url(endpoint.resolve("/v1/models").toString())
                .tag(AtomicBoolean.class, new AtomicBoolean()).header("Accept", "application/json")
                .header("Authorization", "Bearer " + key).get().build();
        try (var response = http.newCall(request).execute()) {
            if (response.code() != 200) throw new Failure(502, switch (response.code()) {
                case 401 -> "magpie_authentication";
                case 403 -> "magpie_denied";
                case 429 -> "magpie_rate_limit";
                default -> "magpie_upstream";
            });
            var body = response.body();
            if (body == null || body.contentType() == null || !body.contentType().subtype().endsWith("json"))
                throw new Failure(502, "magpie_invalid");
            if (body.contentLength() > LIMIT) throw new Failure(502, "magpie_limit");
            byte[] bytes = body.byteStream().readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) throw new Failure(502, "magpie_limit");
            return parse(endpoint.toString(), key, bytes);
        } catch (InterruptedIOException timeout) {
            throw new Failure(504, "magpie_timeout");
        } catch (IOException unavailable) {
            throw new Failure(502, "magpie_unreachable");
        }
    }

    static MagpieCatalog parse(String endpoint, String key, byte[] bytes) {
        try {
            var rows = JSON.readTree(bytes).path("data");
            if (!rows.isArray()) throw new Failure(502, "magpie_invalid");
            if (rows.size() > 10_000) throw new Failure(502, "magpie_limit");
            var groups = new LinkedHashMap<String, List<MagpieModel>>();
            var seen = new HashSet<String>();
            int excluded = 0;
            for (var row : rows) {
                String id = row.path("id").asString("");
                int slash = id.indexOf('/');
                String provider = slash > 0 ? id.substring(0, slash) : "";
                if (!row.path("id").isString() || !MessagesModelToken.validName(id)
                        || !ApiProviderConfig.validId(provider) || provider.equals("auto") || provider.equals("group")
                        || row.has("owned_by") && !provider.equals(row.path("owned_by").asString(""))
                        || row.has("kind") && !"chat".equals(row.path("kind").asString(""))
                        || id.contains(key) || !seen.add(id)) {
                    excluded++;
                    continue;
                }
                String label = row.path("display_name").asString("");
                if (!row.path("display_name").isString() || label.isBlank() || label.length() > 128
                        || label.contains(key) || label.chars().anyMatch(Character::isISOControl)) label = id;
                groups.computeIfAbsent(provider, ignored -> new ArrayList<>()).add(new MagpieModel(id, label));
            }
            if (groups.isEmpty()) throw new Failure(502, "magpie_empty");
            return new MagpieCatalog(endpoint, groups.entrySet().stream()
                    .map(e -> new MagpieProvider(e.getKey(), List.copyOf(e.getValue()))).toList(), excluded);
        } catch (tools.jackson.core.JacksonException malformed) {
            throw new Failure(502, "magpie_invalid");
        }
    }
}
