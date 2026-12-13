package com.xa.mass.worker.javase;

import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.ConnectionPool;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** One model endpoint and replica key. HTTP resources are shared per Provider. */
final class ChatProviderClient implements ModelProvider {
    @Override public String model() { return model; }
    @Override public String providerId() { return providerId; }

    private final URI endpoint;
    final String model;
    private final String key;
    final String providerId;

    ChatProviderClient(URI endpoint, String model, String key, String providerId) {
        this.endpoint = endpoint;
        this.model = model;
        this.key = key;
        this.providerId = providerId;
        if (providerId != null && !ChatWorker.PROVIDERS.contains(providerId)) {
            throw new IllegalArgumentException("Invalid Chat Provider identifier");
        }
    }

    static OkHttpClient http() {
        // The loopback server can expire idle sockets between turns. Share the client
        // across replicas, but never reuse an idle connection for a one-shot inference.
        return new OkHttpClient.Builder().connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
                .retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false).build();
    }

    static void close(OkHttpClient http) {
        http.dispatcher().cancelAll();
        http.connectionPool().evictAll();
        http.dispatcher().executorService().shutdownNow();
    }

    static final class StreamFailure extends IOException {
        final String cause;
        StreamFailure(String cause) { super(cause); this.cause = cause; }
    }

    @Override public Request request(Map<String, Object> payload, String streamId) throws IOException {
        if (!(payload.get("messages") instanceof List<?> messages) || messages.isEmpty()) {
            throw new IOException("Missing bound chat input");
        }
        String body = Jsons.toJson(Map.of("model", model, "stream", true, "messages", messages));
        var request = new Request.Builder().url(endpoint.toString());
        if (key != null) request.header("Authorization", "Bearer " + key);
        return request.header("Accept", "text/event-stream").header("X-Stream-Id", streamId)
                .post(ModelProvider.once(body)).build();
    }

    @Override public void read(Response response, SseDataReader.Sink sink) throws IOException {
        if (response.code() != 200) throw new StreamFailure("http_status");
        MediaType type = response.body().contentType();
        if (type == null || !type.type().equals("text") || !type.subtype().equals("event-stream")) {
            throw new StreamFailure("invalid_sse");
        }
        boolean[] complete = {false};
        SseDataReader.read(response.body().byteStream(), event -> {
            if (complete[0]) throw new StreamFailure("invalid_sse");
            if (event.equals("[DONE]")) { complete[0] = true; return; }
            Map<String, Object> record;
            try { record = Jsons.parseObject(event); }
            catch (IllegalArgumentException invalid) { throw new StreamFailure("invalid_sse"); }
            if (!(record.get("choices") instanceof List<?> choices) || choices.size() != 1
                    || !(choices.get(0) instanceof Map<?, ?> choice) || !(choice.get("delta") instanceof Map<?, ?> delta)) {
                throw new StreamFailure("invalid_sse");
            }
            Object content = delta.get("content");
            if (content instanceof String text) {
                if (!text.isEmpty()) sink.accept(text);
            } else if (content != null) throw new StreamFailure("invalid_sse");
        });
        if (!complete[0]) throw new StreamFailure("upstream_eof");
    }
}
