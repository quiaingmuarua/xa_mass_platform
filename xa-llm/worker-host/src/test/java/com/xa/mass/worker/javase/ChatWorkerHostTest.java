package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.workerdelivery.json.Jsons;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ChatWorkerHostTest {
    @TempDir Path directory;
    Map<String,Object> small() {
        return new LinkedHashMap<>(Map.of("model", "qwen3-0.6b", "maxParallel", 2,
                "endpoint", "http://127.0.0.1:8080/v1/chat/completions"));
    }
    String config(Map<String,?> providers) {
        return Jsons.toJson(Map.of("runtimeApiBaseUrl","http://127.0.0.1:18500","statusFile","status.json",
                "hostKey","test-host","providers",providers));
    }
    ChatHostConfig read(String text) throws Exception {
        Path config = directory.resolve("worker.json");
        Files.writeString(config, text);
        return ChatHostConfig.read(config);
    }

    private Map<String, Object> remote() {
        return new HashMap<>(Map.of("runtimeApiBaseUrl", "https://worker.example", "statusFile", "status.json",
                "hostKey", "test-host", "providers", Map.of("provider-a", small()), "providerAccessKeyFile", "provider.key"));
    }

    @Test void providerKeyIsCapturedOnceAndOnlyUsedForRuntimeConnections() throws Exception {
        var source = directory.resolve("provider.key");
        var payload = Map.<String,Object>of("messages",List.of(Map.of("role","user","content","hi")));
        String key = "xak_provider_fixture";
        for (String ending : List.of("", "\n", "\r\n")) {
            Files.writeString(source, key + ending);
            var config = read(Jsons.toJson(remote()));
            assertEquals("provider", config.authenticationMode());
            Files.writeString(source, "xak_replacement");
            for (var replica : config.replicas()) {
                var upstream = replica.upstream();
                var credential = upstream.gatewayCredential();
                var request = StreamingWorker.socketRequest(config.runtime(), URI.create("wss://worker.example/ws"), credential);
                assertEquals("Bearer " + key, request.header("Authorization"));
                assertThrows(IllegalArgumentException.class, () -> StreamingWorker.socketRequest(config.runtime(),
                        URI.create("wss://worker.example:9443/ws"), credential));
                assertNull(upstream.request(payload, "turn").header("Authorization"));
                assertFalse(upstream.properties().toString().contains(key));
                assertFalse(config.toString().contains(key));
            }
        }
        var config = remote();
        var provider = small();
        provider.put("apiKeys", "model-only");
        config.put("providers", Map.of("provider-a", provider));
        var upstream = read(Jsons.toJson(config)).replicas().getFirst().upstream();
        assertEquals("Bearer model-only", upstream.request(payload, "turn").header("Authorization"));
        assertEquals("Bearer xak_replacement", upstream.gatewayCredential().authorizationHeader());
    }

    @Test void rejectsBadFilesAndNeverDowngradesProviderMode() throws Exception {
        var source = directory.resolve("provider.key");
        assertThrows(IllegalArgumentException.class, () -> read(Jsons.toJson(remote())));
        for (String bad : List.of("", "not-an-access-key", "xak_secret_123\nxak_secret_222",
                " xak_secret_123", "xak_secret_123\n\n", "xak_secret_123 ", "xak_" + "a".repeat(129))) {
            Files.writeString(source, bad);
            var failure = assertThrows(IllegalArgumentException.class, () -> read(Jsons.toJson(remote())));
            assertFalse(failure.toString().contains("secret"));
            assertNull(failure.getCause());
        }
        Files.write(source, new byte[]{(byte) 0xff});
        assertThrows(IllegalArgumentException.class, () -> read(Jsons.toJson(remote())));
        Files.writeString(source, "xak_secret_123");
        for (var invalid : Map.of("gatewayCredentialFile", "other.json", "statusFile", "./provider.key",
                "runtimeApiBaseUrl", "http://127.0.0.1:18500").entrySet()) {
            var config = remote();
            config.put(invalid.getKey(), invalid.getValue());
            assertThrows(IllegalArgumentException.class, () -> read(Jsons.toJson(config)));
        }
        assertEquals("xak_secret_123", Files.readString(source));
        assertFalse(Files.exists(directory.resolve("status.json")));
    }
    @Test void identitiesAndCredentialHeadersArePerReplica() throws Exception {
        var p = small();
        var payload = Map.<String,Object>of("messages",List.of(Map.of("role","user","content","hi")));
        var replicas = read(config(Map.of("provider-a",p))).replicas();
        assertEquals(List.of("test-host/provider-a/1", "test-host/provider-a/2"),
                replicas.stream().map(ChatHostConfig.Replica::clientKey).toList());
        assertNull(replicas.getFirst().upstream().request(payload,"s").header("Authorization"));
        p.put("clientWorkerKeys",List.of("preview-chat-alpha","preview-chat-beta"));
        p.put("apiKeys",List.of("first","second"));
        replicas = read(config(Map.of("provider-a",p))).replicas();
        assertEquals("preview-chat-alpha",replicas.getFirst().clientKey());
        assertEquals("Bearer second",replicas.getLast().upstream().request(payload,"s").header("Authorization"));
        p.put("apiKeys","shared"); p.put("awaitHealth",false);
        replicas = read(config(Map.of("provider-a",p))).replicas();
        assertNull(replicas.getFirst().health());
        assertEquals("Bearer shared",replicas.getFirst().upstream().request(payload,"s").header("Authorization"));
    }
    @Test void invalidInputFailsBeforeStatusOrNetwork() {
        var base = config(Map.of("provider-a",small()));
        for (String bad : List.of(base.replace("\"maxParallel\":2","\"maxParallel\":0"),
                base.replace("\"maxParallel\":2","\"maxParallel\":2147483647"),
                base.replace("\"maxParallel\":2","\"maxParallel\":2,\"maxParallel\":1"),
                base.replace("\"maxParallel\":2","\"maxParallel\":2,\"clientWorkerKeys\":[\"a\",\"a\"]"),
                base.replace("\"maxParallel\":2","\"maxParallel\":2,\"apiKeys\":[\"never-echo\"]"),
                base.replace("127.0.0.1:8080","upstream.example:8080"),base.replace("18500","70000"),
                base.replace("127.0.0.1:18500","example.com"), base.replace("status.json","worker.json"))) {
            var failure = assertThrows(IllegalArgumentException.class,() -> read(bad));
            assertFalse(failure.getMessage().contains("never-echo"));
        }
        assertFalse(Files.exists(directory.resolve("status.json")));
    }
    @Test void explicitCooldownAndStableConnectionsHaveIndependentRetryAccounting() throws Exception {
        var calls = new AtomicInteger();
        var states = new ArrayList<String>();
        long[] deadline = {0};
        var policy = TextMessageReconnectPolicy.of(2, Duration.ofMillis(1),Duration.ofMillis(10));
        ChatWorkerHost.supervise(observer -> switch (calls.incrementAndGet()) {
            case 1 -> new StreamingWorker.End(0, null);
            case 2 -> { deadline[0] = System.currentTimeMillis() + 40; yield new StreamingWorker.End(0,deadline[0]); }
            case 3 -> { assertTrue(System.currentTimeMillis() >= deadline[0]); yield new StreamingWorker.End(20_000_000,null); }
            default -> throw new java.io.IOException();
        }, (id, state) -> states.add(state), policy);
        assertEquals(4,calls.get());
        assertTrue(states.contains("cooldown"));
        assertEquals("exhausted",states.getLast());
    }

    @Test void aStableSocketClosedForCooldownRestoresTheUnstableAttemptBudget() throws Exception {
        var calls = new AtomicInteger();
        var policy = TextMessageReconnectPolicy.of(2, Duration.ofMillis(1), Duration.ofMillis(10));
        ChatWorkerHost.supervise(observer -> calls.incrementAndGet() == 2
                ? new StreamingWorker.End(20_000_000, System.currentTimeMillis())
                : new StreamingWorker.End(0, null), (id, state) -> {}, policy);
        assertEquals(4, calls.get());
    }
}
