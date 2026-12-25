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
import com.xa.mass.worker.runtime.WorkerLifecycle;
import static org.junit.jupiter.api.Assertions.*;

class ChatWorkerHostTest {
    @TempDir Path directory;
    Map<String,Object> small() {
        return new LinkedHashMap<>(Map.of("models", List.of("qwen3-0.6b"), "maxParallel", 2,
                "endpoint", "http://127.0.0.1:8080/v1/messages"));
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

    @Test void offlineCheckAcceptsFullNamesAndDoesNotTouchStatusOrExposePrivateSettings() throws Exception {
        var p = small();
        p.put("models", List.of("google/models/gemini-flash-latest", "single"));
        p.put("awaitHealth", true);
        p.put("apiKeys", "never-echo");
        var config = read(config(Map.of("remote", p)));
        var summary = Jsons.toJson(config.summary());
        assertTrue(summary.contains("google/models/gemini-flash-latest"));
        assertTrue(summary.contains("\"maxParallel\":2"));
        assertFalse(summary.contains("never-echo") || summary.contains("127.0.0.1"));
        ChatWorkerHost.main(new String[]{"--config", directory.resolve("worker.json").toString(), "--check"});
        assertFalse(Files.exists(config.status()));
        for (String bad : List.of("/x", "x/", "x//y", "x/.", "../x", ".", "a/../b", "x?y", "x#y",
                "x\ny", "x\\y", "a".repeat(129))) {
            assertThrows(IllegalArgumentException.class, () -> ProviderConfig.models(List.of(bad)));
        }
    }

    @Test void capacityAndIdentityAreIndependentOfModelMembership() throws Exception {
        var p = small();
        var original = read(config(Map.of("a", p))).replicas();
        p.put("models", List.of("b", "a"));
        var shared = read(config(Map.of("a", p))).replicas();
        assertEquals(original.stream().map(ChatHostConfig.Replica::clientKey).toList(),
                shared.stream().map(ChatHostConfig.Replica::clientKey).toList());
        for (var replica : shared) {
            assertEquals(List.of("a", "b"), replica.upstream().models());
            for (String model : List.of("a", "b", "c")) {
                var input = Map.<String,Object>of("headers", Map.of(), "messagesBody", Jsons.toJson(Map.of("model", model)));
                if (model.equals("c")) assertThrows(java.io.IOException.class, () -> replica.upstream().request(input, "s"));
                else assertTrue(replica.upstream().request(input, "s").body().isOneShot());
            }
        }
        p.put("models", List.of("a", "b"));
        p.put("maxParallel", 3);
        var expanded = read(config(Map.of("a", p))).replicas();
        assertEquals(List.of("test-host/a/1", "test-host/a/2", "test-host/a/3"),
                expanded.stream().map(ChatHostConfig.Replica::clientKey).toList());
        assertEquals(shared.getFirst().upstream().models(), expanded.getLast().upstream().models());
        for (Object bad : List.of(List.of(), "a", List.of("a","a"), List.of("bad//id"), List.of(1),
                java.util.stream.IntStream.range(0,101).mapToObj(Integer::toString).toList())) {
            p.put("models", bad);
            assertThrows(IllegalArgumentException.class, () -> read(config(Map.of("a",p))));
        }
        p.remove("models");
        p.put("model", "a");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> read(config(Map.of("a",p))))
                .getMessage().contains("replace model"));
    }

    @Test void nativeMessagesUseOnlyTheLocalCredentialAndTheSelectedModel() throws Exception {
        Files.writeString(directory.resolve("upstream.key"), "secret-native\n");
        var provider = new LinkedHashMap<String, Object>(Map.of(
                "models", List.of("model-1"), "maxParallel", 1, "endpoint", "https://provider.example/abc/v1/messages",
                "authentication", "x-api-key", "apiKeyFile", "upstream.key"));
        var replica = read(config(Map.of("native", provider))).replicas().getFirst();
        assertNull(replica.health());
        assertEquals("test-host/native/1", replica.clientKey());
        var input = new HashMap<String, Object>();
        input.put("headers", Map.of("Authorization", "secret-consumer", "x-api-key", "other", "anthropic-beta", "tools"));
        input.put("messagesBody", "{\"model\":\"model-1\",\"stream\":true}");
        input.put("beta", true);
        var request = replica.upstream().request(input, "turn");
        assertEquals("secret-native", request.header("x-api-key"));
        assertNull(request.header("Authorization"));
        assertEquals("tools", request.header("anthropic-beta"));
        assertTrue(request.body().isOneShot());
        assertFalse(replica.toString().contains("secret-native"));
        input.put("messagesBody", "{\"model\":\"other\"}");
        assertThrows(java.io.IOException.class, () -> replica.upstream().request(input, "turn"));
        for (var url : List.of("http://other/v1/messages", "https://user@other/v1/messages",
                "https://other/v1/messages?key=unsafe", "https://other/v1/chat/completions")) {
            provider.put("endpoint", url);
            assertThrows(IllegalArgumentException.class, () -> read(config(Map.of("native", provider))));
        }
    }

    @Test void legacyEntrypointCannotSupplyRemoteCredentialsAndOldSettingsRequireMigration() throws Exception {
        var file = directory.resolve("legacy.json");
        Files.writeString(file, Jsons.toJson(Map.of("endpoint", "https://provider.example/v1/messages",
                "model", "remote-model", "apiKey", "never-echo")));
        var error = assertThrows(IllegalArgumentException.class, () -> ChatWorker.main(
                new String[]{"http://127.0.0.1:18500", "legacy", file.toString(), directory.resolve("ready").toString()}));
        assertTrue(error.getMessage().contains("apiKeyFile"));
        assertFalse(error.getMessage().contains("never-echo"));
        var provider = small();
        provider.put("endpoint", "http://127.0.0.1:8080/v1/chat/completions");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> read(config(Map.of("a", provider))))
                .getMessage().contains("/v1/messages"));
        provider.put("protocol", "messages");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> read(config(Map.of("a", provider))))
                .getMessage().contains("remove protocol"));
    }

    private Map<String, Object> remote() {
        return new HashMap<>(Map.of("runtimeApiBaseUrl", "https://worker.example", "statusFile", "status.json",
                "hostKey", "test-host", "providers", Map.of("provider-a", small()), "providerAccessKeyFile", "provider.key"));
    }

    @Test void providerKeyIsCapturedOnceAndOnlyUsedForRuntimeConnections() throws Exception {
        var source = directory.resolve("provider.key");
        var payload = Map.<String,Object>of("messagesBody","{\"model\":\"qwen3-0.6b\"}", "headers",Map.of());
        String key = "xak_provider_fixture";
        for (String ending : List.of("", "\n", "\r\n")) {
            Files.writeString(source, key + ending);
            var config = read(Jsons.toJson(remote()));
            assertEquals("provider", config.authenticationMode());
            Files.writeString(source, "xak_replacement");
            for (var replica : config.replicas()) {
                var upstream = replica.upstream();
                var credential = config.credential();
                assertEquals("Bearer " + key, credential.authorizationHeader());
                assertThrows(IllegalArgumentException.class, () -> credential.validateEndpointUri(
                        config.runtime(), URI.create("wss://worker.example:9443/ws")));
                assertNull(upstream.request(payload, "turn").header("Authorization"));
                assertFalse(upstream.toString().contains(key));
                assertFalse(config.toString().contains(key));
            }
        }
        var config = remote();
        var provider = small();
        provider.put("apiKeys", "model-only");
        config.put("providers", Map.of("provider-a", provider));
        var parsed = read(Jsons.toJson(config));
        var upstream = parsed.replicas().getFirst().upstream();
        assertEquals("Bearer model-only", upstream.request(payload, "turn").header("Authorization"));
        assertEquals("Bearer xak_replacement", parsed.credential().authorizationHeader());
    }

    @Test void approvalReviewIsExplicitAndOmitsDestinationsAndSecrets() throws Exception {
        Files.writeString(directory.resolve("provider.key"), "xak_secret_123");
        var config = remote();
        var path = directory.resolve("worker.json");
        Files.writeString(path, Jsons.toJson(config));
        assertThrows(IllegalArgumentException.class, () -> ChatHostConfig.review(path));
        assertThrows(IllegalArgumentException.class, () -> ChatHostConfig.launch(path));
        config.put("requireQualifiedChannels", true);
        assertThrows(IllegalArgumentException.class, () -> read(Jsons.toJson(config)));
        var instance = small();
        var endpoint = instance.remove("endpoint");
        instance.put("apiProvider", "local");
        config.put("providers", Map.of("p1", instance));
        config.put("apiProviders", Map.of("local", Map.of("definitionId", "local-models",
                "definitionRevision", 2, "addressMode", "host", "authentication", "none",
                "endpoint", endpoint, "modelMapping", Map.of("qwen3-0.6b", "qwen"))));
        var parsed = read(Jsons.toJson(config));
        var review = new com.google.gson.Gson().toJson(ChatHostConfig.review(path));
        assertTrue(review.contains("fingerprint") && review.contains("local-models"));
        assertFalse(review.contains("127.0.0.1") || review.contains("secret_123") || review.contains("provider.key"));
        assertFalse(new com.google.gson.Gson().toJson(parsed.supply()).contains("fingerprint"));
        assertFalse(Files.exists(parsed.status()));
        instance.put("apiKeys", "unsupported");
        assertThrows(IllegalArgumentException.class, () -> read(Jsons.toJson(config)));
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
        var payload = Map.<String,Object>of("messagesBody","{\"model\":\"qwen3-0.6b\"}", "headers",Map.of());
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

    @Test void batchPrepareAndWebSocketUseFiveFailureStepsAndStopAtOneHundred() throws Exception {
        var config = read(config(Map.of("first", small())));
        var slot = new ManagedChatHost.Slot(config.replicas().getFirst());
        var policy = ChatWorker.options(config.credential()).reconnectPolicy();
        assertEquals(100, policy.maxUnstableAttempts());
        assertEquals(Duration.ofSeconds(10), policy.stableConnectionDuration());

        long now = 0;
        for (int failure = 1; failure < 100; failure++) {
            slot.unavailable(now);
            assertFalse(slot.terminal);
            long delay = 500L * Math.ceilDiv(failure, 5);
            assertEquals(delay, policy.reconnectDelayMillis(failure));
            assertEquals(now + delay, slot.retryAt);
            now = slot.retryAt;
        }
        assertEquals(515_000, now);
        slot.unavailable(now);
        assertTrue(slot.terminal);
        assertEquals("exhausted", slot.state);
    }

    @Test void managedCooldownAndRejectionAreReplicaLocal() throws Exception {
        var config = read(config(Map.of("first", small())));
        var waiting = new ManagedChatHost.Slot(config.replicas().getFirst());
        var rejected = new ManagedChatHost.Slot(config.replicas().getLast());
        waiting.unavailable(1);
        waiting.observe(new WorkerLifecycle.Snapshot(WorkerLifecycle.State.STOPPED, "w1", null, null,
                WorkerLifecycle.StopReason.COOLDOWN, 5000L), 20);
        rejected.observe(new WorkerLifecycle.Snapshot(WorkerLifecycle.State.STOPPED, null, null, null,
                WorkerLifecycle.StopReason.REJECTED, null), 20);
        assertTrue(rejected.terminal);
        assertEquals("rejected", rejected.state);
        assertFalse(waiting.terminal);
        assertEquals("cooldown", waiting.state);
        assertEquals(5000, waiting.retryAt);
        assertEquals(1, waiting.failures);
        assertEquals("w1", waiting.row().get("workerId"));
    }

    @Test void cooldownHasNoPrepareRetryCostAndRejectionDoesNotLoop() throws Exception {
        var states = new ArrayList<String>();
        var policy = TextMessageReconnectPolicy.of(2, Duration.ofMillis(1), Duration.ofMillis(10));
        var worker = new Starts(WorkerLifecycle.StopReason.UNAVAILABLE, WorkerLifecycle.StopReason.COOLDOWN,
                WorkerLifecycle.StopReason.UNAVAILABLE);
        ChatWorkerHost.runReplica(worker, (id, state) -> states.add(state), policy);
        assertEquals(3, worker.starts);
        assertTrue(states.contains("cooldown"));
        assertEquals("exhausted", states.getLast());
        var rejected = new Starts(WorkerLifecycle.StopReason.REJECTED);
        ChatWorkerHost.runReplica(rejected, (id, state) -> states.add(state), policy);
        assertEquals("rejected", states.getLast());
        assertEquals(1, rejected.starts);
    }

    private static final class Starts implements WorkerLifecycle {
        final StopReason[] reasons;
        int starts;
        Listener listener;
        Snapshot current;
        Long until;

        Starts(StopReason... reasons) { this.reasons = reasons; }
        @Override public void start() {
            if (until != null) assertTrue(System.currentTimeMillis() >= until);
            StopReason reason = reasons[starts++];
            until = reason == StopReason.COOLDOWN ? System.currentTimeMillis() + 40 : null;
            current = new Snapshot(State.STOPPED, null, null, null, reason, until);
            listener.onSnapshot(current);
        }
        @Override public Snapshot snapshot() { return current; }
        @Override public void addListener(Listener listener) { this.listener = listener; }
        @Override public void removeListener(Listener listener) { this.listener = null; }
        @Override public void stop() {}
        @Override public void close() {}
    }
}
