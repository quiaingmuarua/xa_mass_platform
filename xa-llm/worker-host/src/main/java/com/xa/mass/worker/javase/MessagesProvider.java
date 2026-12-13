package com.xa.mass.worker.javase;

import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import okhttp3.Request;
import okhttp3.Response;

/** Only this Host knows the origin and its credential. No client-selected URLs or authentication. */
final class MessagesProvider implements ModelProvider {
    private static final Set<String> FORWARDED = Set.of("anthropic-version", "anthropic-beta",
            "x-claude-code-session-id", "x-opencode-session", "user-agent");
    private final String provider, model, endpoint, authentication, key;

    MessagesProvider(String provider, String model, URI endpoint, String authentication, String key) {
        if (!"https".equals(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                || endpoint.getPort() == 0 || endpoint.getPort() > 65535
                || !endpoint.getRawPath().endsWith("/v1/messages")
                || !Set.of("bearer", "x-api-key").contains(authentication)) {
            throw new IllegalArgumentException("Invalid Messages endpoint or authentication");
        }
        this.provider = provider;
        this.model = model;
        this.endpoint = endpoint.toASCIIString();
        this.authentication = authentication;
        this.key = key;
    }

    @Override public String model() { return model; }
    @Override public String providerId() { return provider; }

    @Override public Request request(Map<String, Object> input, String streamId) throws IOException {
        if (!(input.get("messagesBody") instanceof String body)
                || !(input.get("headers") instanceof Map<?, ?> headers)) throw new IOException("Missing Messages input");
        var payload = Jsons.parseObject(body);
        if (!model.equals(payload.get("model"))) throw new IOException("Incorrect model binding");
        var request = new Request.Builder().url(endpoint + (Boolean.TRUE.equals(input.get("beta")) ? "?beta=true" : ""));
        for (String name : FORWARDED) {
            if (headers.get(name) instanceof String value) request.header(name, value);
        }
        if (authentication.equals("bearer")) request.header("Authorization", "Bearer " + key);
        else request.header("x-api-key", key);
        return request.header("Accept", Boolean.TRUE.equals(payload.get("stream")) ? "text/event-stream" : "application/json")
                .post(ModelProvider.once(body)).build();
    }

    @Override public void read(Response response, SseDataReader.Sink sink) throws IOException {
        boolean stream = "text/event-stream".equals(response.request().header("Accept"));
        var media = response.body().contentType();
        int status = response.code();
        if (status == 200 && (media == null || !(media.type() + "/" + media.subtype()).equals(
                stream ? "text/event-stream" : "application/json"))) throw new IOException("Unexpected Messages response");
        if (status != 200 && (status < 400 || status > 599)) throw new IOException("Unexpected Messages status");

        // Ordered and covered by the same receipt as the body. Never relay arbitrary error text.
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("status", status);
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
