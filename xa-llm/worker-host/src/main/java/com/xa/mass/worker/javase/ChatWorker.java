package com.xa.mass.worker.javase;

import com.xa.mass.worker.runtime.WorkerGatewayCredential;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Chat Worker Host. The private model credentials never enter Worker registration or a Task. */
public final class ChatWorker implements StreamingWorker.Upstream {
    static final String EVENT = "extension.worker.chat.turn";
    static final Set<String> PROVIDERS = Set.of("preview-fixture", "preview-local", "provider-a", "provider-b");
    private final URI endpoint;
    private final String model;
    private final String key;
    private final String providerId;
    private final WorkerGatewayCredential gatewayCredential;

    ChatWorker(Path config, Map<String, Object> settings) {
        this(endpoint(required(settings, "endpoint")), required(settings, "model"), required(settings, "apiKey"),
                settings.containsKey("providerId") ? required(settings, "providerId") : null,
                settings.containsKey("gatewayCredentialFile")
                        ? readGatewayCredential(config, required(settings, "gatewayCredentialFile")) : null);
        if (settings.containsKey("providerAccessKeyFile"))
            throw new IllegalArgumentException("Provider access requires the --config Host entry");
    }

    ChatWorker(URI endpoint, String model, String key, String providerId, WorkerGatewayCredential credential) {
        this.endpoint = endpoint;
        this.model = model;
        this.key = key;
        this.providerId = providerId;
        this.gatewayCredential = credential;
        if (providerId != null && !PROVIDERS.contains(providerId)) {
            throw new IllegalArgumentException("Invalid Chat Provider identifier");
        }
    }

    static URI endpoint(String value) {
        if (!value.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}/v1/chat/completions"))
            throw new IllegalArgumentException("Expected the loopback Chat completions endpoint");
        var uri = URI.create(value);
        if (uri.getPort() < 1 || uri.getPort() > 65535) throw new IllegalArgumentException("Invalid Provider port");
        return uri;
    }

    static WorkerGatewayCredential readGatewayCredential(Path config, String configuredPath) {
        try {
            Path file = config.toAbsolutePath().getParent().resolve(configuredPath).normalize();
            if (!Files.isRegularFile(file)) throw new IOException();
            byte[] bytes;
            try (var input = Files.newInputStream(file)) {
                bytes = input.readNBytes(65_537);
            }
            if (bytes.length > 65_536) throw new IOException();
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var fields = ChatHostConfig.object(json);
            if (!fields.keySet().equals(Set.of("keyId", "secret"))) throw new IllegalArgumentException();
            return WorkerGatewayCredential.of(required(fields, "keyId"), required(fields, "secret"));
        } catch (IOException | RuntimeException invalid) {
            // Filesystem and parser causes can include secret material.
            throw new IllegalArgumentException("gatewayCredentialFile must contain valid UTF-8 keyId and secret strings");
        }
    }

    private static String required(Map<String, Object> input, String name) {
        if (!(input.get(name) instanceof String value) || value.isBlank()) {
            throw new IllegalArgumentException("Missing Worker setting: " + name);
        }
        return value;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("Expected Runtime, client key, private config and ready file");
        var config = Path.of(args[2]);
        var upstream = new ChatWorker(config, Jsons.parseObject(Files.readString(config)));
        StreamingWorker.run(URI.create(args[0]), "chat-workers", args[1], Path.of(args[3]), upstream);
    }

    @Override public String event() { return EVENT; }
    @Override public Map<String, String> properties() { return Map.of("chat.model", model); }
    @Override public String providerId() { return providerId; }
    @Override public WorkerGatewayCredential gatewayCredential() { return gatewayCredential; }

    @Override public Request request(Map<String, Object> payload, String streamId) throws IOException {
        if (!(payload.get("messages") instanceof List<?> messages) || messages.isEmpty()) {
            throw new IOException("Missing bound chat input");
        }
        String body = Jsons.toJson(Map.of("model", model, "stream", true, "messages", messages));
        var request = new Request.Builder().url(endpoint.toString());
        if (key != null) request.header("Authorization", "Bearer " + key);
        return request.header("Accept", "text/event-stream").header("X-Stream-Id", streamId)
                .post(RequestBody.create(body, MediaType.get("application/json; charset=utf-8"))).build();
    }

    @Override public void read(Response response, SseDataReader.Sink sink) throws IOException {
        boolean[] complete = {false};
        SseDataReader.read(response.body().byteStream(), event -> {
            if (complete[0]) throw new StreamingWorker.StreamFailure("invalid_sse");
            if (event.equals("[DONE]")) { complete[0] = true; return; }
            Map<String, Object> record;
            try { record = Jsons.parseObject(event); }
            catch (IllegalArgumentException invalid) { throw new StreamingWorker.StreamFailure("invalid_sse"); }
            if (!(record.get("choices") instanceof List<?> choices) || choices.size() != 1
                    || !(choices.get(0) instanceof Map<?, ?> choice) || !(choice.get("delta") instanceof Map<?, ?> delta)) {
                throw new StreamingWorker.StreamFailure("invalid_sse");
            }
            Object content = delta.get("content");
            if (content instanceof String text) {
                if (!text.isEmpty()) sink.accept(text);
            } else if (content != null) throw new StreamingWorker.StreamFailure("invalid_sse");
        });
        if (!complete[0]) throw new StreamingWorker.StreamFailure("upstream_eof");
    }
}
