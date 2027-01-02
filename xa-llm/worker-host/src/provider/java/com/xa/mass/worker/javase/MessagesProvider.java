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
    final ApiProviderConfig channel;
    private final String key, hostKey, providerId, usageType;
    final Map<String,List<String>> modelsByProtocol;
    private final Map<String,String> capabilities;

    MessagesProvider(List<String> models, URI endpoint, String authentication, String key) {
        this(models, ApiProviderConfig.inline(models, endpoint, authentication), key, null, null, null);
    }

    MessagesProvider(List<String> models, ApiProviderConfig channel, String key,
                      String hostKey, String providerId, String usageType) {
        this(ProviderConfig.scope(channel, Map.of("models", models)), channel, key, hostKey, providerId, usageType);
    }

    MessagesProvider(Map<String,List<String>> selection, ApiProviderConfig channel, String key,
                     String hostKey, String providerId, String usageType) {
        this.channel = channel;
        modelsByProtocol = Map.copyOf(selection);
        models = selection.values().stream().flatMap(List::stream).distinct().sorted().toList();
        var declared = new LinkedHashMap<String,String>();
        declared.put("chat.models", Jsons.toJson(models));
        boolean needsKey = selection.keySet().stream().map(channel.protocols::get)
                .anyMatch(route -> !"none".equals(route.authentication()));
        if (channel.definitionId != null ? needsKey != (key != null)
                : key == null && "https".equals(channel.single().endpoint().getScheme())) throw ProviderConfig.invalid("apiKeyFile");
        selection.forEach((protocol, ids) -> {
            if (!video()) declared.put(ApiProviderConfig.MESSAGES.equals(protocol)
                    ? ApiProviderConfig.MESSAGES_MODELS : ApiProviderConfig.RESPONSES_MODELS, Jsons.toJson(ids));
        });
        capabilities = Map.copyOf(declared);
        this.key = key;
        this.hostKey = hostKey;
        this.providerId = providerId;
        this.usageType = usageType;
    }

    MessagesProvider withKey(String secret) {
        return new MessagesProvider(modelsByProtocol, channel, secret, hostKey, providerId, usageType);
    }

    /** Decode the same canonical model list published by both Host types. */
    static List<String> advertisedModels(String declared) {
        return ProviderConfig.models(Jsons.parseArray(ProviderConfig.text(declared)));
    }

    Map<String, String> properties(String label, int ordinal) {
        var result = new LinkedHashMap<String, String>();
        if (hostKey != null) {
            result.put("llm.hostKey", hostKey);
            result.put("llm.providerId", providerId);
            result.put("llm.replica", Integer.toString(ordinal));
            if (channel.definitionId != null) {
                result.put("llm.definitionId", channel.definitionId);
                result.put("llm.definitionRevision", channel.definitionRevision.toString());
                result.put(ChannelReview.PROPERTY, channel.review.fingerprint());
            }
            if (channel.id != null) result.put("llm.apiProvider", channel.id);
            if (usageType != null) result.put("llm.usageType", usageType);
        }
        result.putAll(capabilities);
        result.put("label", label);
        return result;
    }

    SupplySummary.SupplyInstance declaration(int count) {
        return new SupplySummary.SupplyInstance(channel.id, channel.id == null ? authenticationMode() : null,
                usageType, models, count, key != null, modelsByProtocol);
    }

    List<String> models() { return models; }
    boolean video() { return modelsByProtocol.containsKey(ApiProviderConfig.VIDEO); }

    ApiProviderConfig.Route videoRoute() {
        if (!video()) throw new IllegalStateException("No video capability");
        return channel.protocols.get(ApiProviderConfig.VIDEO);
    }

    boolean singleVideoLookup() {
        return ApiProviderConfig.DOUBAO_TASKS.equals(videoRoute().endpoint().getRawPath());
    }

    String authenticationMode() { return key == null ? "none" : channel.single().authentication(); }

    // Only internal quota readers can compare installed credentials or address these two fixed routes.
    boolean sharesGateway(MessagesProvider other) {
        // Both readers have already passed exact origin and path admission.
        return okhttp3.HttpUrl.get(channel.single().endpoint()).equals(okhttp3.HttpUrl.get(other.channel.single().endpoint()))
                && key != null && key.equals(other.key);
    }

    Request magpieDirectory(boolean accounts) {
        if (key == null || !"bearer".equals(channel.single().authentication())
                || !"/v1/messages".equals(channel.single().endpoint().getRawPath())) throw new IllegalStateException();
        String path = accounts ? "/v1/magpie/accounts?models=1" : "/v1/magpie/quotas?kept=1&holds=0";
        return new Request.Builder().url(channel.single().endpoint().resolve(path).toString())
                .tag(java.util.concurrent.atomic.AtomicBoolean.class, new java.util.concurrent.atomic.AtomicBoolean())
                .header("Authorization", "Bearer " + key).header("Accept", "application/json").get().build();
    }

    Request quotaRequest() {
        if (video()) throw new IllegalStateException("No text quota target");
        String preset = QuotaSettings.preset(channel);
        if (preset == null || key == null) throw new IllegalStateException("Unsupported quota target");
        String url = switch (preset) {
            case "deepseek" -> "https://api.deepseek.com/user/balance";
            case "opencode-go" -> "https://opencode.ai/inference/go/v1/usage";
            default -> throw new IllegalStateException("Unsupported quota target");
        };
        return new Request.Builder().url(url).get()
                .tag(java.util.concurrent.atomic.AtomicBoolean.class, new java.util.concurrent.atomic.AtomicBoolean())
                .header("Authorization", "Bearer " + key)
                .header("Accept", "application/json").build();
    }

    Request.Builder videoRequest() {
        if (key == null) throw new IllegalStateException("Missing video credential");
        return new Request.Builder().url(videoRoute().endpoint().toASCIIString())
                .tag(java.util.concurrent.atomic.AtomicBoolean.class, new java.util.concurrent.atomic.AtomicBoolean())
                .header("Authorization", "Bearer " + key).header("Accept", "application/json");
    }

    Request request(Map<String, Object> input, String streamId) throws IOException {
        Object selected = input.getOrDefault("protocol",
                channel.protocols.size() == 1 ? ApiProviderConfig.MESSAGES : "");
        if (!(selected instanceof String protocol) || video() || !modelsByProtocol.containsKey(protocol))
            throw new IOException("Incorrect channel protocol");
        var route = channel.protocols.get(protocol);
        boolean responses = ApiProviderConfig.RESPONSES.equals(protocol);
        if (!(input.get(responses ? "responsesBody" : "messagesBody") instanceof String body)
                || input.containsKey(responses ? "messagesBody" : "responsesBody")
                || !(input.getOrDefault("headers", Map.of()) instanceof Map<?, ?> headers))
            throw new IOException("Missing inference input");
        MessagesModelToken token;
        try {
            token = responses ? MessagesModelToken.responses(body)
                    : input.containsKey("protocol") ? MessagesModelToken.readRequest(body) : MessagesModelToken.read(body);
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid inference input"); }
        if (!modelsByProtocol.get(protocol).contains(token.model)) throw new IOException("Incorrect model binding");
        String upstream = route.modelMapping().get(token.model);
        if (upstream == null) throw new IOException("Missing upstream mapping");
        String endpoint = route.endpoint().toASCIIString();
        var request = new Request.Builder().tag(String.class, upstream).tag(ApiProviderConfig.Route.class, route)
                .url(endpoint + (!responses && Boolean.TRUE.equals(input.get("beta")) ? "?beta=true" : ""));
        if (!responses) for (String name : FORWARDED) {
            if (headers.get(name) instanceof String value) request.header(name, value);
        }
        if (key != null && !"none".equals(route.authentication())) {
            if (route.authentication().equals("bearer")) request.header("Authorization", "Bearer " + key);
            else request.header("x-api-key", key);
        }
        if (!route.hostAddress() && endpoint.startsWith("http://")) request.header("X-Stream-Id", streamId);
        return request.header("Accept", token.streaming ? "text/event-stream" : "application/json")
                .post(once(token.replace(body, upstream))).build();
    }

    void read(Response response, Sink sink) throws IOException {
        boolean stream = "text/event-stream".equals(response.request().header("Accept"));
        var media = response.body().contentType();
        int status = response.code();
        if (status == 200 && (media == null || !(media.type() + "/" + media.subtype()).equals(
                stream ? "text/event-stream" : "application/json"))) throw new IOException("Unexpected inference response");
        if (status != 200 && (status < 400 || status > 599)) throw new IOException("Unexpected inference status");

        // Ordered and covered by the same receipt as the body. Never relay arbitrary error text.
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("status", status);
        String upstream = response.request().tag(String.class);
        if (upstream != null) metadata.put("upstreamRequestModel", upstream);
        if (channel.id != null) metadata.put("apiProvider", channel.id);
        if (usageType != null) metadata.put("usageType", usageType);
        if (hostKey != null) {
            metadata.put("hostKey", hostKey);
            metadata.put("providerId", providerId);
        }
        String requestId = channel.protocols.containsKey(ApiProviderConfig.MESSAGES)
                && response.request().tag(ApiProviderConfig.Route.class) == channel.protocols.get(ApiProviderConfig.MESSAGES)
                ? response.header("request-id") : null;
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
