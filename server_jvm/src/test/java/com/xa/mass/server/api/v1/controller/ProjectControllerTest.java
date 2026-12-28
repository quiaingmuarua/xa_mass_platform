package com.xa.mass.server.api.v1.controller;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.RequestIdFilter;
import com.xa.mass.server.assembly.controlplane.PgFixture;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDefinition.PoolBinding;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.project.ProjectTaskQueryService;
import com.xa.mass.server.project.ProjectWorkerGroupQueryService;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import tools.jackson.databind.ObjectMapper;

class ProjectControllerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TaskCaller ADMIN = TaskCallers.caller("1000", "admin");
    private static final TaskCaller OPERATOR = TaskCallers.caller("1001", "operator");

    @TempDir Path temp;

    private static MockMvc mvc(ProjectDirectory directory, TaskCaller caller) {
        var controller = new ProjectController(
                directory,
                mock(ProjectTaskQueryService.class),
                mock(ProjectWorkerGroupQueryService.class), mock(com.xa.mass.server.user.Enrollments.class));
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new RequestIdFilter())
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    @Override public boolean supportsParameter(MethodParameter parameter) {
                        return TaskCaller.class.isAssignableFrom(parameter.getParameterType());
                    }
                    @Override public Object resolveArgument(MethodParameter p, ModelAndViewContainer m,
                            NativeWebRequest r, WebDataBinderFactory f) {
                        return caller;
                    }
                })
                .build();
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
