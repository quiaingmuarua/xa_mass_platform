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
    private final TaskCaller admin = caller("admin", ACCESS, CHAT);
    private final ManagedBuiltInChatHost host = mock(ManagedBuiltInChatHost.class);
    private final ChatResources resources = ChatResources.declare("a", List.of(
            new ChatResources.Declaration("a", null, false, List.of("alias")),
            new ChatResources.Declaration("code", null, true, null),
            new ChatResources.Declaration("restricted", List.of(), false, null)), 32, 64, 60000);
    private final SupplyController controller = new SupplyController(Optional.of(host), resources);
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private static TaskCaller caller(String role, List<String> permissions, List<String> projects) {
        return TaskCaller.fromDirectory(new UserDirectory.User("reader", "Test", role, projects),
                new UserDirectory.Role(role, "Test", permissions, "own", "assigned", "/llm"));
    }

    private static MockHttpServletRequest request(String json) {
        var request = new MockHttpServletRequest();
        request.setSecure(true);
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    @Test void bothReadsAndWritesRequireAllFourGrants() {
        for (var identity : List.of(caller("operator", ACCESS, CHAT), caller("llm-admin", ACCESS, CHAT),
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
            try (var defs = new com.xa.mass.worker.javase.SupplyDefinitions(resources, dir)) {
                var api = new SupplyController(Optional.empty(), resources, Optional.of(defs));
                if (i == 0) {
                    var input = request("""
                        {"revision":0,"operation":"create","id":"maker","displayName":"Example"}
                        """);
                    assertThat(api.defineMaker(admin, input, response).getStatusCode().value()).isEqualTo(201);
                }
                assertThat(api.directory(admin, request(""), response).modelProviders()).containsOnlyKeys("maker");
                assertThatThrownBy(() -> api.supply(admin, request(""), response)).hasMessageContaining("not_managed");
                assertThatThrownBy(() -> api.directory(caller("operator", ACCESS, CHAT), request(""), response))
                        .isInstanceOf(ServerException.class);
            }
        }
    }

    @Test void rejectsInsecureOrAmbiguousInputBeforeAccessingCredentials() {
        var remote = request("");
        remote.setRemoteAddr("192.0.2.1");
        remote.setSecure(false);
        remote.addHeader("X-Forwarded-Proto", "https");
        var cross = request("");
        cross.addHeader("Sec-Fetch-Site", "cross-site");
        var query = request("");
        query.setQueryString("private=hidden");
        for (var bad : List.of(remote, cross, query, request(" ".repeat(131073)),
                request("{\"apiKey\":\"hidden\",\"apiKey\":\"test\"}"))) {
            assertThatThrownBy(() -> controller.createInstance(admin, bad, response))
                    .isInstanceOf(Failure.class).hasMessageNotContaining("hidden");
        }
        verifyNoInteractions(host);
    }

    @Test void verificationRequiresAnAllowedOrdinaryActualModel() {
        for (var model : List.of("alias", "code", "restricted", "future")) {
            var body = request("{\"revision\":2,\"model\":\"" + model + "\"}");
            assertThatThrownBy(() -> controller.verifyInstance(admin, "one", body, response))
                    .isInstanceOf(Failure.class).hasMessageContaining("model_denied");
        }
        verifyNoInteractions(host);
        controller.verifyInstance(admin, "one", request("{\"revision\":2,\"model\":\"a\"}"), response);
        verify(host).apply(ManagedBuiltInChatHost.Operation.VERIFY, "one", java.util.Map.of("revision", 2L, "model", "a"));
    }

    @Test void consumptionManagementRequiresOwnerLoginAndAdminGrantsHaveSeparateAuthority() {
        var access = mock(com.xa.mass.worker.javase.Consumption.class);
        var control = new ConsumptionController(access);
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
        var insecure = request("");
        insecure.setSecure(false);
        assertThatThrownBy(() -> control.keys(member,insecure,response)).isInstanceOf(Failure.class);
        control.keys(member,request(""),response);
        verify(access).keys("reader");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThatThrownBy(() -> control.groups(admin, request(""), response)).isInstanceOf(ServerException.class);
        var manager = caller("admin", List.of("chat.use", "runtime.view", "users.manage"), CHAT);
        control.groups(manager,request(""),response);
        verify(access).policy();
        assertThatThrownBy(() -> control.apply(member,request("{}"),response)).isInstanceOf(ServerException.class);
        var playback = request("");
        playback.addHeader(ConsumptionController.SELECTOR,"ref");
        ConsumptionController.resolve(access,member,playback,true);
        verify(access).scope("reader","ref");
        assertThatThrownBy(() -> ConsumptionController.resolve(access,admin,playback,false)).isInstanceOf(Failure.class);
        playback.addHeader(ConsumptionController.SELECTOR,"extra");
        assertThatThrownBy(() -> ConsumptionController.resolve(access,member,playback,true)).isInstanceOf(Failure.class);
        assertThatThrownBy(() -> ConsumptionController.resolve(access,admin,request(""),false)).isInstanceOf(Failure.class);
    }
}
