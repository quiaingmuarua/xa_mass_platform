package com.xa.mass.worker.javase;

import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import okhttp3.Request;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okhttp3.ConnectionPool;
import okhttp3.MediaType;
import java.util.concurrent.TimeUnit;
import okio.BufferedSink;
import okhttp3.Response;

/** Only this Host knows the origin and its credential. No client-selected URLs or authentication. */
final class MessagesProvider {
    @FunctionalInterface
    interface Sink { void accept(String data) throws IOException; }

    static OkHttpClient http() {
        // The loopback server can expire idle sockets between turns. Share the client
        // across replicas, but never reuse an idle connection for a one-shot inference.
        return new OkHttpClient.Builder().connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
                .readTimeout(java.time.Duration.ZERO).retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false).build();
    }

    static void close(OkHttpClient http) {
        http.dispatcher().cancelAll();
        http.connectionPool().evictAll();
        http.dispatcher().executorService().shutdownNow();
    }

    // Suppress even HTTP status follow-ups for potentially billable requests.
    static RequestBody once(String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return new RequestBody() {
            @Override public boolean isOneShot() { return true; }
            @Override public MediaType contentType() { return MediaType.get("application/json; charset=utf-8"); }
            @Override public long contentLength() { return bytes.length; }
            @Override public void writeTo(BufferedSink sink) throws IOException { sink.write(bytes); }
        };
    }

    private static final Set<String> FORWARDED = Set.of("anthropic-version", "anthropic-beta",
            "x-claude-code-session-id", "x-opencode-session", "user-agent");
    private final List<String> models;
    private final String endpoint, authentication, key, hostKey, providerId;

    MessagesProvider(List<String> models, URI endpoint, String authentication, String key) {
        this(models, endpoint, authentication, key, null, null);
    }

    MessagesProvider(List<String> models, URI endpoint, String authentication, String key,
                     String hostKey, String providerId) {
        this.hostKey = hostKey;
        this.providerId = providerId;
        if (endpoint.getRawPath() != null && endpoint.getRawPath().endsWith("/v1/chat/completions"))
            throw new IllegalArgumentException("Migrate the Provider endpoint to /v1/messages");
        boolean local = "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
                && endpoint.getPort() > 0 && "/v1/messages".equals(endpoint.getRawPath());
        if ((!local && !"https".equals(endpoint.getScheme())) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                || endpoint.getPort() == 0 || endpoint.getPort() > 65535
                || !endpoint.getRawPath().endsWith("/v1/messages")
                || (!local && key == null)
                || !Set.of("bearer", "x-api-key").contains(authentication)) {
            throw new IllegalArgumentException("Invalid Messages endpoint or authentication");
        }
        this.models = List.copyOf(models);
        this.endpoint = endpoint.toASCIIString();
        this.authentication = authentication;
        this.key = key;
    }

    MessagesProvider withKey(String secret) {
        return new MessagesProvider(models, URI.create(endpoint), authentication, secret, hostKey, providerId);
    }

    Map<String, String> properties(String label, int ordinal) {
        var result = new LinkedHashMap<String, String>();
        if (hostKey != null) {
            result.put("llm.hostKey", hostKey);
            result.put("llm.providerId", providerId);
            result.put("llm.replica", Integer.toString(ordinal));
        }
        result.put("chat.models", Jsons.toJson(models));
        result.put("label", label);
        return result;
    }

    List<String> models() { return models; }
    String authenticationMode() { return key == null ? "none" : authentication; }

    Request request(Map<String, Object> input, String streamId) throws IOException {
        if (!(input.get("messagesBody") instanceof String body)
                || !(input.get("headers") instanceof Map<?, ?> headers)) throw new IOException("Missing Messages input");
        var payload = Jsons.parseObject(body);
        if (!(payload.get("model") instanceof String requested) || !models.contains(requested)) {
            throw new IOException("Incorrect model binding");
        }
        var request = new Request.Builder().url(endpoint + (Boolean.TRUE.equals(input.get("beta")) ? "?beta=true" : ""));
        for (String name : FORWARDED) {
            if (headers.get(name) instanceof String value) request.header(name, value);
        }
        if (key != null) {
            if (authentication.equals("bearer")) request.header("Authorization", "Bearer " + key);
            else request.header("x-api-key", key);
        }
        if (endpoint.startsWith("http://")) request.header("X-Stream-Id", streamId);
        return request.header("Accept", Boolean.TRUE.equals(payload.get("stream")) ? "text/event-stream" : "application/json")
                .post(once(body)).build();
    }

    void read(Response response, Sink sink) throws IOException {
        boolean stream = "text/event-stream".equals(response.request().header("Accept"));
        var media = response.body().contentType();
        int status = response.code();
        if (status == 200 && (media == null || !(media.type() + "/" + media.subtype()).equals(
                stream ? "text/event-stream" : "application/json"))) throw new IOException("Unexpected Messages response");
        if (status != 200 && (status < 400 || status > 599)) throw new IOException("Unexpected Messages status");

        // Ordered and covered by the same receipt as the body. Never relay arbitrary error text.
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("status", status);
        if (hostKey != null) {
            metadata.put("hostKey", hostKey);
            metadata.put("providerId", providerId);
        }
        String requestId = response.header("request-id");
        if (requestId != null && requestId.matches("[a-zA-Z0-9_.:-]{1,128}")) metadata.put("requestId", requestId);
        sink.accept(Jsons.toJson(metadata));
        if (status != 200) return;
        var reader = new InputStreamReader(response.body().byteStream(), StandardCharsets.UTF_8.newDecoder());
        char[] buffer = new char[8192];
        for (int n; (n = reader.read(buffer, 0, buffer.length - 1)) != -1;) {
            if (Character.isHighSurrogate(buffer[n - 1])) {
                int low = reader.read();
                if (low == -1) throw new IOException("Incomplete UTF-8");
                buffer[n++] = (char) low;
            }
            sink.accept(new String(buffer, 0, n));
        }
    }
}
