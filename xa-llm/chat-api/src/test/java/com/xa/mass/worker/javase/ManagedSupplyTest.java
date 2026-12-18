package com.xa.mass.worker.javase;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.xa.mass.worker.javase.ManagedBuiltInChatHost.Operation.*;

import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkerHost;
import com.xa.mass.shortsse.ChatResources;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedSupplyTest {
    @TempDir Path root;
    private static final String HOST = "test";
    private static final String SECRET = "synthetic-test-private-token";
    private static final String EMPTY = """
        {"schemaVersion":1,"hostKey":"test","revision":0,"providers":{},
         "apiProviders":{"direct":{"authentication":"bearer","endpoint":"https://managed.example.test/v1/messages",
         "modelMapping":{"actual":"v/name","future":"v/future"}}}}
        """;

    private Path dir() { return root.resolve("managed"); }

    private ManagedBuiltInChatHost open() {
        var resources = ChatResources.declare("actual", List.of(
                new ChatResources.Declaration("actual", null, false, null)), 32, 64, 60000);
        return new ManagedBuiltInChatHost(resources, HOST, dir().toString());
    }

    @Test void emptyStartupPersistsAcrossProcessAndLosingEitherFileNeverReinitializes() throws Exception {
        try (var first = open(); var second = open()) {
            assertThat(first.view().available()).isTrue();
            assertThat(first.view().providers()).isEmpty();
            assertThat(second.view().available()).isFalse();
        }
        var file = dir().resolve("supply.enc");
        var initial = Files.readAllBytes(file);
        try (var next = open()) { assertThat(next.view().available()).isTrue(); }
        Files.delete(dir().resolve("supply.key"));
        try (var broken = open()) {
            assertThat(broken.view().available()).isFalse();
            assertThatThrownBy(() -> broken.apply(CREATE, null, Map.of("revision", 0L)))
                    .hasMessageContaining("storage_unavailable");
        }
        assertThat(Files.exists(dir().resolve("supply.key"))).isFalse();
        assertThat(Files.readAllBytes(file)).isEqualTo(initial);
    }

    @Test void authenticatedStorageBindsHostAndRejectsCorruptionOrMissingDocument() throws Exception {
        var data = EMPTY.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (var store = new ManagedSupplyStore(dir(), HOST, data)) {
            var original = Files.readAllBytes(dir().resolve("supply.enc"));
            store.write(data);
            assertThat(Files.readAllBytes(dir().resolve("supply.enc"))).isNotEqualTo(original);
            assertThat(store.load()).isEqualTo(data);
        }
        try (var other = new ManagedSupplyStore(dir(), "different", data)) {
            assertThatThrownBy(other::load).isInstanceOf(java.security.GeneralSecurityException.class);
        }
        var file = dir().resolve("supply.enc");
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
        try (var corrupt = open()) { assertThat(corrupt.view().available()).isFalse(); }
        Files.delete(file);
        try (var missing = open()) { assertThat(missing.view().available()).isFalse(); }
        assertThat(file).doesNotExist();
    }

    @Test void busyIsNonMutatingAndDisabledEditsDoNotActivateOrLeakCredentials() throws Exception {
        try (var ignored = new ManagedSupplyStore(dir(), HOST, EMPTY.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {}
        var routes = mock(BuiltInWorkerHost.Routes.class);
        when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        try (var host = open()) {
            host.started(routes);
            assertThatThrownBy(() -> host.apply(CREATE, null, Map.of("revision", 4L, "id", "one")))
                    .hasMessageContaining("revision_conflict");
            host.apply(CREATE, null, Map.of("revision", 0L, "id", "one", "apiProvider", "direct",
                    "apiKey", SECRET, "maxParallel", 200L, "models", List.of("actual", "future")));
            assertThat(host.view().providers().get("one").enabled()).isFalse();
            assertThat(host.effective()).isEmpty();
            assertThat(host.view().toString()).doesNotContain(SECRET, "managed.example.test");
            assertThat(new String(Files.readAllBytes(dir().resolve("supply.enc")),
                    java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(SECRET, "managed.example.test");
            assertThatThrownBy(() -> host.apply(CONFIGURE, "one", Map.of("revision", 1L, "models", List.of("no"))))
                    .isInstanceOf(IllegalArgumentException.class);
            host.apply(CONFIGURE, "one", Map.of("revision", 1L, "maxParallel", 2L));
            verify(routes, never()).install(any(), any());
            doAnswer(call -> { call.<Runnable>getArgument(1).run(); return null; }).when(routes).install(any(), any());
            host.apply(ENABLE, "one", Map.of("revision", 2L));
            when(routes.observe(anyString())).thenReturn(new BuiltInWorkerHost.Observation(2, 1, false));
            assertThatThrownBy(() -> host.apply(CONFIGURE, "one", Map.of("revision", 3L, "maxParallel", 3L)))
                    .hasMessageContaining("busy");
            assertThat(host.view().revision()).isEqualTo(3);
            assertThat(host.view().providers().get("one").maxParallel()).isEqualTo(2);
            assertThat(host.effective().orElseThrow().providers().get("one").models()).containsExactly("actual","future");
        }
        try (var host = open()) {
            host.started(routes);
            verify(routes, times(2)).install(any(), any());
            Files.delete(dir().resolve("supply.key"));
            assertThat(host.view().available()).isFalse();
            verify(routes).withdraw("xa-llm/test/one", false);
        }
    }

    @Test void disjointAdoptionIsOneStoppedSnapshotAndCannotRetargetSecrets() throws Exception {
        var r = ChatResources.declare("actual", List.of(new ChatResources.Declaration("actual", null, false,
                List.of("alias"))), 32, 64, 60000);
        var path = root.resolve("definitions");
        var routes = mock(BuiltInWorkerHost.Routes.class);
        when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        try (var ignored = new ManagedSupplyStore(dir(), HOST, EMPTY.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {}
        try (var defs = new SupplyDefinitions(r, path); var host = open()) {
            host.started(routes);
            var model = SupplyDefinitions.Kind.MODEL;
            var channel = SupplyDefinitions.Kind.CHANNEL;
            for (String id : List.of("actual", "future", "pro"))
                defs.change(model, Map.of("id", id, "revision", defs.read().revision(), "operation", "create"));
            assertThatThrownBy(() -> defs.change(model, Map.of("id", "alias", "revision", 3L, "operation", "create")))
                    .hasMessageContaining("alias_conflict");
            var input = new java.util.HashMap<>(Map.<String,Object>of("displayName", "Gateway", "operation", "create",
                    "id", "global", "addressMode", "fixed", "authentication", "bearer", "revision", 3L,
                    "endpoint", "https://managed.example.test/v1/messages",
                    "modelMapping", Map.of("actual", "v/name", "future", "v/future")));
            defs.change(channel, input);
            assertThatThrownBy(() -> defs.change(channel, input)).hasMessageContaining("revision_conflict");
            for (long i = 0; i < 2; i++) host.apply(CREATE, null, Map.of("revision", i, "id", "p"+i,
                    "apiProvider", "direct", "apiKey", SECRET+i, "maxParallel", 2L, "models", List.of("actual")));
            host.apply(LINK, "direct", Map.of("definitionId", "global", "revision", 2L, "definitionRevision", 1L), defs);
            input.put("operation", "update");
            input.put("revision", 4L);
            input.put("displayName", "New name");
            assertThat(defs.change(channel, input).apiProviders().get("global").definitionRevision()).isOne();
            input.put("revision", 5L);
            input.put("endpoint", "https://different.example.test/v1/messages");
            assertThatThrownBy(() -> defs.change(channel, input)).hasMessageContaining("fixed_target");
            input.put("endpoint", "https://managed.example.test/v1/messages");
            input.put("modelMapping", Map.of("pro", "new/pro"));
            defs.change(channel, input);
            var changes = new java.util.HashMap<>(Map.<String,Object>of("revision", 3L, "definitionId", "global",
                    "currentDefinitionRevision", 1L, "definitionRevision", 2L));
            for (var invalid : List.of(Map.of(), Map.of("p0", List.of("pro")), Map.of("missing", List.of("pro")),
                    Map.of("p0", List.of("pro"), "p1", List.of("actual")))) {
                changes.put("modelsByProvider", invalid);
                assertThatThrownBy(() -> host.apply(ADOPT, "direct", changes, defs)).isInstanceOf(IllegalArgumentException.class);
                assertThat(host.view().revision()).isEqualTo(3);
                assertThat(host.view().providers().get("p0").models()).containsExactly("actual");
            }
            changes.put("modelsByProvider", Map.of("p0", List.of("pro"), "p1", List.of("pro")));
            for (var busy : List.of(new BuiltInWorkerHost.Observation(0, 0, true),
                    new BuiltInWorkerHost.Observation(0, 1, false), new BuiltInWorkerHost.Observation(1, 0, false))) {
                when(routes.observe(anyString())).thenReturn(busy);
                assertThatThrownBy(() -> host.apply(ADOPT, "direct", changes, defs)).hasMessageContaining("busy");
            }
            when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
            host.apply(ADOPT, "direct", changes, defs);
            assertThat(host.view().revision()).isEqualTo(4);
            assertThatThrownBy(() -> host.apply(ADOPT, "direct", changes, defs)).hasMessageContaining("revision_conflict");
            verify(routes, never()).install(any(), any());
        }
        try (var defs = new SupplyDefinitions(r, path); var host = open()) {
            host.started(routes);
            assertThat(defs.read().apiProviders().get("global").definitionRevision()).isEqualTo(2);
            assertThat(host.view().apiProviders().get("direct").definitionRevision()).isEqualTo(2);
            assertThat(host.view().providers().values()).hasSize(2).allSatisfy(p -> {
                assertThat(p.models()).containsExactly("pro");
                assertThat(p.maxParallel()).isEqualTo(2);
                assertThat(p.enabled()).isFalse();
            });
            Files.delete(path.resolve("definitions.key"));
            assertThatThrownBy(defs::read).hasMessageContaining("definitions_unavailable");
            assertThat(defs.presentation().actualModels()).containsKey("pro");
            assertThat(host.view().available()).isTrue();
        }
    }

    @Test void onlyCheckedPublicDestinationsAndNoRedirectsOrProxy() throws Exception {
        var publicIp = InetAddress.getByName("93.184.216.34");
        for (String ip : List.of("127.0.0.1", "10.0.0.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "192.168.0.1",
                "172.16.0.1", "198.18.0.1", "192.0.2.1", "239.1.2.3", "::1", "fe80::1", "fc00::2", "2001:db8::1",
                "64:ff9b::1", "::ffff:127.0.0.1", "ff02::1")) {
            var address = InetAddress.getByName(ip);
            assertThat(ManagedOrigin.publicAddress(address)).as(ip).isFalse();
            assertThatThrownBy(() -> ManagedOrigin.resolve(h -> List.of(publicIp, address), "origin.example"))
                    .isInstanceOf(UnknownHostException.class);
        }
        assertThat(ManagedOrigin.resolve(h -> List.of(publicIp), "origin.example")).containsExactly(publicIp);
        for (var raw : List.of("http://127.0.0.1:1111/v1/messages","https://localhost/v1/messages",
                "https://127.1/v1/messages","https://a.example:444/v1/messages","https://user@a.example/v1/messages",
                "https://a.example/v1/messages?token=private"))
            assertThatThrownBy(() -> ManagedOrigin.validate(URI.create(raw))).isInstanceOf(IllegalArgumentException.class);
        var http = ManagedOrigin.client();
        try {
            assertThat(http.proxy()).isEqualTo(java.net.Proxy.NO_PROXY);
            assertThat(http.followRedirects()).isFalse();
            assertThat(http.retryOnConnectionFailure()).isFalse();
        } finally { MessagesProvider.close(http); }
    }

    @Test void validationRequestIsBoundedOneShotAndNeverReflectsTheCredential() {
        var channels = ApiProviderConfig.read(ProviderConfig.object(EMPTY));
        var provider = ProviderConfig.configured(HOST, "one", Map.of("models", List.of("actual"),
                "apiProvider", "direct", "maxParallel", 1L), channels, 0, SECRET);
        for (int status : List.of(200, 401, 403, 404, 429, 500, 302, 0, -1, -2)) {
            var attempts = new java.util.concurrent.atomic.AtomicInteger();
            var client = ManagedOrigin.client().newBuilder().addInterceptor(chain -> {
                attempts.incrementAndGet();
                var request = chain.request();
                assertThat(request.body().isOneShot()).isTrue();
                assertThat(request.header("Authorization")).isEqualTo("Bearer " + SECRET);
                assertThat(request.tag(String.class)).isEqualTo("v/name");
                var buffer = new okio.Buffer();
                request.body().writeTo(buffer);
                assertThat(ProviderConfig.object(buffer.readUtf8())).containsEntry("max_tokens", 8L)
                        .containsEntry("model", "v/name").doesNotContainKey("stream");
                if (status == 0) throw new java.net.SocketTimeoutException(SECRET);
                var payload = status == -1 ? "x".repeat(65537) : status == -2 ? "invalid " + SECRET :
                        "{\"type\":\"message\",\"stop_reason\":\"end_turn\",\"content\":[],\"model\":\"" + SECRET + "\"}";
                return new okhttp3.Response.Builder().request(request).code(status < 0 ? 200 : status)
                        .protocol(okhttp3.Protocol.HTTP_1_1).message("response").header("content-type", "application/json")
                        .body(okhttp3.ResponseBody.create(payload, okhttp3.MediaType.get("application/json"))).build();
            }).build();
            var result = ManagedBuiltInChatHost.verify(provider, "actual", client);
            assertThat(attempts).hasValue(1);
            assertThat(result.passed()).isEqualTo(status == 200);
            assertThat(result.upstreamModel()).isNull();
            assertThat(result.toString()).doesNotContain(SECRET);
            assertThat(result.result()).isEqualTo(switch (status) {
                case 200 -> "verified";
                case 401, 403 -> "authentication";
                case 404 -> "not_found";
                case 429 -> "rate_limit";
                case 500 -> "upstream";
                case 302 -> "rejected";
                case 0 -> "timeout";
                default -> "invalid_response";
            });
        }
    }
}
