package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerGatewayCredential;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import okhttp3.OkHttpClient;

/** Shared SDK assembly and the original four-argument launcher. */
public final class ChatWorker {
    static final TextMessageReconnectPolicy RECONNECT_POLICY = TextMessageReconnectPolicy.stepped(
            100, 5, Duration.ofMillis(500), Duration.ofSeconds(10));

    static WorkerConnectionOptions options(WorkerGatewayCredential credential) {
        var options = WorkerConnectionOptions.of(Duration.ofSeconds(5), RECONNECT_POLICY);
        return credential == null ? options : options.withGatewayCredential(credential);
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
            var fields = ProviderConfig.object(json);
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
        var settings = ProviderConfig.object(Files.readString(config));
        if (settings.containsKey("providerAccessKeyFile")) {
            throw new IllegalArgumentException("Provider access requires the --config Host entry");
        }
        var credential = settings.containsKey("gatewayCredentialFile")
                ? readGatewayCredential(config, required(settings, "gatewayCredentialFile")) : null;
        var runtime = URI.create(args[0]);
        ChatHostConfig.validateRuntime(runtime, credential);
        var endpoint = URI.create(required(settings, "endpoint"));
        if ("https".equals(endpoint.getScheme())) {
            throw new IllegalArgumentException("Remote Messages providers require --config with apiKeyFile and authentication");
        }
        var models = ProviderConfig.models(List.of(required(settings, "model")));
        var provider = new MessagesProvider(models, endpoint, "bearer", required(settings, "apiKey"));
        var http = MessagesProvider.http();
        var handler = new ChatStreamingHandler(provider, http, new ChatStreamingHandler.Calls());
        try (var worker = JavaWorker.createStreaming(runtime, "chat-workers", args[1],
                () -> provider.properties(args[1], 1), handler.definition(), options(credential))) {
            ChatWorkerHost.runReplica(worker, (id, state) -> {
                if ("socket_open".equals(state)) ChatWorkerHost.atomicJson(
                        Path.of(args[3]), Map.of("workerId", id, "clientKey", args[1]));
            }, RECONNECT_POLICY);
        } finally {
            MessagesProvider.close(http);
        }
    }
}
