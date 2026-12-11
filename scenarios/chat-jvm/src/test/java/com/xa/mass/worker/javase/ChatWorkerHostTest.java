package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.workerdelivery.json.Jsons;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
