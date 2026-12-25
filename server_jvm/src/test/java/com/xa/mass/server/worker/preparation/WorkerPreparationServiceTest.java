package com.xa.mass.server.worker.preparation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.*;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.worker.endpoint.*;
import com.xa.mass.server.worker.endpoint.WorkerEndpointDirectory.Endpoint;
import com.xa.mass.server.worker.identity.*;
import java.net.URI;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WorkerPreparationServiceTest {
    @Test void providerGroupsKeepOldIdentityAndExactPaths() {
        var groups = new WorkerProviderAdmission("", List.of("chat-workers", "llm-host-managers"));
        for (String group : List.of("chat-workers", "llm-host-managers")) {
            assertThat(groups.accepts(group)).isTrue();
            String prefix = "/api/v1/worker-groups/" + group + "/workers:";
            assertThat(groups.requiresKey(prefix + "prepare")).isTrue();
            assertThat(groups.requiresKey(prefix + "prepare-batch")).isTrue();
            assertThat(groups.requiresKey(prefix + "prepare/other")).isFalse();
        }
        assertThat(groups.accepts("other")).isFalse();
        assertThatThrownBy(() -> new WorkerProviderAdmission("old", List.of("new")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WorkerProviderAdmission("", List.of("a","a")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private final WorkerIdentityService identities = mock(WorkerIdentityService.class);
    private final WorkerResourceCatalog catalog = mock(WorkerResourceCatalog.class);
    private final WorkerEndpointDirectory endpoints = mock(WorkerEndpointDirectory.class);
    private final com.xa.mass.server.worker.connection.WorkerConnectionControlStore controls = mock(com.xa.mass.server.worker.connection.WorkerConnectionControlStore.class);
    private final WorkerPreparationService service = new WorkerPreparationService(identities, endpoints, catalog, controls);
    private final Endpoint endpoint = new Endpoint( WorkerTransportType.WEBSOCKET,
            URI.create("ws://127.0.0.1:18083/connect"));

    @BeforeEach
    void setup() {
        when(controls.readAllAsync(anyString(), anyList())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(Map.of()));
        when(identities.registrationKey(eq(WorkerRegistrationKind.CLIENT_KEY), anyMap()))
                .thenAnswer(call -> ((Map<?, ?>) call.getArgument(1)).get("clientWorkerKey"));
        when(catalog.getWorkerGroupDescriptors(List.of("group"))).thenReturn(Map.of(
                "group", new WorkerGroupDescriptor("group", Map.of(), Set.of())));
        when(endpoints.defaultEndpointId(WorkerTransportType.WEBSOCKET)).thenReturn("default");
        when(endpoints.find("default")).thenReturn(endpoint);
        when(identities.registerAll(eq("group"), anyList())).thenAnswer(call -> call.getArgument(1));
        when(catalog.registerWorkers(eq("group"), anyList(), eq("default"))).thenAnswer(call -> {
            Map<String, WorkerRegistrationResult> result = new LinkedHashMap<>();
            ((List<String>) call.getArgument(1)).forEach(id -> result.put(id,
                    new WorkerRegistrationResult(RegistrationStatus.OK, "default", null)));
            return result;
        });
    }

    private List<WorkerPreparationService.PreparationResult> prepare(List<Map<String, Object>> properties) {
        return service.prepareAll("group", WorkerRegistrationKind.CLIENT_KEY, WorkerTransportType.WEBSOCKET, properties);
    }

    @Test
    void providerRegistrationRequiresAUserGrantAndUsesOnlyItsConfiguredWebSocketGroup() {
        var restricted = new WorkerPreparationService(identities, endpoints, catalog, controls,
                new WorkerProviderAdmission("", List.of("group", "other")));
        var directory = com.xa.mass.server.testing.TaskCallers.directory(
                new com.xa.mass.server.user.UserDirectory.User("1002", "Provider", "operator", List.of(), List.of("group")));
        var provider = directory.findCaller("1002");
        var properties = List.of(Map.<String, Object>of("clientWorkerKey", "blue"));
        var kind = WorkerRegistrationKind.CLIENT_KEY;
        var ws = WorkerTransportType.WEBSOCKET;
        when(identities.registerAll("group", List.of("blue"), "1002")).thenReturn(List.of("worker"));
        assertCode(() -> restricted.prepareAll("group", kind, ws, properties), ServerErrorCode.UNAUTHENTICATED);
        assertCode(() -> restricted.prepareAll("group", kind, ws, properties, directory.findCaller("seedadmin")),
                ServerErrorCode.TASK_ACCESS_DENIED);
        assertCode(() -> restricted.prepareAll("other", kind, ws, properties, provider), ServerErrorCode.TASK_ACCESS_DENIED);
        assertCode(() -> restricted.prepareAll("group", kind, WorkerTransportType.POLLING, properties, provider),
                ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST);
        assertThat(restricted.prepareAll("group", kind, ws, properties, provider).getFirst().workerId()).isEqualTo("worker");
    }

    @Test
    void validatesThenReadsGroupAndDefaultBeforeOneIdentityAndCatalogBatch() {
        var properties = java.util.stream.IntStream.range(0, 100)
                .mapToObj(i -> Map.<String, Object>of("clientWorkerKey", "worker-" + i)).toList();
        var ids = java.util.stream.IntStream.range(0, 100).mapToObj(i -> "worker-" + i).toList();
        assertThat(prepare(properties)).extracting(WorkerPreparationService.PreparationResult::workerId)
                .containsExactlyElementsOf(ids);
        var order = inOrder(catalog, endpoints, identities);
        order.verify(catalog).getWorkerGroupDescriptors(List.of("group"));
        order.verify(endpoints).defaultEndpointId(WorkerTransportType.WEBSOCKET);
        order.verify(identities).registerAll("group", ids);
        order.verify(catalog).registerWorkers("group", ids, "default");
    }

    @Test
    void actualEndpointWinsOverNewDefaultAndMustMatchRequestedType() {
        when(catalog.registerWorkers("group", List.of("w"), "default"))
                .thenReturn(Map.of("w", new WorkerRegistrationResult(RegistrationStatus.NOOP, "actual", null)));
        when(endpoints.find("actual")).thenReturn(new Endpoint( WorkerTransportType.WEBSOCKET,
                URI.create("ws://127.0.0.1:19000/actual")));
        assertThat(prepare(List.of(Map.of("clientWorkerKey", "w"))).getFirst().endpointUri())
                .isEqualTo(URI.create("ws://127.0.0.1:19000/actual"));
        when(endpoints.find("actual")).thenReturn(new Endpoint( WorkerTransportType.SOCKET,
                URI.create("tcp://127.0.0.1:19000")));
        assertCode(() -> prepare(List.of(Map.of("clientWorkerKey", "w"))), ServerErrorCode.WORKER_BINDING_CONFLICT);
    }

    @Test
    void missingGroupOrDefaultCreatesNoIdentityRecords() {
        when(catalog.getWorkerGroupDescriptors(List.of("group"))).thenReturn(Map.of());
        assertCode(() -> prepare(List.of(Map.of("clientWorkerKey", "w"))), ServerErrorCode.WORKER_GROUP_NOT_FOUND);
        verify(identities, never()).registerAll(any(), any());
        when(catalog.getWorkerGroupDescriptors(List.of("group"))).thenReturn(Map.of(
                "group", new WorkerGroupDescriptor("group", Map.of(), Set.of())));
        when(endpoints.defaultEndpointId(WorkerTransportType.WEBSOCKET)).thenReturn(null);
        assertCode(() -> prepare(List.of(Map.of("clientWorkerKey", "w"))), ServerErrorCode.WORKER_ENDPOINT_UNAVAILABLE);
        verify(identities, never()).registerAll(any(), any());
        verify(catalog, never()).registerWorkers(any(), any(), any());
    }

    @Test
    void invalidWholeBatchHasNoResourceSideEffects() {
        var duplicate = Map.<String,Object>of("clientWorkerKey", "same");
        assertCode(() -> prepare(List.of(duplicate, duplicate)), ServerErrorCode.INVALID_WORKER_IDENTITY_REQUEST);
        verifyNoInteractions(catalog, endpoints);
        verify(identities, never()).registerAll(any(), any());
    }

    @Test
    void unknownRegistrationCompletionIsRetryableAndRetainsIdentity() {
        when(catalog.registerWorkers("group", List.of("w"), "default"))
                .thenThrow(new IllegalStateException("unknown completion"))
                .thenReturn(Map.of("w", new WorkerRegistrationResult(RegistrationStatus.NOOP, "default", null)));
        assertCode(() -> prepare(List.of(Map.of("clientWorkerKey", "w"))), ServerErrorCode.WORKER_BINDING_UNAVAILABLE);
        assertThat(prepare(List.of(Map.of("clientWorkerKey", "w"))).getFirst().workerId()).isEqualTo("w");
        verify(identities, times(2)).registerAll("group", List.of("w"));
    }

    private static void assertCode(Runnable action, ServerErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ServerException.class,
                error -> assertThat(error.errorCode()).isEqualTo(code));
    }

    @Test
    void batchKeepsHealthyWorkersAndReturnsNoEndpointForCoolingWorker() {
        long until = System.currentTimeMillis() + 60_000;
        when(controls.readAllAsync("group", List.of("cool", "ready"))).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(Map.of(
                "cool", new com.xa.mass.server.worker.connection.WorkerConnectionControlStore.Control(
                        "r", "q", null, until, "maintenance", "admin", 1))));
        var results = prepare(List.of(Map.of("clientWorkerKey", "cool"), Map.of("clientWorkerKey", "ready")));
        assertThat(results).extracting(WorkerPreparationService.PreparationResult::status).containsExactly("cooldown", "prepared");
        assertThat(results.getFirst().endpointUri()).isNull();
        assertThat(results.getFirst().cooldownUntilMillis()).isEqualTo(until);
        assertThat(results.getLast().endpointUri()).isEqualTo(endpoint.publicUri());
    }

    @Test
    void admissionReadFailureDoesNotReturnPreparedEndpoints() {
        when(controls.readAllAsync(anyString(), anyList())).thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("offline")));
        assertCode(() -> prepare(List.of(Map.of("clientWorkerKey", "w"))), ServerErrorCode.WORKER_CONNECTION_CONTROL_UNAVAILABLE);
        verify(catalog).registerWorkers("group", List.of("w"), "default");
    }
}
