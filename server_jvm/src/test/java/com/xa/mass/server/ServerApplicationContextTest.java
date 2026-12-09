package com.xa.mass.server;

import com.xa.mass.server.api.v1.contract.task.TaskItemStateResponse;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.api.v1.contract.task.TaskRpcCallRequest;
import com.xa.mass.server.api.v1.contract.delivery.directcall.DirectCallHttpContract.DirectCallRequest;

import static org.assertj.core.api.Assertions.assertThat;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.v1.controller.ResourceCommandController;
import com.xa.mass.server.api.v1.controller.TaskControlController;
import com.xa.mass.server.api.v1.controller.TaskDataController;
import com.xa.mass.server.api.v1.controller.RuntimeViewController;
import com.xa.mass.server.api.v1.controller.AdapterBatchDeliveryController;
import com.xa.mass.server.api.v1.controller.AdapterDirectCallController;
import com.xa.mass.server.api.v1.controller.WorkerPointDeliveryController;
import com.xa.mass.kernel.delivery.TaskEvidenceRuntime;
import com.xa.mass.kernel.delivery.WorkerCommandRuntime;
import com.xa.mass.kernel.pacer.KernelPacerRuntime;
import com.xa.mass.kernel.score.TaskItemScoreBandCore;
import com.xa.mass.kernel.score.TaskScoreBandCore;
import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.kernel.score.redis.RedisTaskScoreBandCore;
import com.xa.mass.kernel.score.redis.RedisWorkerScoreCore;
import com.xa.mass.kernel.serviceability.WorkerServiceabilityRuntime;
import com.xa.mass.kernel.serviceability.redis.RedisWorkerServiceabilityRuntime;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.redis.RedisWorkerResourceCatalog;
import com.xa.mass.server.assembly.kernel.KernelOwnerAssemblyConfiguration;
import com.xa.mass.server.assembly.pacer.KernelPacerAssembly;
import com.xa.mass.server.assembly.pacer.KernelPacerProperties;
import com.xa.mass.server.openapi.OpenApiSnapshotSupport;
import com.xa.mass.server.delivery.directcall.DirectCallService;
import com.xa.mass.server.runtimeview.RuntimeViewService;
import com.xa.mass.server.task.call.TaskRpcPreparationService;
import com.xa.mass.server.delivery.WorkerDeliveryOwnerAssemblyConfiguration;
import com.xa.mass.server.delivery.application.WorkerDeliveryService;
import com.xa.mass.server.assembly.runtime
        .ServerConfiguredRuntimeLifecycleHost;
import com.xa.mass.server.delivery.adapter
        .ServerWorkerDeliveryAdapterProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Set;
import java.util.List;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

@ActiveProfiles("test")
@SpringBootTest(classes = {com.xa.mass.server.testsupport.ServerTestConfiguration.class,
        com.xa.mass.shortsse.ChatApiExportConfiguration.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
class ServerApplicationContextTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> HTTP_METHODS = Set.of(
            "get",
            "put",
            "post",
            "delete",
            "patch",
            "options",
            "head",
            "trace"
    );

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private HealthEndpointGroups healthEndpointGroups;

    @Autowired
    private Validator validator;

    @LocalServerPort
    private int port;

    @Test
    void platformTestsHaveNoHostDeploymentResources() throws Exception {
        for (String name : List.of("application.yaml", "application-scenario-workers.yaml",
                "application-consumer.yaml", "application-preview.yaml")) {
            assertThat(java.util.Collections.list(getClass().getClassLoader().getResources(name)))
                    .as("Server test classpath excludes %s", name).isEmpty();
        }
    }

    @Test
    void assemblesTheRuntimeApiWithoutStartingDisabledJavaPacers()
            throws Exception {
        assertThat(applicationContext.getBean(TaskRuntime.class))
                .isNotNull();
        assertThat(applicationContext.getBean(TaskResourceCatalog.class))
                .isNotNull();
        assertThat(applicationContext.getBeansOfType(WorkerResourceCatalog.class))
                .hasSize(1);
        assertThat(applicationContext.getBean(WorkerResourceCatalog.class))
                .isInstanceOf(RedisWorkerResourceCatalog.class);
        assertThat(applicationContext.getBean(WorkerCommandRuntime.class))
                .isNotNull();
        assertThat(applicationContext.getBean(TaskEvidenceRuntime.class))
                .isNotNull();
        assertThat(applicationContext.getBean(
                WorkerServiceabilityRuntime.class
        )).isInstanceOf(RedisWorkerServiceabilityRuntime.class);
        assertThat(applicationContext.getBean(KernelPacerRuntime.class))
                .isNotNull();
        assertThat(applicationContext.getBean(KernelPacerProperties.class)
                .preset()).isEqualTo(
                        KernelPacerRuntime.PolicyPreset.DEFAULT
                );
        assertThat(applicationContext.containsBean(
                "resultConvergenceApplication"
        )).isFalse();
        assertThat(applicationContext.containsBean(
                "workerServiceabilityDispatchApplication"
        )).isFalse();
        assertThat(applicationContext.containsBean(
                "kernelPacerPolicyConfig"
        )).isFalse();
        assertThat(applicationContext.containsBean(
                "assignmentDispatchApplication"
        )).isFalse();
        assertThat(applicationContext.containsBean(
                "workerCandidateMatcher"
        )).isFalse();
        assertThat(applicationContext.getBean(
                KernelOwnerAssemblyConfiguration.class
        )).isNotNull();
        assertThat(applicationContext.getBean(KernelPacerAssembly.class)
                .snapshot().enabled()).isFalse();
        assertThat(applicationContext.getBean(
                WorkerDeliveryOwnerAssemblyConfiguration.class
        )).isNotNull();
        assertThat(applicationContext.getBean(WorkerDeliveryService.class))
                .isNotNull();
        assertThat(applicationContext.getBean(ResourceCommandController.class))
                .isNotNull();
        assertThat(applicationContext.getBean(TaskControlController.class))
                .isNotNull();
        assertThat(applicationContext.getBean(TaskDataController.class))
                .isNotNull();
        assertThat(applicationContext.getBean(
                TaskRpcPreparationService.class
        )).isNotNull();
        assertThat(applicationContext.getBean(RuntimeViewController.class))
                .isNotNull();
        assertThat(applicationContext.getBean(RuntimeViewService.class))
                .isNotNull();
        assertThat(applicationContext.getBean(
                WorkerPointDeliveryController.class
        )).isNotNull();
        assertThat(applicationContext.getBean(
                AdapterBatchDeliveryController.class
        )).isNotNull();
        assertThat(applicationContext.getBean(
                AdapterDirectCallController.class
        )).isNotNull();
        assertThat(applicationContext.getBean(
                DirectCallService.class
        )).isNotNull();
        assertThat(applicationContext.getBean(TaskScoreBandCore.class))
                .isInstanceOf(RedisTaskScoreBandCore.class);
        assertThat(applicationContext.getBeansOfType(
                TaskItemScoreBandCore.class
        )).hasSize(1);
        assertThat(applicationContext.getBean(WorkerScoreCore.class))
                .isInstanceOf(RedisWorkerScoreCore.class);
        assertThat(applicationContext.getBean(
                ServerWorkerDeliveryAdapterProperties.class
        ).instances()).isEmpty();
        assertThat(applicationContext.getBean(
                ServerConfiguredRuntimeLifecycleHost.class
        )).isNotNull();
        assertThat(healthEndpointGroups.get("readiness")
                .isMember("workerMatching")).isFalse();

        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> liveness = client.send(
                HttpRequest.newBuilder(endpoint("/actuator/health/liveness"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        HttpResponse<String> readiness = client.send(
                HttpRequest.newBuilder(endpoint("/actuator/health/readiness"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(liveness.statusCode()).isEqualTo(200);
        assertThat(liveness.body()).contains("\"status\":\"UP\"");
        assertThat(readiness.statusCode()).isEqualTo(503);
        assertThat(readiness.body()).contains("\"status\":\"DOWN\"");
    }

    @Test
    void rejectsRemovedWorkerResourceFields() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> groupResponse = client.send(
                HttpRequest.newBuilder(endpoint(
                                "/api/v1/worker-groups/legacy-group"
                        ))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer xak_dev_proof")
                        .PUT(HttpRequest.BodyPublishers.ofString(
                                "{\"eventCodes\":[\"event\"],"
                                        + "\"itemAllocation"
                                        + "Fields\":[]}",
                                StandardCharsets.UTF_8
                        ))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );
        HttpResponse<String> indexedGroupResponse = client.send(
                HttpRequest.newBuilder(endpoint(
                                "/api/v1/worker-groups/indexed-legacy-group"
                        ))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer xak_dev_proof")
                        .PUT(HttpRequest.BodyPublishers.ofString(
                                "{\"eventCodes\":[\"event\"],"
                                        + "\"indexedPropertyFields\":["
                                        + "\"worker.region\"]}",
                                StandardCharsets.UTF_8
                        ))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );
        HttpResponse<String> workerResponse = client.send(
                HttpRequest.newBuilder(endpoint(
                                "/api/v1/worker-groups/legacy-group/"
                                        + "workers:register"
                        ))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer xak_dev_proof")
                        .header(
                                "X-XA-Mass-Platform-Key",
                                "local-development"
                        )
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"clientWorkerKey\":\"legacy-worker\","
                                        + "\"attributes\":{}}",
                                StandardCharsets.UTF_8
                        ))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );
        HttpResponse<String> bindingResponse = client.send(
                HttpRequest.newBuilder(endpoint(
                                "/api/v1/worker-groups/legacy-group/workers/"
                                        + "32e4a1d4-38e0-44a2-ac83-d608dd3ba2c1"
                                        + ":bind"
                        ))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer xak_dev_proof")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"clientWorkerKey\":\"legacy-worker\","
                                        + "\"transportType\":\"WEBSOCKET\","
                                        + "\"workerProperties\":{"
                                        + "\"clientWorkerKey\":"
                                        + "\"legacy-worker\"}}",
                                StandardCharsets.UTF_8
                        ))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );
        HttpResponse<String> reusableTaskResponse = client.send(
                HttpRequest.newBuilder(endpoint("/api/v1/tasks"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer xak_dev_proof")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"taskId\":\"legacy-reusable\","
                                        + "\"workerGroupId\":\"legacy-group\","
                                        + "\"profile\":\"REUSABLE_DIRECT\","
                                        + "\"allocationRule\":{},"
                                        + "\"config\":{"
                                        + "\"priority\":\"0\","
                                        + "\"maximumCandidateWorkers\":\"1\","
                                        + "\"maxRetryTimes\":\"3\"}}",
                                StandardCharsets.UTF_8
                        ))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );

        assertThat(groupResponse.statusCode()).isEqualTo(400);
        assertThat(indexedGroupResponse.statusCode()).isEqualTo(400);
        assertThat(workerResponse.statusCode()).isEqualTo(404);
        assertThat(bindingResponse.statusCode()).isEqualTo(404);
        assertThat(reusableTaskResponse.statusCode()).isEqualTo(400);
        // Unknown API routes are denied at the front door before routing reveals whether they exist.
        assertThat(client.send(HttpRequest.newBuilder(endpoint("/api/v1/worker-groups/legacy-group")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode()).isEqualTo(401);
    }

    @Test
    void exposesStableOpenApiNavigationContract() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(endpoint("/v3/api-docs"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );

        assertThat(response.statusCode()).isEqualTo(200);
        var document = JSON.readTree(response.body());
        assertThat(document.path("info").path("title").asText())
                .isEqualTo("XA Mass Runtime API");
        assertThat(document.path("info").path("version").asText())
                .isEqualTo("v1");
        assertThat(document.path("info").path("description").asText())
                .contains("Kernel decides scheduling")
                .contains("[Code Dictionary](/reference/error-codes)")
                .contains("[current-build JSON]"
                        + "(/reference/platform-diagnostic-codes.json)")
                .contains("`ApiErrorResponse.code` belongs to the "
                        + "`server_jvm` namespace")
                .contains("producer-local namespaces")
                .contains("does not bind API operations to diagnostic codes")
                .doesNotContain("Task Batch Lab");

        var tagNames = new ArrayList<String>();
        document.path("tags").forEach(tag ->
                tagNames.add(tag.path("name").asText()));
        assertThat(tagNames).containsExactly(
                ApiTags.USERS,
                ApiTags.WORKER_RESOURCES,
                ApiTags.TASKS,
                ApiTags.RUNTIME_VIEW,
                ApiTags.WORKER_DELIVERY
        );

        Set<String> allowedTags = Set.copyOf(tagNames);
        int operationCount = 0;
        for (var path : document.path("paths").properties()) {
            for (var candidate : path.getValue().properties()) {
                if (!HTTP_METHODS.contains(candidate.getKey())) {
                    continue;
                }
                operationCount++;
                var operationTags = candidate.getValue().path("tags");
                assertThat(operationTags.size())
                        .as("tag count for %s %s", candidate.getKey(), path.getKey())
                        .isEqualTo(1);
                String operationTag = operationTags.get(0).asText();
                assertThat(operationTag)
                        .as("tag for %s %s", candidate.getKey(), path.getKey())
                        .isIn(allowedTags)
                        .doesNotEndWith("-controller");

                var responses = candidate.getValue().path("responses");
                var responseCodes = new ArrayList<>(responses.propertyNames());
                assertThat(responseCodes)
                        .as("responses for %s %s", candidate.getKey(), path.getKey())
                        .containsExactlyInAnyOrderElementsOf(
                                expectedResponseCodes(operationTag, path.getKey(), candidate.getKey())
                        );
                var successCodes = responseCodes.stream()
                        .filter(code -> code.length() == 3
                                && code.charAt(0) == '2')
                        .toList();
                assertThat(successCodes)
                        .as("success responses for %s %s",
                                candidate.getKey(), path.getKey())
                        .isNotEmpty();
                for (String successCode : successCodes) {
                    var successContent = responses.path(successCode)
                            .path("content");
                    boolean bodylessSuccess = "204".equals(successCode)
                            || ("202".equals(successCode)
                            && path.getKey().endsWith(
                                    "/workers/{workerId}/results"
                            ));
                    if (bodylessSuccess) {
                        assertThat(successContent.isMissingNode()
                                || successContent.size() == 0)
                                .as("bodyless 204 response for %s %s",
                                        candidate.getKey(), path.getKey())
                                .isTrue();
                    } else {
                        assertThat(successContent.size())
                                .as("success content for %s %s %s",
                                        candidate.getKey(), path.getKey(),
                                        successCode)
                                .isPositive();
                        for (var mediaType : successContent.properties()) {
                            var schema = mediaType.getValue().path("schema");
                            assertThat(schema.isMissingNode()
                                    || schema.isNull()
                                    || schema.size() == 0)
                                    .as("success schema for %s %s %s %s",
                                            candidate.getKey(), path.getKey(),
                                            successCode, mediaType.getKey())
                                    .isFalse();
                            assertThat(schema.toString())
                                    .as("success schema for %s %s %s %s",
                                            candidate.getKey(), path.getKey(),
                                            successCode, mediaType.getKey())
                                    .doesNotContain("ApiErrorResponse");
                        }
                    }
                }
                for (String errorCode : Set.of("400", "401", "403", "404", "409", "429", "503")) {
                    if (responses.has(errorCode)) {
                        assertThat(responses.path(errorCode)
                                .path("content")
                                .toString())
                                .as("error schema for %s %s %s",
                                        candidate.getKey(), path.getKey(), errorCode)
                                .contains(path.getKey().startsWith("/api/v1/chat/") && Set.of("409", "429").contains(errorCode)
                                        ? "AdmissionError" : "ApiErrorResponse");
                    }
                }
            }
        }
        assertThat(operationCount).isPositive();
        assertThat(document.path("paths")
                .path("/api/v1/tasks")
                .path("post")
                .path("tags")
                .get(0)
                .asText()).isEqualTo(ApiTags.TASKS);
        assertThat(document.path("paths")
                .path("/api/v1/tasks")
                .path("post")
                .path("summary")
                .asText()).isEqualTo("Create a finite Task");
        var callOperation = document.path("paths")
                .path("/api/v1/tasks/{taskId}/items:call")
                .path("post");
        assertThat(callOperation.path("tags")
                .get(0)
                .asText()).isEqualTo(ApiTags.TASKS);
        assertThat(callOperation.path("summary")
                .asText()).isEqualTo("Call a managed Task");
        assertThat(callOperation.path("responses").has("200")).isTrue();
        assertThat(document.path("paths")
                .path("/api/v1/tasks/{taskId}/results:load")
                .path("post")
                .path("tags")
                .get(0)
                .asText()).isEqualTo(ApiTags.TASKS);
        var exportOperation = document.path("paths")
                .path("/api/v1/tasks/{taskId}/results:export")
                .path("post");
        assertThat(exportOperation.path("tags")
                .get(0)
                .asText()).isEqualTo(ApiTags.TASKS);
        assertThat(exportOperation.path("responses")
                .path("200")
                .path("content")
                .has("application/x-ndjson")).isTrue();
        assertThat(exportOperation.has("requestBody")).isFalse();
        assertThat(document.path("paths").has(
                "/api/v1/task-batches/runs"
        )).isFalse();
        assertThat(document.path("paths").has(
                "/api/v1/runtime-view/tasks:preview"
        )).isTrue();
        assertThat(document.path("paths").has(
                "/api/v1/runtime-view/worker-groups/"
                        + "managed-tasks:batch-get"
        )).isFalse();
        var runtimePaths = new ArrayList<>(
                document.path("paths").propertyNames()
        );
        assertThat(runtimePaths)
                .noneMatch(path -> path.contains("configured"));
        assertThat(document.path("paths").has(
                "/api/v1/worker-groups/{workerGroupId}/tasks"
        )).isFalse();
        assertThat(document.path("paths").has(
                "/api/v1/worker-groups/{workerGroupId}/items:call"
        )).isFalse();
        assertThat(document.path("paths").has(
                "/api/v1/worker-groups/{workerGroupId}/item-results:load"
        )).isFalse();

        var itemStateType = document.path("components").path("schemas")
                .path("TaskItemStateResponse").path("type");
        assertThat(itemStateType.isArray()).isTrue();
        assertThat(itemStateType.get(0).asText()).isEqualTo("object");
        assertThat(itemStateType.get(1).asText()).isEqualTo("null");

        var schemas = document.path("components").path("schemas");
        var connectionView = schemas.path("WorkerConnectionControlView").path("properties");
        for (String field : List.of("transportType", "unsupportedReason", "revision", "requestId",
                "cooldownUntilMillis", "reason", "updatedAt")) {
            var types = connectionView.path(field).path("type");
            assertThat(types.isArray()).as("nullable connection control field %s", field).isTrue();
            assertThat(types.valueStream().map(JsonNode::asText).toList()).contains("null");
        }
        assertPositiveOptionalBound(schemas, TaskItemRequest.class, "ttlMillis", null);
        assertPositiveOptionalBound(schemas, TaskRpcCallRequest.class, "waitTimeoutMillis", 60_000L);
        assertPositiveOptionalBound(schemas, DirectCallRequest.class, "waitTimeoutMillis", 10_000L);
        var creditDelta = schemas.path("CreditAdjustmentRequest").path("properties").path("delta");
        assertThat(creditDelta.path("type").asText()).isEqualTo("integer");
        assertThat(creditDelta.path("minimum").asLong()).isEqualTo(-9_007_199_254_740_991L);
        assertThat(creditDelta.path("maximum").asLong()).isEqualTo(9_007_199_254_740_991L);

        Path snapshot = Path.of(
                System.getProperty("xa.mass.repository.root")
        ).resolve("frontend/public/reference/openapi.json");
        assertThat(snapshot)
                .withFailMessage(
                        "OpenAPI snapshot is missing; run "
                                + ".\\gradlew.bat "
                                + ":server_jvm:exportOpenApiSnapshot"
                )
                .exists();
        assertThat(Files.readString(snapshot, StandardCharsets.UTF_8))
                .withFailMessage(
                        "OpenAPI snapshot drifted; run "
                                + ".\\gradlew.bat "
                                + ":server_jvm:exportOpenApiSnapshot"
                )
                .isEqualTo(OpenApiSnapshotSupport.canonicalize(response.body()));
    }

    private void assertPositiveOptionalBound(
            JsonNode schemas, Class<?> requestType, String property, Long maximum
    ) {
        var requestSchema = schemas.path(requestType.getSimpleName());
        var propertySchema = requestSchema.path("properties").path(property);
        assertThat(propertySchema.path("type").asText()).isEqualTo("integer");
        assertThat(propertySchema.path("format").asText()).isEqualTo("int64");
        assertThat(propertySchema.path("minimum").asLong()).isEqualTo(1);
        requestSchema.path("required").forEach(required ->
                assertThat(required.asText()).isNotEqualTo(property));

        assertThat(validator.validateValue(requestType, property, 0L))
                .extracting(violation -> violation.getPropertyPath().toString())
                .containsExactly(property);
        assertThat(validator.validateValue(requestType, property, 1L)).isEmpty();
        assertThat(validator.validateValue(requestType, property, null)).isEmpty();
        if (maximum == null) {
            assertThat(propertySchema.has("maximum")).isFalse();
            assertThat(validator.validateValue(requestType, property, Long.MAX_VALUE)).isEmpty();
        } else {
            assertThat(propertySchema.path("maximum").asLong()).isEqualTo(maximum);
            assertThat(validator.validateValue(requestType, property, maximum)).isEmpty();
            assertThat(validator.validateValue(requestType, property, maximum + 1))
                    .extracting(violation -> violation.getPropertyPath().toString())
                    .containsExactly(property);
        }
    }

    private static Set<String> expectedResponseCodes(String tag, String path, String method) {
        var codes = new java.util.HashSet<>(operationResponseCodes(tag, path, method));
        if (!com.xa.mass.server.api.AccessKeyFilter.exemptTemplate(method, path)) codes.add("401");
        return codes;
    }

    private static Set<String> operationResponseCodes(String tag, String path, String method) {
        if (path.equals("/api/v1/chat/catalog")) return Set.of("200", "403");
        if (path.equals("/api/v1/chat/turns/{turnId}")) return method.equals("delete")
                ? Set.of("204", "403") : Set.of("200", "400", "403", "409", "429", "503");
        if (path.endsWith("/workers:prepare") || path.endsWith("/workers:prepare-batch")) {
            return Set.of("200", "400", "401", "403", "503");
        }
        if (path.equals("/api/v1/worker-groups/{workerGroupId}") && "delete".equals(method)) {
            return Set.of("200", "400", "403", "409", "503");
        }
        if (path.equals("/api/v1/worker-groups")
                || path.equals("/api/v1/worker-groups/{workerGroupId}:register")
                || path.equals("/api/v1/worker-groups/{workerGroupId}")
                || path.equals("/api/v1/worker-groups/{workerGroupId}/workers/{workerId}")) {
            return Set.of("200", "400", "403", "503");
        }
        if (path.endsWith("/connection-control")) return "put".equals(method)
                ? Set.of("200", "400", "403", "409", "503") : Set.of("200", "400", "403", "503");
        if (path.equals("/api/v1/runtime-view/worker-groups/bindings")) return Set.of("200");
        if (path.equals("/api/v1/runtime-view/worker-pools/summary")) return Set.of("200", "403");
        if (path.equals("/api/v1/runtime-view/worker-groups/{workerGroupId}/pools:observe")) {
            return Set.of("200", "400", "403");
        }
        if (path.startsWith("/api/v1/users/{userId}/credits")) return "post".equals(method)
                ? Set.of("200", "400", "403", "404", "409", "503") : Set.of("200", "400", "403", "404", "503");
        if (ApiTags.USERS.equals(tag)) {
            if (path.equals("/api/v1/me")) return Set.of("200", "400", "403");
            return "get".equals(method) ? Set.of("200", "400") : Set.of("200", "400", "403", "409");
        }
        if (path.equals("/api/v1/pools/{poolName}") && "delete".equals(method)) {
            return Set.of("204", "400", "403", "409", "503");
        }
        if (path.equals("/api/v1/pools") && "post".equals(method)) {
            return Set.of("200", "400", "403", "409", "503");
        }
        if (path.equals("/api/v1/pools") && "get".equals(method)) {
            return Set.of("200", "400", "403", "503");
        }
        if (path.equals("/api/v1/projects/{projectId}") && "delete".equals(method)) {
            return Set.of("204", "400", "403", "409", "503");
        }
        if ((path.equals("/api/v1/projects") && "post".equals(method))
                || (path.equals("/api/v1/projects/{projectId}") && "put".equals(method))) {
            return Set.of("200", "400", "403", "409", "503");
        }
        if (path.startsWith("/api/v1/tasks") || path.startsWith("/api/v1/projects") || path.startsWith("/api/v1/runtime-view/tasks") || path.startsWith("/api/v1/storage/tasks")) return Set.of("200", "400", "403", "503");
        if (!ApiTags.WORKER_DELIVERY.equals(tag)) {
            return Set.of("200", "400", "503");
        }
        if (path.endsWith("/direct-calls")) {
            return Set.of("200", "400", "429", "503");
        }
        if (path.endsWith("/commands:poll")) {
            return Set.of("200", "204", "400", "503");
        }
        if (path.endsWith("/workers/{workerId}/results")
                || path.endsWith("/results:append")) {
            return Set.of("202", "400", "503");
        }
        if (path.endsWith("/commands:consume")) {
            return Set.of("200", "400", "503");
        }
        throw new AssertionError("Unclassified Worker Delivery path: " + path);
    }

    private URI endpoint(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
