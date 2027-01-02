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
    private LlmTestDatabase fixture;
    private LlmTestDatabase pg() {
        if (fixture==null) fixture = new LlmTestDatabase(root);
        return fixture;
    }
    @org.junit.jupiter.api.AfterEach void closeDatabase() { if (fixture!=null) fixture.close(); }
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
                new ChatResources.Declaration("actual", null)), 32, 64, 60000);
        return pg().host(resources,HOST,pg().consumption(pg().definitions(),null),new OfficialQuotas(null),origin);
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

    @Test void credentialsAreBoundToDeploymentHostAndInstance() throws Exception {
        pg().seed(EMPTY);
        var db = pg().database;
        var routes = mock(BuiltInWorkerHost.Routes.class);
        when(routes.observe(anyString())).thenReturn(BuiltInWorkerHost.Observation.ABSENT);
        try (var host = open()) {
            host.started(routes);
            for (int i=0;i<2;i++) host.apply(CREATE,null,Map.of("revision",(long)i,"id","one"+i,
                    "apiProvider","direct","apiKey",SECRET+i,"maxParallel",1L,"models",List.of("actual")));
        }
        assertThat(pg().count("instance_credentials")).isEqualTo(2);
        var foreign = new InstanceRows(HOST,"other",pg().master);
        assertThatThrownBy(() -> db.inTransaction(foreign::load)).isInstanceOf(java.sql.SQLException.class);
        db.inTransaction(c -> LlmRows.update(c,"""
                UPDATE llm.instance_credentials SET ciphertext=(
                    SELECT ciphertext FROM llm.instance_credentials WHERE instance='one0') WHERE instance='one1'
                """));
        assertThatThrownBy(this::open).hasRootCauseInstanceOf(javax.crypto.AEADBadTagException.class);
        Files.delete(pg().master);
        assertThatThrownBy(this::open).hasRootCauseInstanceOf(java.io.IOException.class);
    }

    @Test void busyIsNonMutatingAndDisabledEditsDoNotActivateOrLeakCredentials() throws Exception {
        pg().seed(EMPTY);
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
            try (var c=pg().database.connection(); var s=c.createStatement();
                 var r=s.executeQuery("SELECT ciphertext FROM llm.instance_credentials")) {
                assertThat(r.next()).isTrue();
                assertThat(new String(r.getBytes(1),java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(SECRET);
            }
            assertThatThrownBy(() -> host.apply(CONFIGURE, "one", Map.of("revision", 1L, "models", List.of("no"))))
                    .hasMessageContaining("immutable_instance");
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
            Files.write(pg().master,new byte[32]);
            assertThatThrownBy(this::open).hasRootCauseInstanceOf(javax.crypto.AEADBadTagException.class);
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

    @Test void linkedResponsesProbeUsesTheExactEndpointAndRequiresACompleteStream() {
        var endpoint = URI.create("https://api.example.org/responses");
        ManagedOrigin.validate(endpoint);
        for (var bad : List.of("/responses/other","/responses?key=test","/../responses","/path%2Fresponses"))
            assertThatThrownBy(() -> ManagedOrigin.validate(URI.create("https://api.example.org"+bad)))
                    .isInstanceOf(IllegalArgumentException.class);
        var channel = new ApiProviderConfig("native", endpoint,"bearer",Map.of("model","official"),"d",1L);
        var provider = ProviderConfig.configured(HOST,"one",Map.of("models",List.of("model"),
                "apiProvider","native","maxParallel",1L),Map.of("native",channel),0,SECRET);
        for (boolean success : List.of(true,false)) {
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            var client = ManagedOrigin.client().newBuilder().addInterceptor(chain -> {
                calls.incrementAndGet();
                var request = chain.request();
                assertThat(request.header("Authorization")).isEqualTo("Bearer " + SECRET);
                assertThat(request.url().toString()).isEqualTo(endpoint.toString());
                assertThat(request.body().isOneShot()).isTrue();
                var bytes = new okio.Buffer();
                request.body().writeTo(bytes);
                assertThat(bytes.readUtf8()).contains("\"store\":false","\"stream\":true","\"model\":\"official\"");
                var start = "data: {\"type\":\"response.created\",\"sequence_number\":0,\"response\":{\"id\":\"r\",\"status\":\"in_progress\"}}\n\n";
                var stop = "data: {\"type\":\"response.completed\",\"sequence_number\":1,\"response\":{\"id\":\"r\",\"model\":\"official\",\"status\":\"completed\",\"output\":[]}}\n\n";
                return new okhttp3.Response.Builder().request(request).code(200).protocol(okhttp3.Protocol.HTTP_1_1)
                        .message("ok").header("content-type","text/event-stream")
                        .body(okhttp3.ResponseBody.create(start + (success ? stop : "") + "data: [DONE]\n\n",
                                okhttp3.MediaType.get("text/event-stream"))).build();
            }).build();
            var result = ManagedBuiltInChatHost.verify(provider,provider.upstream().channel.protocols.keySet().iterator().next(),"model",client);
            assertThat(result.result()).isEqualTo(success ? "verified" : "invalid_response");
            assertThat(calls).hasValue(1);
        }
    }

    @Test void doubaoChecksTheMappedModelWithoutListingOrCreatingTasks() {
        String root = "https://video.example.org";
        String path = "/doubao/api/v3/contents/generations/tasks";
        var endpoint = URI.create(root + path);
        ManagedOrigin.validate(endpoint);
        for (var bad : List.of("/other" + path, "/doubao/.." + path,
                "/doubao%2fapi/v3/contents/generations/tasks", path + "?key=test", path + "/id"))
            assertThatThrownBy(() -> ManagedOrigin.validate(URI.create(root + bad)))
                    .isInstanceOf(IllegalArgumentException.class);
        var channel = new ApiProviderConfig("video", endpoint, "bearer", Map.of("actual", "upstream"), "video", 1L);
        var provider = ProviderConfig.configured(HOST, "one", Map.of("models", List.of("actual"),
                "apiProvider", "video", "maxParallel", 1L), Map.of("video", channel), 0, SECRET);
        for (String model : List.of("upstream", "actual")) {
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            var client = ManagedOrigin.client().newBuilder().addInterceptor(chain -> {
                calls.incrementAndGet();
                var request = chain.request();
                assertThat(request.method()).isEqualTo("GET");
                assertThat(request.url().toString()).isEqualTo(root + "/v1/models");
                assertThat(request.header("Authorization")).isEqualTo("Bearer " + SECRET);
                String response = "{\"data\":[{\"id\":\"" + model + "\"}]}";
                return new okhttp3.Response.Builder().request(request).code(200).protocol(okhttp3.Protocol.HTTP_1_1)
                        .message("response").header("content-type", "application/json")
                        .body(okhttp3.ResponseBody.create(response, okhttp3.MediaType.get("application/json"))).build();
            }).build();
            var result = ManagedBuiltInChatHost.verify(provider,provider.upstream().channel.protocols.keySet().iterator().next(), "actual", client);
            assertThat(calls).hasValue(1);
            assertThat(result.result()).isEqualTo(model.equals("upstream") ? "verified" : "not_found");
        }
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
            var result = ManagedBuiltInChatHost.verify(provider,provider.upstream().channel.protocols.keySet().iterator().next(), "actual", client);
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
