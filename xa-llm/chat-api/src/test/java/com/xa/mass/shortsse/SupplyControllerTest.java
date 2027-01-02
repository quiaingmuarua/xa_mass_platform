package com.xa.mass.shortsse;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SupplyControllerTest {
    private static final List<String> ACCESS = List.of("chat.use", "runtime.view");
    private static final List<String> CHAT = List.of("chat");
    private final TaskCaller admin = caller("operator-accounting", List.of("chat.use", "runtime.view","projects.manage"), CHAT);
    private final ManagedBuiltInChatHost host = mock(ManagedBuiltInChatHost.class);
    private final ChatResources resources = ChatResources.declare("a", List.of(
            new ChatResources.Declaration("a", List.of("alias")),
            new ChatResources.Declaration("code", null),
            new ChatResources.Declaration("restricted", null)), 32, 64, 60000);
    private final SupplyController controller = new SupplyController(Optional.of(host), resources);
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private static TaskCaller caller(String role, List<String> permissions, List<String> projects) {
        return TaskCaller.fromDirectory(new UserDirectory.User("reader", "Test", role, projects),
                new UserDirectory.Role(role, "Test", permissions, "own", "assigned", "/llm"));
    }

    private static MockHttpServletRequest request(String json) {
        var request = new MockHttpServletRequest();
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    @Test void modelLibraryUsesManagementScopeAndStrictBoundedDocuments(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        try (var pg = new com.xa.mass.worker.javase.LlmTestDatabase(root); var defs = pg.definitions()) {
            var control = new SupplyController(Optional.empty(), resources, Optional.of(defs));
            for (var denied : List.of(caller("admin",List.of("chat.use"),CHAT),caller("admin",ACCESS,List.of()))) {
                assertThatThrownBy(() -> control.library(denied,request(""),response)).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> control.librarySchema(denied,request(""),response)).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> control.reviewLibrary(denied,request("{}"),response)).isInstanceOf(ServerException.class);
                assertThatThrownBy(() -> control.applyLibrary(denied,request("{}"),response)).isInstanceOf(ServerException.class);
            }
            assertThat(control.librarySchema(admin,request(""),response)).containsKey("$schema");
            assertThat(control.library(admin,request(""),response).document().models()).isEmpty();
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThatThrownBy(() -> control.reviewLibrary(admin,request(" ".repeat(131073)),response))
                    .hasMessageContaining("request_too_large");
            assertThatThrownBy(() -> control.reviewLibrary(admin,request("{\"revision\":0,\"revision\":0}"),response))
                    .hasMessageContaining("invalid_model_library");
        }
    }

    @Test void discoveryRequiresManagementGrantsAndBothStores() {
        var definitions = mock(com.xa.mass.worker.javase.SupplyDefinitions.class);
        var control = new SupplyController(Optional.of(host), resources, Optional.of(definitions));
        var reader = caller("observer", ACCESS, CHAT);
        for (var caller : List.of(reader, caller("admin", List.of("chat.use"), CHAT),
                caller("admin", List.of("runtime.view"), CHAT), caller("admin", ACCESS, List.of()))) {
            assertThatThrownBy(() -> control.discover(caller, request("{}"), response)).isInstanceOf(ServerException.class);
        }
        assertThatThrownBy(() -> controller.discover(admin, request("{}"), response)).hasMessageContaining("definitions_disabled");
        var query = request("{}");
        query.setQueryString("apiKey=private");
        assertThatThrownBy(() -> control.discover(admin, query, response)).hasMessageContaining("invalid_request");
        verifyNoInteractions(host, definitions);
        control.discover(admin, request("{}"), response);
        verify(definitions).read();
        verify(host).discoverMagpie(java.util.Map.of());
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test void networkPolicyIsNotAnOnlineSetting(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
        try (var pg = new com.xa.mass.worker.javase.LlmTestDatabase(root.resolve("global")); var defs = pg.definitions();
             var managed = pg.local(resources,defs)) {
            var api = new SupplyController(Optional.of(managed), resources, Optional.of(defs));
            String target = "http://127.0.0.1:20128";
            String key = "synthetic-gateway-key";
            var dto = new SupplyController.MagpieDiscovery(target, key, "host");
            assertThat(dto.toString()).doesNotContain(target, key);
            var discovery = """
                    {"gatewayUrl":"%s","apiKey":"%s","addressMode":"host"%s}
                    """;
            for (String field : List.of("upstreamAccess", "upstream-access")) {
                var input = request(discovery.formatted(target, key, ",\"" + field + "\":\"private-http\""));
                assertThatThrownBy(() -> api.discover(admin, input, response))
                        .isInstanceOf(Failure.class).hasMessageContaining("invalid_supply");
            }
            assertThatThrownBy(() -> api.discover(admin, request(discovery.formatted(target, key, "")), response))
                    .isInstanceOf(Failure.class).hasMessageContaining("private_disabled");
            var view = api.supply(admin, request(""), response);
            assertThat(view.upstreamAccess()).isEqualTo("public-only");
            assertThat(view.revision()).isZero();
            assertThat(view.providers()).isEmpty();
        }
    }

    @Test void cooldownIsBoundToTheCurrentSetAndSeparatesPatchFromInvalidation() {
        var targets = mock(com.xa.mass.server.project.TargetPoolAdmissionService.class);
        var query = mock(com.xa.mass.server.worker.resource.WorkerPropertyQuery.class);
        var commands = mock(com.xa.mass.server.worker.resource.WorkerResourceCommandService.class);
        var clock = java.time.Clock.fixed(java.time.Instant.ofEpochMilli(1000), java.time.ZoneOffset.UTC);
        var control = new InstanceCooldownController(new InstanceCooldowns(targets, query, commands, clock, null, null, new com.xa.mass.worker.javase.OfficialQuotas(null)));
        var reader = caller("observer", ACCESS, CHAT);
        var base = "{\"hostKey\":\"h\",\"providerId\":\"seat\",\"builtIn\":false";
        var read = request(base + "}");
        assertThatThrownBy(() -> control.change(reader, read, response)).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> control.observe(reader, read, response)).isInstanceOf(Failure.class)
                .hasMessageContaining("cooldown_not_enabled");
        verifyNoInteractions(query, commands);
        when(targets.targetPoolForFunction("chat-workers", "worker.chat.model")).thenReturn(Optional.of(
                new com.xa.mass.server.project.TargetPoolAdmissionService.TargetPool("chat-model-target",
                        List.of(), "llm.cooldownUntil")));
        var ids = new java.util.LinkedHashMap<String, Long>();
        for (int i = 0; i < 200; ++i) ids.put("w" + i, i < 4 ? 5000L : 1000L);
        var snapshot = new com.xa.mass.server.worker.resource.WorkerPropertyQuery.Selection(ids, true, null);
        when(query.observe(eq("chat-workers"), isNull(), eq(java.util.Map.of("llm.hostKey", "h", "llm.providerId", "seat")),
                eq("llm.replica"), eq("llm.cooldownUntil"))).thenReturn(snapshot);
        var view = control.observe(reader, request(base + "}"), response);
        assertThat(view.matched()).isEqualTo(200);
        assertThat(view.cooling()).isEqualTo(4);
        var write = base + ",\"selection\":\"" + view.selection() + "\",\"cooldownUntil\":";
        for (var bad : List.of("1000}", "null,\"workerIds\":[]}", "true}", "0.5}", "null,\"cooldownUntil\":2200}"))
            assertThatThrownBy(() -> control.change(admin, request(write + bad), response)).isInstanceOf(Failure.class);
        when(commands.patchSelection(eq("chat-workers"), anyList(), eq("llm.cooldownUntil"), eq(9000L)))
                .thenReturn(new com.xa.mass.server.worker.resource.WorkerResourceCommandService.PatchReport(100, 0, 0, 0),
                        new com.xa.mass.server.worker.resource.WorkerResourceCommandService.PatchReport(95, 3, 2, 1));
        assertThat(control.change(admin, request(write + "9000}"), response))
                .isEqualTo(new InstanceCooldownController.Receipt(200, 195, 3, 2, 1, false));
        ids.remove("w7");
        assertThatThrownBy(() -> control.change(admin, request(write + "null}"), response))
                .isInstanceOf(Failure.class).hasMessageContaining("selection_changed");
        verify(commands, times(2)).patchSelection(anyString(), anyList(), anyString(), any());
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test void bothReadsAndWritesRequireAllFourGrants() {
        for (var identity : List.of(caller("member", ACCESS, CHAT), caller("llm-admin", ACCESS, CHAT),
                caller("admin", List.of("chat.use"), CHAT), caller("admin", List.of("runtime.view"), CHAT),
                caller("admin", ACCESS, List.of()))) {
            assertThatThrownBy(() -> controller.supply(identity, request(""), response)).isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> controller.createInstance(identity, request("{}"), response)).isInstanceOf(ServerException.class);
        }
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThatThrownBy(() -> new SupplyController(Optional.empty(), resources).supply(admin, request(""), response))
                .isInstanceOf(Failure.class).hasMessageContaining("not_managed");
        verifyNoInteractions(host);
    }

    @Test void definitionsOnlyWithoutManagedHost(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
        var dir = root.resolve("global");
        for (int i = 0; i < 2; i++) {
            try (var pg = new com.xa.mass.worker.javase.LlmTestDatabase(dir); var defs = pg.definitions()) {
                var api = new SupplyController(Optional.empty(), resources, Optional.of(defs));
                if (i == 0) {
                    var input = request("""
                        {"revision":0,"operation":"create","id":"maker","displayName":"Example"}
                        """);
                    assertThat(api.defineMaker(admin, input, response).getStatusCode().value()).isEqualTo(201);
                }
                assertThat(api.directory(admin, request(""), response).modelProviders()).containsOnlyKeys("maker");
                assertThatThrownBy(() -> api.supply(admin, request(""), response)).hasMessageContaining("not_managed");
                assertThatThrownBy(() -> api.directory(caller("member", ACCESS, CHAT), request(""), response))
                        .isInstanceOf(ServerException.class);
            }
        }
    }

    @Test void rejectsAmbiguousOrOversizedInputBeforeAccessingCredentials() {
        var query = request("");
        query.setQueryString("private=hidden");
        for (var bad : List.of(query, request(" ".repeat(131073)),
                request("{\"apiKey\":\"hidden\",\"apiKey\":\"test\"}"))) {
            assertThatThrownBy(() -> controller.createInstance(admin, bad, response))
                    .isInstanceOf(Failure.class).hasMessageNotContaining("hidden");
        }
        verifyNoInteractions(host);
    }

    @Test void verificationRequiresARegisteredActualModel() {
        for (var model : List.of("alias", "future")) {
            var body = request("{\"revision\":2,\"model\":\"" + model + "\"}");
            assertThatThrownBy(() -> controller.verifyInstance(admin, "one", body, response))
                    .isInstanceOf(Failure.class).hasMessageContaining("model_denied");
        }
        verifyNoInteractions(host);
        controller.verifyInstance(admin, "one", request("{\"revision\":2,\"model\":\"a\"}"), response);
        verify(host).apply(ManagedBuiltInChatHost.Operation.VERIFY, "one", java.util.Map.of("revision", 2L, "model", "a"));
    }

    @Test void quoteOnlyPricesAccessibleModelsOnceEvenWithoutUsageRecording() {
        var access = mock(com.xa.mass.worker.javase.Consumption.class);
        var reference = mock(ModelReference.class);
        var channel = new com.xa.mass.worker.javase.Consumption.EligibleChannel(
                "Public",java.util.Map.of("flash","maker"),"0.6000",java.util.Map.of("anthropic_messages",List.of("flash")),null,java.util.List.of());
        when(access.access("reader")).thenReturn(new com.xa.mass.worker.javase.Consumption.Access("VIP",true,
                java.util.Map.of("direct",channel,"second",channel),java.util.Map.of(),"auth"));
        when(reference.price("maker","flash")).thenReturn(UsagePricing.NONE);
        var control = new ConsumptionController(access,reference);
        var offers = control.channels(caller("llm-member",List.of("chat.use"),CHAT),request(""),response);
        assertThat(offers.prices()).containsOnlyKeys("flash");
        assertThat(offers.access().channels().get("direct").multiplier()).isEqualTo("0.6000");
        verify(reference).price("maker","flash");
        verifyNoMoreInteractions(reference);
    }

    @Test void consumptionManagementRequiresOwnerLoginAndAdminGrantsHaveSeparateAuthority() {
        var access = mock(com.xa.mass.worker.javase.Consumption.class);
        var control = new ConsumptionController(access, mock(ModelReference.class));
        var member = caller("llm-member", List.of("chat.use"), CHAT);
        for (var limited : List.of(member, caller("llm-admin", ACCESS, CHAT),
                caller("observer", ACCESS, CHAT), caller("admin", List.of("chat.use"), CHAT),
                caller("admin", ACCESS, List.of()))) {
            assertThatThrownBy(() -> control.groups(limited,request(""),response))
                    .isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> control.approvals(limited,request(""),response))
                    .isInstanceOf(ServerException.class);
        }
        verifyNoInteractions(access);
        control.keys(member,request(""),response);
        verify(access).keyAccess("reader");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThatThrownBy(() -> control.groups(caller("admin", ACCESS, CHAT), request(""), response)).isInstanceOf(ServerException.class);
        var manager = caller("local", List.of("chat.use", "projects.manage"), CHAT);
        control.groups(manager,request(""),response);
        verify(access).policy();
        assertThatThrownBy(() -> control.apply(member,request("{}"),response)).isInstanceOf(ServerException.class);
        var playback = request("");
        playback.addHeader(ConsumptionController.SELECTOR,"ref");
        ConsumptionController.resolve(access,member,playback,true,null);
        verify(access).scope("reader","ref",null,null);
        assertThatThrownBy(() -> ConsumptionController.resolve(access,admin,playback,false,null)).isInstanceOf(Failure.class);
        playback.addHeader(ConsumptionController.SELECTOR,"extra");
        assertThatThrownBy(() -> ConsumptionController.resolve(access,member,playback,true,null)).isInstanceOf(Failure.class);
        assertThatThrownBy(() -> ConsumptionController.resolve(access,admin,request(""),false,null)).isInstanceOf(Failure.class);
    }
}
