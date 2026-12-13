package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerGatewayCredential;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import okhttp3.OkHttpClient;

/** Shared SDK assembly and the original four-argument launcher. */
public final class ChatWorker {
    static final Set<String> PROVIDERS = Set.of("preview-fixture", "preview-local", "provider-a", "provider-b");

    static JavaWorker create(URI runtime, String key, WorkerGatewayCredential credential,
                             ChatProviderClient provider, OkHttpClient http) {
        var handler = new ChatStreamingHandler(provider, http);
        var stream = WorkerStreamDefinition.extension("chat.turn", WorkerEventParameterResolvers.jsonMap(),
                handler::execute);
        var options = WorkerConnectionOptions.of(Duration.ofSeconds(5), TextMessageReconnectPolicy.defaults());
        if (credential != null) options = options.withGatewayCredential(credential);
        return JavaWorker.createStreaming(runtime, "chat-workers", key,
                () -> Map.of("chat.model", provider.model, "label", key), stream, options);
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
        var settings = ChatHostConfig.object(Files.readString(config));
        if (settings.containsKey("providerAccessKeyFile")) {
            throw new IllegalArgumentException("Provider access requires the --config Host entry");
        }
        var credential = settings.containsKey("gatewayCredentialFile")
                ? readGatewayCredential(config, required(settings, "gatewayCredentialFile")) : null;
        var runtime = URI.create(args[0]);
        ChatHostConfig.validateRuntime(runtime, credential);
        var provider = new ChatProviderClient(endpoint(required(settings, "endpoint")), required(settings, "model"),
                required(settings, "apiKey"), settings.containsKey("providerId") ? required(settings, "providerId") : null);
        var http = ChatProviderClient.http();
        try (var worker = create(runtime, args[1], credential, provider, http)) {
            ChatWorkerHost.runReplica(worker, (id, state) -> {
                if ("socket_open".equals(state)) ChatWorkerHost.atomicJson(
                        Path.of(args[3]), Map.of("workerId", id, "clientKey", args[1]));
            }, TextMessageReconnectPolicy.defaults());
        } finally {
            ChatProviderClient.close(http);
        }
    }
}
