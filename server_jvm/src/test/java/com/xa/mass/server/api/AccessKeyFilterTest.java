package com.xa.mass.server.api;

import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.server.user.UserDirectory;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AccessKeyFilterTest {
    @RestController
    static final class Routes {
        @PostMapping("/api/v1/worker-groups/{group}/workers:prepare") String prepare(@PathVariable String group) { return "prepare:" + group; }
        @PostMapping("/api/v1/worker-groups/{group}:register") String register(@PathVariable String group) { return "register"; }
        @PostMapping("/api/v1/worker-delivery/endpoint-managers/{manager}/commands:consume") String consume(@PathVariable String manager) { return "consume"; }
        @PostMapping("/api/v1/worker-delivery/endpoint-managers/{manager}/direct-calls") String direct(@PathVariable String manager) { return "direct"; }
        @GetMapping("/api/v1/whoami") String whoami(TaskCaller caller) { return caller.userId(); }
        @GetMapping("/static/page") String page() { return "page"; }
    }

    private static MockMvc client() {
        UserDirectory directory = TaskCallers.directory(new UserDirectory.User("1000", "Admin", "admin", List.of()));
        return MockMvcBuilders.standaloneSetup(new Routes()).setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                .addFilters(new RequestIdFilter(), new AccessKeyFilter(directory, JsonMapper.builder().build())).build();
    }

    @Test void workerAndInternalMachineRoutesAreTheOnlyExemptApiRoutes() throws Exception {
        var client = client();
        client.perform(post("/api/v1/worker-groups/g-1/workers:prepare")).andExpect(status().isOk()).andExpect(content().string("prepare:g-1"));
        client.perform(post("/api/v1/worker-delivery/endpoint-managers/m/commands:consume")).andExpect(status().isOk());
        client.perform(get("/static/page")).andExpect(status().isOk());
        for (var secured : List.of(post("/api/v1/worker-groups/g:register"), post("/api/v1/worker-delivery/endpoint-managers/m/direct-calls"),
                get("/api/v1/whoami"), get("/api/v1/worker-groups/g/workers:prepare"),
                post("/api/v1/worker-groups/g%2Fx/workers:prepare"), post("/api/v1/worker-groups/g/workers:prepare;x=1")))
            client.perform(secured).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value(18008))
                    .andExpect(jsonPath("$.requestId").isNotEmpty());
        client.perform(get("/api/v1/whoami").header("Authorization", "bearer " + TaskCallers.devKey("1000")))
                .andExpect(status().isOk()).andExpect(content().string("1000"));
    }

    @Test void applicationCredentialOfAdministratorIsConfinedAndUsesCurrentAccount() throws Exception {
        var users = TaskCallers.directory(new UserDirectory.User("1000", "Admin", "admin", List.of()));
        var filter = new AccessKeyFilter(users, JsonMapper.builder().build());
        filter.application(new AccessKeyFilter.ApplicationKey() {
            public String prefix() { return "example_"; }
            public boolean admits(String method, String path) {
                return method.equals("GET") && path.equals("/api/v1/whoami");
            }
            public Identity resolve(String token) {
                return token.equals("example_valid") ? new Identity("1000", "ref", 1) : null;
            }
        });
        var client = MockMvcBuilders.standaloneSetup(new Routes())
                .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver()).addFilters(filter).build();
        String auth = "Bearer example_valid";
        client.perform(get("/api/v1/whoami").header("Authorization", auth))
                .andExpect(status().isOk()).andExpect(content().string("1000"))
                .andExpect(request().attribute(AccessKeyFilter.APPLICATION_KEY, "ref"));
        for (var rejected : List.of(post("/api/v1/worker-groups/g:register"), post("/api/v1/whoami"),
                get("/api/v1/whoami;x"), get("/api/v1/whoami").header("x-api-key", "conflict"),
                get("/api/v1/whoami").header("Authorization", auth)))
            client.perform(rejected.header("Authorization", auth)).andExpect(status().isUnauthorized());
    }

    @Test void openApiTemplatesUseTheSameExemptionTable() {
        assertThat(AccessKeyFilter.exemptTemplate("POST", "/api/v1/worker-groups/{workerGroupId}/workers:prepare-batch")).isTrue();
        assertThat(AccessKeyFilter.exemptTemplate("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/direct-calls")).isFalse();
        assertThat(AccessKeyFilter.exemptTemplate("GET", "/api/v1/worker-groups/{workerGroupId}/workers:prepare")).isFalse();
    }

    @Test void upgradeAuthenticatesTheOwnerEvenAfterWithdrawalOfRegistrationGrants(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        var admission = new com.xa.mass.server.worker.preparation.WorkerProviderAdmission("supply");
        var projects = new com.xa.mass.server.project.ProjectDirectory(
                new com.xa.mass.server.project.ProjectAssemblyProperties(List.of()), List.of());
        try (var users = TaskCallers.writableDevelopmentDirectory(tmp, projects)) {
            var admin = users.findCaller("1000");
            users.setEnabled(admin,"1002", false);
            users.update(admin,"1002",new UserDirectory.UpdateUser("Supplier","supplier",List.of()));
            var supplied = users.issueAccessKey(admin,"1002").accessKey();
            users.replaceWorkerGroups(admin, "1002", List.of("supply"));
            var client = MockMvcBuilders.standaloneSetup(new Routes(),
                            new com.xa.mass.server.api.v1.controller.WorkerProviderSessionController(admission,
                                    org.mockito.Mockito.mock(com.xa.mass.server.worker.resource.ServiceWorkers.class)))
                    .setControllerAdvice(new ApiExceptionHandler()).setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                    .addFilters(new AccessKeyFilter(users, JsonMapper.builder().build(), admission)).build();
            String path = "/api/v1/worker-provider/session";
            client.perform(get(path)).andExpect(status().isUnauthorized());
            client.perform(get(path).header("Authorization", "Bearer " + TaskCallers.devKey("1000")))
                    .andExpect(status().isForbidden());
            client.perform(get(path).header("Authorization", "Bearer " + supplied))
                    .andExpect(status().isNoContent()).andExpect(header().string("X-XA-Provider-User", "1002"));
            for (String action : List.of("prepare", "prepare-batch"))
                client.perform(post("/api/v1/worker-groups/supply/workers:" + action)).andExpect(status().isUnauthorized());
            client.perform(post("/api/v1/worker-groups/trusted/workers:prepare")).andExpect(status().isOk());
            client.perform(post("/api/v1/worker-groups/trusted/workers:prepare").header("Authorization", "Bearer invalid"))
                    .andExpect(status().isUnauthorized());
            assertThat(admission.requireUser(users.authenticate(supplied), "supply")).isEqualTo("1002");
            users.setEnabled(admin, "1002", false);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> users.applicationCaller("1002"))
                    .isInstanceOf(com.xa.mass.server.error.ServerException.class);
            var replacement = users.issueAccessKey(admin, "1002").accessKey();
            assertThat(users.applicationCaller("1002").userId()).isEqualTo("1002");
            client.perform(get(path).header("Authorization", "Bearer " + supplied))
                    .andExpect(status().isUnauthorized());
            client.perform(get(path).header("Authorization", "Bearer " + replacement))
                    .andExpect(status().isNoContent()).andExpect(header().string("X-XA-Provider-User", "1002"));
            users.replaceWorkerGroups(admin, "1002", List.of());
            client.perform(get(path).header("Authorization", "Bearer " + replacement))
                    .andExpect(status().isNoContent()).andExpect(header().string("X-XA-Provider-User", "1002"));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> admission.requireUser(users.authenticate(replacement), "supply"))
                    .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        }
    }
}
