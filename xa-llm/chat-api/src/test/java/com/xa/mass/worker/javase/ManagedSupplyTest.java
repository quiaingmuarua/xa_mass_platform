package com.xa.mass.worker.javase;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.xa.mass.worker.javase.ManagedBuiltInChatHost.Operation.*;
import static com.xa.mass.worker.javase.ManagedBuiltInChatHost.UpstreamAccess.*;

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
        return open(network());
    }

    private ManagedBuiltInChatHost open(ManagedOrigin origin) {
        var resources = ChatResources.declare("actual", List.of(
                new ChatResources.Declaration("actual", false, null)), 32, 64, 60000);
        return new ManagedBuiltInChatHost(resources, HOST, dir().toString(), null, new OfficialQuotas(null), origin);
    }

    static ManagedOrigin network() {
        return new ManagedOrigin(ManagedBuiltInChatHost.UpstreamAccess.PUBLIC_ONLY,
                ignored -> List.of(InetAddress.getByName("93.184.216.34")));
    }

    @Test void privateAdmissionBindsTheActualConnectionToTheCheckedNetwork() throws Exception {
        var ip = InetAddress.getByName("172.20.0.7");
        var publicIp = InetAddress.getByName("93.184.216.34");
        var answers = new java.util.concurrent.atomic.AtomicReference<>(List.of(ip));
        okhttp3.Dns dns = name -> answers.get();
        var lan = new ManagedOrigin(PRIVATE, dns);
        var http = new ManagedOrigin(PRIVATE_HTTP, dns);
        URI service = URI.create("http://model-gateway:8888/prefix/v1/messages");
        assertThatThrownBy(() -> network().check(service, true)).hasMessageContaining("private_disabled");
        assertThatThrownBy(() -> lan.check(service, true)).hasMessageContaining("private_http_disabled");
        lan.check(URI.create("https://model-gateway:8888/v1/messages"), true);
        for (var name : List.of("127.0.0.1", "[::1]")) lan.check(URI.create("http://" + name + ":8000/v1/messages"), true);
        for (var name : List.of("10.0.0.7", "192.168.3.7", "[fd12::a]")) http.check(URI.create("http://" + name + "/v1/messages"), true);
        for (var name : List.of("198.18.0.3", "198.19.1.1", "0.0.0.0", "1.1.1.1", "100.100.100.200", "224.0.0.1",
                "169.254.169.254", "127.1", "0177.0.0.1", "0x7f000001", "2130706433", "[fd00:ec2::254]", "[::]",
                "[::ffff:169.254.169.254]", "[fe80::1]", "[ff02::1]", "admin@model-gateway")) {
            assertThatThrownBy(() -> http.check(URI.create("http://" + name + "/v1/messages"), true)).as(name)
                    .isInstanceOf(ManagedBuiltInChatHost.Failure.class);
        }
        var client = http.client(service, true);
        try {
            assertThat(client.dns().lookup("model-gateway")).containsExactly(ip);
            answers.set(List.of(ip, publicIp));
            assertThatThrownBy(() -> client.dns().lookup("model-gateway")).hasMessage("address_mixed");
            answers.set(List.of(publicIp));
            assertThatThrownBy(() -> client.dns().lookup("model-gateway")).hasMessage("address_restricted");
            answers.set(List.of(InetAddress.getLoopbackAddress()));
            assertThatThrownBy(() -> client.dns().lookup("model-gateway")).hasMessage("address_restricted");
            var fixed = URI.create("https://api.example.test/v1/messages");
            assertThatThrownBy(() -> http.check(fixed, false)).hasMessageContaining("address_private");
            answers.set(List.of(InetAddress.getByName("198.19.3.1")));
            assertThatThrownBy(() -> http.check(fixed, false)).hasMessageContaining("dns_proxy");
            answers.set(List.of());
            assertThatThrownBy(() -> http.check(fixed, false)).hasMessageContaining("dns_unresolved");
        } finally { MessagesProvider.close(client); }
    }

    @Test void privateReferenceCannotImportQuotaPermissionOrUseFileModeOrForwardCallerKeys() throws Exception {
        var ep = URI.create("https://api.deepseek.com/anthropic/v1/messages");
        var mapping = Map.of("actual","upstream");
        var target = new ApiProviderConfig("a", ep, "bearer", mapping, "internal", 1L, true);
        assertThat(QuotaSettings.preset(target)).isNull();
        var none = new ApiProviderConfig("a", ep, "none", mapping, "internal", 1L, true);
        var provider = new MessagesProvider(List.of("actual"), none, null, HOST, "one", "self-hosted");
        var request = provider.request(Map.of("messagesBody","{\"model\":\"actual\",\"messages\":[]}",
                "headers",Map.of("authorization",SECRET,"x-api-key",SECRET)), "turn");
        assertThat(request.header("x-api-key")).isNull();
        assertThat(request.header("Authorization")).isNull();
        assertThatThrownBy(() -> new MessagesProvider(List.of("actual"), none, SECRET, HOST, "one", "self-hosted"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ApiProviderConfig.read(Map.of("apiProviders", Map.of("a",Map.of(
                "addressMode","host","endpoint",ep.toString(),"authentication","none",
                "modelMapping",mapping,"definitionId","internal","definitionRevision",1L)))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void localAdoptionAndPolicyRestoreAreScopedToEachAccount() throws Exception {
        var resources = ChatResources.declare("actual", List.of(
                new ChatResources.Declaration("actual", false, null)), 32, 64, 60000);
        var local = new ManagedOrigin(PRIVATE, network().dns());
        var routes = mock(BuiltInWorkerHost.Routes.class);
        when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        doAnswer(call -> { call.<Runnable>getArgument(1).run(); return null; }).when(routes).install(any(), any());
        String endpoint = "http://127.0.0.1:8123/v1/messages";
        try (var ignored = new ManagedSupplyStore(dir(), HOST, EMPTY.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {}
        try (var defs = new SupplyDefinitions(root.resolve("definitions")); var host = open(local)) {
            host.started(routes);
            defs.change(SupplyDefinitions.Kind.MAKER,Map.of("id","maker","displayName","Maker","revision",0L,"operation","create"));
            defs.change(SupplyDefinitions.Kind.MODEL, Map.of("modelProvider","maker","id", "actual", "revision", 1L, "operation", "create"));
            defs.change(SupplyDefinitions.Kind.CHANNEL, Map.of("id","svc","displayName","Internal",
                    "addressMode","host","authentication","none","revision",2L,"operation","create",
                    "modelMapping",Map.of("actual","v/name")));
            var ref = Map.<String,Object>of("id","local","definitionId","svc","definitionRevision",1L,
                    "revision",0L,"endpoint",endpoint);
            var original = Files.readAllBytes(dir().resolve("supply.enc"));
            host.apply(REFERENCE, null, ref, defs);
            assertThat(Files.readAllBytes(dir().resolve("supply.v1.enc"))).isEqualTo(original);
            host.apply(CREATE, null, Map.of("revision",1L,"id","cloud","apiProvider","direct",
                    "apiKey",SECRET,"maxParallel",1L,"models",List.of("actual")));
            assertThatThrownBy(() -> host.apply(CREATE, null, Map.of("revision",2L,"id","local-1","apiProvider","local",
                    "apiKey",SECRET,"maxParallel",1L,"models",List.of("actual")))).isInstanceOf(IllegalArgumentException.class);
            for (var id : List.of("local-1", "local-2")) {
                host.apply(CREATE, null, Map.of("revision",host.view().revision(),"id",id,
                        "apiProvider","local","maxParallel",1L,"models",List.of("actual")));
                assertThat(host.view().providers().get(id).credentialConfigured()).isFalse();
            }
            for (var id : List.of("cloud", "local-1", "local-2"))
                host.apply(ENABLE, id, Map.of("revision",host.view().revision()));
            assertThat(host.view().apiProviders().get("local").endpoint()).isEqualTo(endpoint);
            assertThat(host.view().upstreamAccess()).isEqualTo("private");
            verify(routes, times(3)).install(any(), any());
        }
        try (var host = open()) {
            host.started(routes);
            assertThat(host.view().available()).isTrue();
            verify(routes, times(4)).install(any(), any());
            var denied = host.view().providers().get("local-1");
            assertThat(denied.enabled()).isTrue();
            assertThat(denied.restriction()).isEqualTo("private_disabled");
            assertThatThrownBy(() -> host.apply(ENABLE, "local-1", Map.of("revision",host.view().revision())))
                    .hasMessageContaining("private_disabled");
            host.apply(DISABLE, "local-2", Map.of("revision",host.view().revision()));
        }
        try (var host = open(local)) {
            host.started(routes);
            verify(routes, times(6)).install(any(), any());
            assertThat(host.view().providers().get("local-2").enabled()).isFalse();
            assertThat(host.view().providers().get("local-1").restriction()).isNull();
            assertThat(host.view().apiProviders().get("local").endpoint()).isEqualTo(endpoint);
        }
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
        var r = ChatResources.declare("actual", List.of(new ChatResources.Declaration("actual", false,
                List.of("alias"))), 32, 64, 60000);
        var path = root.resolve("definitions");
        var routes = mock(BuiltInWorkerHost.Routes.class);
        when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        try (var ignored = new ManagedSupplyStore(dir(), HOST, EMPTY.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {}
        try (var defs = new SupplyDefinitions(path); var host = open()) {
            host.started(routes);
            var model = SupplyDefinitions.Kind.MODEL;
            var channel = SupplyDefinitions.Kind.CHANNEL;
            defs.change(SupplyDefinitions.Kind.MAKER,Map.of("id","maker","displayName","Maker","revision",0L,"operation","create"));
            for (String id : List.of("actual", "future", "pro"))
                defs.change(model, Map.of("modelProvider","maker","aliases",id.equals("actual")?List.of("alias"):List.of(),"id", id, "revision", defs.read().revision(), "operation", "create"));
            assertThatThrownBy(() -> defs.change(model, Map.of("modelProvider","maker","id", "alias", "revision", 4L, "operation", "create")))
                    .hasMessageContaining("alias_conflict");
            var input = new java.util.HashMap<>(Map.<String,Object>of("displayName", "Gateway", "operation", "create",
                    "id", "global", "addressMode", "fixed", "authentication", "bearer", "revision", 4L,
                    "endpoint", "https://managed.example.test/v1/messages",
                    "modelMapping", Map.of("actual", "v/name", "future", "v/future")));
            defs.change(channel, input);
            assertThatThrownBy(() -> defs.change(channel, input)).hasMessageContaining("revision_conflict");
            for (long i = 0; i < 2; i++) host.apply(CREATE, null, Map.of("revision", i, "id", "p"+i,
                    "apiProvider", "direct", "apiKey", SECRET+i, "maxParallel", 2L, "models", List.of("actual")));
            host.apply(LINK, "direct", Map.of("definitionId", "global", "revision", 2L, "definitionRevision", 1L), defs);
            input.put("operation", "update");
            input.put("revision", 5L);
            input.put("displayName", "New name");
            assertThat(defs.change(channel, input).apiProviders().get("global").definitionRevision()).isOne();
            input.put("revision", 6L);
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
        try (var defs = new SupplyDefinitions(path); var host = open()) {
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
