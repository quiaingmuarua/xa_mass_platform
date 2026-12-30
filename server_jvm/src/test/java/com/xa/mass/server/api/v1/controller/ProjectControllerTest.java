package com.xa.mass.server.api.v1.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.RequestIdFilter;
import com.xa.mass.server.api.TaskCallerHttpConfiguration;
import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDefinition.PoolBinding;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.project.ProjectTaskQueryService;
import com.xa.mass.server.project.ProjectWorkerGroupQueryService;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.server.user.Enrollments;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

class ProjectControllerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TaskCaller ADMIN = TaskCallers.caller("1000", "admin");
    private static final TaskCaller OPERATOR = TaskCallers.caller("1001", "member");

    @TempDir Path temp;

    private static MockMvc mvc(ProjectDirectory directory, TaskCaller caller) {
        return mvc(directory, caller, mock(WorkerResourceCatalog.class), mock(WorkerMatchingCatalog.class));
    }

    private static MockMvc mvc(ProjectDirectory directory, TaskCaller caller,
                               WorkerResourceCatalog workers, WorkerMatchingCatalog matching) {
        var enrollments = mock(Enrollments.class);
        when(enrollments.available("chat")).thenReturn(true);
        var controller = new ProjectController(directory, mock(ProjectTaskQueryService.class),
                new ProjectWorkerGroupQueryService(directory, workers, matching), enrollments);
        return MockMvcBuilders.standaloneSetup(controller)
                .defaultRequest(get("/").requestAttr(AccessKeyFilter.CALLER_ATTRIBUTE, caller))
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new RequestIdFilter())
                .addInterceptors(TaskCallerHttpConfiguration.admission())
                .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                .build();
    }

    private static TaskCaller assigned(List<String> projects, String... permissions) {
        var user = new UserDirectory.User("test1", "Test", "test-role", projects);
        return TaskCaller.fromDirectory(user,
                new UserDirectory.Role(user.role(), "Test", List.of(permissions), "own", "assigned", "/"));
    }

    private static ProjectDirectory directory() {
        return new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                ProjectDefinition.targeted("messages", List.of("shared"), null),
                ProjectDefinition.targeted("chat", List.of("chat-workers"), null),
                ProjectDefinition.targeted("private", List.of("private-workers"), null))), List.of());
    }

    @Test
    void directoryAndPointReadsRespectTheSameGrantsBeforeResourceLookup() throws Exception {
        var directory = directory();
        var workers = mock(WorkerResourceCatalog.class);
        var matching = mock(WorkerMatchingCatalog.class);
        for (var permission : List.of("platform.use", "projects.observe")) {
            var reader = mvc(directory, assigned(List.of("chat", "messages"), permission), workers, matching);
            reader.perform(get("/api/v1/projects"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                    .andExpect(jsonPath("$[0].projectId").value("messages"))
                    .andExpect(jsonPath("$[1].projectId").value("chat"))
                    .andExpect(jsonPath("$[1].agentEnrollment").doesNotExist());
            reader.perform(get("/api/v1/projects/chat")).andExpect(status().isOk());
            for (var id : List.of("private", "unknown")) {
                for (var suffix : List.of("", "/worker-groups")) {
                    reader.perform(get("/api/v1/projects/" + id + suffix))
                            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(12013));
                }
            }
        }
        verifyNoInteractions(workers, matching);
        mvc(directory, assigned(List.of(), "projects.observe")).perform(get("/api/v1/projects"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc(directory, OPERATOR).perform(get("/api/v1/projects")).andExpect(status().isForbidden());
    }

    @Test
    void onlyExplicitFleetObservationExtendsPlatformDiscoveryWithoutGrantingTasksOrManagement() throws Exception {
        var directory = directory();
        var observer = assigned(List.of("messages"), "platform.use", "runtime.view");
        var ops = mvc(directory, observer);
        ops.perform(get("/api/v1/projects")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3)).andExpect(jsonPath("$[1].agentEnrollment").doesNotExist());
        ops.perform(get("/api/v1/projects/chat")).andExpect(status().isOk());
        for (var suffix : List.of("", "/worker-groups"))
            ops.perform(get("/api/v1/projects/unknown" + suffix))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(12001));
        assertThat(observer.canAccessProject("chat")).isFalse();
        assertThat(observer.managesPlatform()).isFalse();
        var admin = mvc(directory, ADMIN);
        admin.perform(get("/api/v1/projects")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3)).andExpect(jsonPath("$[1].agentEnrollment").value(true));
        for (var permission : List.of("runtime.view", "chat.use", "workers.provide", "chat.customers.view")) {
            var restricted = mvc(directory, assigned(List.of("chat"), permission));
            for (var suffix : List.of("", "/chat", "/chat/worker-groups"))
                restricted.perform(get("/api/v1/projects" + suffix)).andExpect(status().isForbidden());
        }
    }

    @Test
    void projectObserversReceiveMatchingCapabilitiesWithoutReadingSharedDescriptors() throws Exception {
        var directory = directory();
        var workers = mock(WorkerResourceCatalog.class);
        var matching = mock(WorkerMatchingCatalog.class);
        when(matching.capabilities("shared")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("other"), List.of(new WorkerMatchingCatalog.FunctionCapability("workerId", null))));
        var route = "/api/v1/projects/messages/worker-groups";
        var local = assigned(List.of("messages"), "projects.observe", "projects.manage");
        var observer = mvc(directory, local, workers, matching);
        observer.perform(get(route)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].workerGroup").value(nullValue()))
                .andExpect(jsonPath("$[0].matching.pools").isEmpty())
                .andExpect(jsonPath("$[0].matching.functions[0].name").value("workerId"));
        verifyNoInteractions(workers);
        when(workers.getWorkerGroupDescriptors(List.of("shared"))).thenReturn(Map.of(
                "shared", new WorkerGroupDescriptor("shared", Map.of(), Set.of("event"))));
        for (var caller : List.of(assigned(List.of("messages"), "platform.use"),
                assigned(List.of(), "platform.use", "runtime.view"), ADMIN))
            mvc(directory, caller, workers, matching).perform(get(route)).andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].workerGroup.eventCodes[0]").value("event"));

        when(workers.getWorkerGroupDescriptors(List.of("shared"))).thenThrow(new IllegalStateException("offline"));
        mvc(directory, ADMIN, workers, matching).perform(get(route))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value(12003));
        observer.perform(get(route)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].matching.functions[0].name").value("workerId"));
    }

    @Test
    void adminCreatesAndUpdatesProjectsWhileOperatorAndModuleEditsAreRejected() throws Exception {
        var matching = mock(WorkerMatchingCatalog.class);
        when(matching.groupsForPool("any")).thenReturn(Set.of("g1", "g2"));
        when(matching.capabilities("g1")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("any"),
                List.of(new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"))));
        when(matching.capabilities("g2")).thenReturn(new WorkerMatchingCatalog.Capabilities(
                Set.of("any"),
                List.of(new WorkerMatchingCatalog.FunctionCapability("workerId", null),
                        new WorkerMatchingCatalog.FunctionCapability("worker.any", "any"))));

        try (var db = PgFixture.open(temp.resolve("projects-http-pg"))) {
            var module = ProjectDefinition.pooled("batch-checks", List.of(PoolBinding.forGroups("any", List.of("g1"))), "batch-checks");
            var directory = new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of(module), matching, db, MAPPER);
            var adminMvc = mvc(directory, ADMIN);
            var operatorMvc = mvc(directory, OPERATOR);
            var local = mvc(directory, assigned(List.copyOf(directory.projects().keySet()),
                    "projects.manage", "projects.observe"));
            local.perform(get("/api/v1/projects")).andExpect(jsonPath("$.length()").value(1));

            adminMvc.perform(post("/api/v1/projects")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "projectId": "ops-lab",
                                      "poolBindings": [{"poolName": "any", "allPoolGroups": true, "workerGroupIds": []}],
                                      "targetedBindings": [{"workerGroupIds": ["g1"], "functions": ["workerId"]}]
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.projectId").value("ops-lab"))
                    .andExpect(jsonPath("$.poolBindings[0].allPoolGroups").value(true))
                    .andExpect(jsonPath("$.poolBindings[0].workerGroupIds.length()").value(2));

            // Listing every Project at grant time never includes later additions.
            local.perform(get("/api/v1/projects")).andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].projectId").value("batch-checks"));
            local.perform(get("/api/v1/projects/ops-lab")).andExpect(status().isForbidden());

            adminMvc.perform(put("/api/v1/projects/ops-lab")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "poolBindings": [{"poolName": "any", "allPoolGroups": false, "workerGroupIds": ["g2"]}],
                                      "targetedBindings": []
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.workerGroupIds[0]").value("g2"))
                    .andExpect(jsonPath("$.targetedBindings.length()").value(0));

            adminMvc.perform(get("/api/v1/projects/ops-lab"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.poolBindings[0].workerGroupIds[0]").value("g2"));

            // Duplicate ID -> 409/18012
            adminMvc.perform(post("/api/v1/projects")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "projectId": "ops-lab",
                                      "poolBindings": [{"poolName": "any", "allPoolGroups": false, "workerGroupIds": ["g1"]}],
                                      "targetedBindings": []
                                    }
                                    """))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(18012));

            // Module edit -> 409/18012
            adminMvc.perform(put("/api/v1/projects/batch-checks")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "poolBindings": [{"poolName": "any", "allPoolGroups": false, "workerGroupIds": ["g1"]}],
                                      "targetedBindings": []
                                    }
                                    """))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(18012));

            // Invalid empty bindings -> 400/18011
            adminMvc.perform(post("/api/v1/projects")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "projectId": "empty-proj",
                                      "poolBindings": [],
                                      "targetedBindings": []
                                    }
                                    """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(18011));

            // Unknown / retired fields -> 400/19001
            adminMvc.perform(post("/api/v1/projects")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "projectId": "legacy-field",
                                      "workerGroupIds": ["g1"],
                                      "poolBindings": [{"poolName": "any", "allPoolGroups": false, "workerGroupIds": ["g1"]}],
                                      "targetedBindings": []
                                    }
                                    """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(19001));

            // Non-admin -> 403/12013
            operatorMvc.perform(post("/api/v1/projects")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "projectId": "op-proj",
                                      "poolBindings": [{"poolName": "any", "allPoolGroups": false, "workerGroupIds": ["g1"]}],
                                      "targetedBindings": []
                                    }
                                    """))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(12013));
            operatorMvc.perform(delete("/api/v1/projects/ops-lab"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(12013));
            adminMvc.perform(delete("/api/v1/projects/batch-checks"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(18012));
            adminMvc.perform(delete("/api/v1/projects/ops-lab"))
                    .andExpect(status().isNoContent());
            adminMvc.perform(delete("/api/v1/projects/ops-lab"))
                    .andExpect(status().isNoContent());
            mvc(new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of()), ADMIN)
                    .perform(delete("/api/v1/projects/ops-lab"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(18012));
        }
    }
}
