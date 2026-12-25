package com.xa.mass.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.google.gson.ToNumberPolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Blocking Java 21 client for a Runtime origin, optionally under a gateway path prefix. */
public final class RuntimeClient implements AutoCloseable {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT)
            .setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).serializeNulls().create();
    private static final String JSON_TYPE = "application/json";
    private final HttpClient http;
    private final String base;
    private final String accessKey;
    private final Duration timeout;

    public RuntimeClient(URI baseUri, String accessKey) {
        this(baseUri, accessKey, Duration.ofSeconds(30));
    }

    public RuntimeClient(URI baseUri, String accessKey, Duration timeout) {
        Objects.requireNonNull(baseUri, "baseUri");
        if (!("https".equalsIgnoreCase(baseUri.getScheme()) || "http".equalsIgnoreCase(baseUri.getScheme()))
                || baseUri.getHost() == null || baseUri.getRawUserInfo() != null
                || baseUri.getRawQuery() != null || baseUri.getRawFragment() != null) {
            throw new IllegalArgumentException("Expected an HTTP(S) Runtime base URI without credentials, query or fragment");
        }
        if (accessKey == null || accessKey.isEmpty() || !accessKey.chars().allMatch(c -> c > 32 && c < 127)) {
            throw new IllegalArgumentException("Expected a non-empty Runtime access key without whitespace or control characters");
        }
        this.base = baseUri.toASCIIString().replaceFirst("/+$", "");
        this.accessKey = accessKey;
        this.timeout = positive(timeout);
        this.http = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public Identity me() {
        Map<String, Object> body = get("/api/v1/me");
        if (body.get("role") instanceof Map<?, ?> role
                && body.getOrDefault("workerProvider", false) instanceof Boolean workerProvider) {
            return new Identity(string(body, "userId"), string(body, "displayName"), string(role, "id"),
                    strings(role, "permissions"), string(role, "taskScope"), string(role, "projectScope"),
                    strings(body, "projectIds"), workerProvider,
                    body.containsKey("workerGroupIds") ? strings(body, "workerGroupIds") : List.of());
        }
        throw malformed(200, false);
    }

    List<String> providerGroups() {
        var response = send("/api/v1/worker-provider-groups", "GET", null, null, timeout, false);
        if (decode(response.body()) instanceof List<?> list && list.stream().allMatch(String.class::isInstance))
            return list.stream().map(String.class::cast).toList();
        throw malformed(200, false);
    }

    public Rpc rpc() { return new Rpc(this); }
    public BatchChecks batchChecks() { return new BatchChecks(this); }
    public RuntimeOperations operations() { return new RuntimeOperations(this); }

    Duration timeout() { return timeout; }

    static String segment(String value) {
        if (value == null || value.isBlank() || value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException("Expected a non-empty identifier");
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    Map<String, Object> get(String path) {
        return objectResponse(send(path, "GET", null, null, timeout, false), false);
    }

    Map<String, Object> post(String path, Object json) { return post(path, json, timeout); }

    Map<String, Object> post(String path, Object json, Duration deadline) {
        return jsonRequest("POST", path, json, deadline, true);
    }

    Map<String, Object> put(String path, Object json) {
        return jsonRequest("PUT", path, json, timeout, true);
    }

    Map<String, Object> postRead(String path, Object json) { return postRead(path, json, timeout); }

    Map<String, Object> postRead(String path, Object json, Duration deadline) {
        return jsonRequest("POST", path, json, deadline, false);
    }

    private Map<String, Object> jsonRequest(String method, String path, Object json, Duration deadline, boolean mutation) {
        return objectResponse(send(path, method, json == null ? null : JSON.toJson(json), JSON_TYPE, deadline, mutation),
                mutation);
    }

    Map<String, Object> postText(String path, String utf8Text) {
        return objectResponse(send(path, "POST", Objects.requireNonNull(utf8Text), "text/plain; charset=UTF-8",
                timeout, true), true);
    }

    CsvExport postCsv(String path) {
        HttpResponse<byte[]> response = send(path, "POST", null, null, timeout, false);
        try {
            long count = Long.parseLong(response.headers().firstValue("X-Export-Count").orElse(""));
            if (count >= 0) return new CsvExport(response.body(), count);
        } catch (NumberFormatException ignored) {
            // Missing or invalid count cannot describe a complete Runtime export.
        }
        throw malformed(response.statusCode(), false);
    }

    private HttpResponse<byte[]> send(String path, String method, String body, String type,
                                      Duration deadline, boolean mutation) {
        if (!path.startsWith("/api/v1/")) throw new IllegalArgumentException("Expected a Runtime API path");
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(positive(deadline))
                .header("Authorization", "Bearer " + accessKey);
        if (type != null) request.header("Content-Type", type);
        HttpRequest.BodyPublisher publisher = mutation ? new SingleSendBody(body)
                : body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        request.method(method, publisher);
        // Bound the entire exchange, including a stalled body after the response headers.
        var pending = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        final HttpResponse<byte[]> response;
        try {
            response = pending.get(TimeUnit.NANOSECONDS.convert(deadline), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new RuntimeApiException("Runtime request interrupted", 0, mutation, Map.of(), null);
        } catch (TimeoutException timeout) {
            pending.cancel(true);
            throw new RuntimeApiException("Runtime request timed out", 0, mutation, Map.of(), null);
        } catch (ExecutionException unavailable) {
            throw new RuntimeApiException("Runtime request did not return a complete response", 0, mutation, Map.of(), null);
        }
        int status = response.statusCode();
        if (status >= 200 && status < 300) return response;
        Map<String, Object> details = decode(response.body()) instanceof Map<?, ?> map ? errorDetails(map) : Map.of();
        String requestId = response.headers().firstValue("X-Request-Id").map(this::redact).orElse(null);
        throw new RuntimeApiException("Runtime returned HTTP " + status, status, mutation && (status >= 500 || status == 408),
                details, requestId);
    }

    private static Duration positive(Duration duration) {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException("Expected a positive timeout");
        }
        return duration;
    }

    static RuntimeApiException malformed(int status, boolean mutation) {
        return new RuntimeApiException("Invalid Runtime response", status, mutation, Map.of(), null);
    }

    private static Object decode(byte[] bytes) {
        try {
            return JSON.fromJson(new String(bytes, StandardCharsets.UTF_8), Object.class);
        } catch (JsonParseException ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked") // JSON object member names are always strings.
    private static Map<String, Object> objectResponse(HttpResponse<byte[]> response, boolean mutation) {
        if (decode(response.body()) instanceof Map<?, ?> map) return (Map<String, Object>) map;
        throw malformed(response.statusCode(), mutation);
    }

    private Map<String, Object> errorDetails(Map<?, ?> values) {
        var copy = new LinkedHashMap<String, Object>();
        values.forEach((key, value) -> copy.put(redact((String) key), safeDetail(value)));
        return Collections.unmodifiableMap(copy);
    }

    private Object safeDetail(Object value) {
        if (value instanceof String s) return redact(s);
        if (value instanceof Map<?, ?> map) return errorDetails(map);
        if (value instanceof List<?> list) return list.stream().map(this::safeDetail).toList();
        return value;
    }

    private String redact(String value) { return value.replace(accessKey, "[redacted]"); }

    private static String string(Map<?, ?> data, String key) {
        if (data.get(key) instanceof String value) return value;
        throw malformed(200, false);
    }

    private static List<String> strings(Map<?, ?> data, String key) {
        if (data.get(key) instanceof List<?> list && list.stream().allMatch(String.class::isInstance)) {
            return list.stream().map(String.class::cast).toList();
        }
        throw malformed(200, false);
    }

    @Override public void close() { http.close(); }
}
