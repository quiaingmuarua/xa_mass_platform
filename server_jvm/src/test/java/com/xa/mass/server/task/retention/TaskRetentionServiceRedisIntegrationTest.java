package com.xa.mass.server.task.retention;

import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.kernel.redis.TaskRedisKeys;
import com.xa.mass.kernel.score.redis.*;
import com.xa.mass.kernel.task.TaskRuntime.*;
import com.xa.mass.kernel.task.redis.*;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.server.api.v1.contract.task.TaskCreateRequest;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.project.*;
import com.xa.mass.server.task.*;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.directory.*;
import com.xa.mass.server.task.result.TaskResultsExportService;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.server.testsupport.RedisTestScope;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import java.sql.SQLException;
import com.xa.mass.server.task.history.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

@Tag("redis-owner")
class TaskRetentionServiceRedisIntegrationTest {
    private static final TaskCaller CALLER = TaskCallers.caller("1000", "admin");
    @TempDir Path files;
    private RedisTestScope scope;
    private RedisClient client;
    private StatefulRedisConnection<String, String> connection;
    private RedisTaskScoreBandCore scores;
    private RedisTaskItemScoreBandCore items;
    private RedisTaskRuntime runtime;
    private RedisTaskResourceCatalog catalog;
    private TaskDirectory directory;
    private TaskCreationRegistry creations;
    private TaskRpcChannelRegistry rpcChannels;
    private com.xa.mass.server.task.credit.TaskCreditStartStore creditStarts;
    private ProjectDirectory projects;
    private WorkerResourceCatalog groups;
    private WorkerMatchingCatalog matching;
    private TaskCreationService creator;
    private TaskHistoryPublisher archive;
    private com.xa.mass.server.assembly.controlplane.RuntimeDatabase database;
    private TaskHistoryStore historyStore;
    private TaskHistoryService history;
    private TaskRetentionProperties properties;
    private TaskResultsExportService exports;
    private final OperationGuard guard = new OperationGuard();
    private final AtomicLong clock = new AtomicLong(2_000_000_000_000L);

    @BeforeEach void start() throws Exception {
        scope = RedisTestScope.create("server_retention");
        client = RedisClient.create(REDIS_URL); connection = client.connect();
        scores = new RedisTaskScoreBandCore(client, scope.keyspace(), clock::get);
        items = new RedisTaskItemScoreBandCore(client, scope.keyspace(), clock::get);
        runtime = new RedisTaskRuntime(client, scores, items, scope.keyspace(), java.time.Duration.ofDays(7).toMillis(), clock::get);
        catalog = new RedisTaskResourceCatalog(client, scope.keyspace());
        creations = new TaskCreationRegistry(client, scope.keyspace());
        rpcChannels = new TaskRpcChannelRegistry(client, scope.keyspace());
        creditStarts = new com.xa.mass.server.task.credit.TaskCreditStartStore(client, scope.keyspace());
        projects = new ProjectDirectory(new ProjectAssemblyProperties(List.of(ProjectDefinition.targeted("p", List.of("g"), null))), List.of());
        groups = mock(WorkerResourceCatalog.class);
        when(groups.getWorkerGroupDescriptors(anyList())).thenReturn(Map.of("g", new WorkerResourceCatalog.WorkerGroupDescriptor("g", Map.of(), Set.of("event"))));
        matching = mock(WorkerMatchingCatalog.class);
        when(matching.normalizeRefill(anyString(), anyList())).thenAnswer(call -> call.getArgument(1));
        directory = new TaskDirectory(client, scope.keyspace(), projects, catalog, scores, groups, guard, runtime);
        creator = new TaskCreationService(groups, matching, runtime, projects, catalog, scores, guard, directory, creations);
        properties = new TaskRetentionProperties(true, Duration.ofHours(1), Duration.ofDays(7), Duration.ofDays(30), Duration.ofHours(1),
                false, Duration.ofHours(1), Duration.ofHours(24));
        database = com.xa.mass.server.assembly.controlplane.PgFixture.open(files);
        historyStore = new TaskHistoryStore(JsonMapper.builder().build(), database);
        archive = new TaskHistoryPublisher(runtime, items, historyStore, scope.keyspace(), properties);
        history = new TaskHistoryService(historyStore, scope.keyspace(), JsonMapper.builder().build(), guard, clock::get);
        exports = new TaskResultsExportService(catalog, scores, runtime, JsonMapper.builder().build(), guard);
    }
    @AfterEach void stop() throws Exception {
        if (database != null) database.close();
        if (connection != null) scope.cleanup(connection.sync());
        if (directory != null) directory.close();
        if (creations != null) creations.close();
        if (rpcChannels != null) rpcChannels.close();
        if (creditStarts != null) creditStarts.close();
        if (runtime != null) runtime.close();
        if (catalog != null) catalog.close();
        if (items != null) items.close();
        if (scores != null) scores.close();
        if (connection != null) connection.close();
        if (client != null) client.shutdown();
    }
    private TaskRetentionService maintenance(TaskHistoryPublisher archive, TaskCreationRegistry registry) {
        return new TaskRetentionService(runtime, catalog, scores, items, directory, registry, rpcChannels, archive, historyStore, scope.keyspace(), guard, properties, creditStarts, clock::get);
    }
    private String historyId(String id) {
        return TaskHistoryStore.historyId(scope.keyspace().base(), id, runtime.loadTaskDataStates(List.of(id)).get(id).frozenAtMillis());
    }
    private String create() {
        return creator.create(CALLER, new TaskCreateRequest("same-request", "p", "g", 1, 1, List.of(), "test", Map.of())).taskId();
    }
    private long closeWithResult(String id) {
        runtime.appendItems(id, List.of(new TaskItem("one", "event", clock.get(), Map.of("number", "one"), 1, clock.get() + 60000, new WorkerQuery("workerId", "w")),
                new TaskItem("pending", "event", clock.get(), Map.of(), 1, clock.get() + 60000, new WorkerQuery("workerId", "w"))));
        runtime.storeTaskItemSuccessResults(id, Map.of("one", new TaskItemSuccessResult(6, clock.get(), "answer")));
        return scores.closeScore(id).score();
    }
    @Test void archivesOriginalInputKeepsCountsThenDeletesAllAndCreatesANewExecution() throws Exception {
        String id = create(); closeWithResult(id);
        var service = maintenance(archive, creations);
        clock.addAndGet(Duration.ofMinutes(59).toMillis());
        assertThat(service.maintain(id, clock.get()).retention().phase()).isEqualTo("OPEN");
        clock.addAndGet(Duration.ofMinutes(1).toMillis());
        assertThat(service.maintain(id, clock.get()).retention().phase()).isEqualTo("RELEASED");
        assertThat(create()).isEqualTo(id);
        assertThat(connection.sync().exists(TaskRedisKeys.items(scope.keyspace(), id), TaskRedisKeys.results(scope.keyspace(), id))).isZero();
        assertThat(items.observeItemScoreCounts(List.of(id)).get(id).total()).isEqualTo(2);
        var preview = history.preview(CALLER, historyId(id));
        assertThat(preview.results()).hasSize(1);
        assertThat(preview.results().getFirst().item().payload()).containsEntry("number", "one");
        var output = history.export(CALLER, historyId(id));
        try { assertThat(Files.readAllLines(output.file())).containsExactly("{\"messageId\":\"one\",\"opaqueResultPayload\":\"answer\"}"); }
        finally { Files.deleteIfExists(output.file()); }
        String historyId = historyId(id);
        clock.addAndGet(Duration.ofDays(7).toMillis());
        assertThat(service.maintain(id, clock.get()).retention().phase()).isEqualTo("PURGED");
        assertThat(directory.contains("p", id)).isFalse();
        assertThat(catalog.loadTaskAllocationDescriptors(List.of(id)).get(id)).isNull();
        assertThat(scores.getScoreStates(List.of(id)).get(id)).isNull();
        assertThat(history.preview(CALLER, historyId).results()).hasSize(1);
        assertThat(history.items(CALLER, historyId, null, 100).entries()).hasSize(2);
        String replacement = create();
        assertThat(replacement).isNotEqualTo(id);
        runtime.storeTaskItemSuccessResults(id, Map.of("one", new TaskItemSuccessResult(9, clock.get(), "old")));
        assertThat(connection.sync().exists(TaskRedisKeys.results(scope.keyspace(), id))).isZero();
        assertThat(create()).isEqualTo(replacement);
    }
    @Test void failedArchiveKeepsRedisAndPublishedArchiveIsReusedAfterReconstruction() throws Exception {
        String id = create(); long score = closeWithResult(id);
        clock.addAndGet(Duration.ofHours(1).toMillis());
        var broken = spy(archive);
        doThrow(new SQLException("disk unavailable")).when(broken).publish(any(), any(), any(), anyLong());
        assertThatThrownBy(() -> maintenance(broken, creations).maintain(id, clock.get())).isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThat(runtime.loadTaskDataStates(List.of(id)).get(id).phase()).isEqualTo(TaskDataPhase.FROZEN);
        assertThat(runtime.loadTaskItemResults(id, List.of("one")).get("one")).isNotNull();
        archive.publish(catalog.loadTaskAllocationDescriptors(List.of(id)).get(id), scores.getScoreStates(List.of(id)).get(id), runtime.loadTaskDataStates(List.of(id)).get(id), clock.get());
        var before = history.get(CALLER, historyId(id));
        var reopened = new TaskHistoryPublisher(runtime, items, historyStore, scope.keyspace(), properties);
        maintenance(reopened, creations).maintain(id, clock.get());
        assertThat(history.get(CALLER, historyId(id))).isEqualTo(before);
        assertThat(scores.getScoreStates(List.of(id)).get(id).score()).isEqualTo(score);
        assertThatThrownBy(() -> exports.preview(CALLER, id)).isInstanceOfSatisfying(com.xa.mass.server.error.ServerException.class,
                error -> assertThat(error.errorCode()).isEqualTo(com.xa.mass.server.error.ServerErrorCode.TASK_RESULTS_ARCHIVED));
    }
    @Test void deletionCanResumeAfterLostAssociationDeleteWithoutErasingTheNewGeneration() {
        String old = create(); closeWithResult(old);
        clock.addAndGet(Duration.ofDays(8).toMillis());
        var interrupted = spy(creations);
        doAnswer(call -> { call.callRealMethod(); throw new IllegalStateException("lost response"); }).when(interrupted).remove(anyString(), eq(old));
        assertThatThrownBy(() -> maintenance(archive, interrupted).maintain(old, clock.get())).isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThat(runtime.loadTaskDataStates(List.of(old)).get(old).phase()).isEqualTo(TaskDataPhase.PURGING);
        assertThat(scores.getScoreStates(List.of(old)).get(old)).isNotNull();
        String next = create();
        assertThat(next).isNotEqualTo(old);
        maintenance(archive, creations).maintain(old, clock.get());
        assertThat(create()).isEqualTo(next);
    }
    @Test void historyFailureAfterReleaseDoesNotBecomeAnEmptyRuntimePreview() throws Exception {
        String id = create(); closeWithResult(id);
        clock.addAndGet(Duration.ofHours(1).toMillis());
        maintenance(archive, creations).maintain(id, clock.get());
        String historyId = historyId(id);
        database.close();
        assertThatThrownBy(() -> history.preview(CALLER, historyId)).isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThatThrownBy(() -> exports.preview(CALLER, id)).isInstanceOfSatisfying(com.xa.mass.server.error.ServerException.class,
                error -> assertThat(error.errorCode()).isEqualTo(com.xa.mass.server.error.ServerErrorCode.TASK_RESULTS_ARCHIVED));
        assertThat(runtime.loadTaskDataStates(List.of(id)).get(id).phase()).isEqualTo(TaskDataPhase.RELEASED);
    }

    @Test void authorizationPrecedesHistoryAndHistoryExpiredTasksDoNotRequirePublication() throws Exception {
        var files = spy(archive);
        var service = maintenance(files, creations);
        assertThatThrownBy(() -> service.run(TaskCallers.caller("1001", "operator", "p"), "unknown"))
                .isInstanceOfSatisfying(com.xa.mass.server.error.ServerException.class, error -> assertThat(error.errorCode()).isEqualTo(com.xa.mass.server.error.ServerErrorCode.TASK_ACCESS_DENIED));
        verifyNoInteractions(files);
        String id = create(); closeWithResult(id);
        clock.addAndGet(Duration.ofDays(31).toMillis());
        service.maintain(id, clock.get());
        verify(files, never()).publish(any(), any(), any(), anyLong());
        assertThat(scores.getScoreStates(List.of(id)).get(id)).isNull();
    }

    @Test void invalidCreationDoesNotLeaveAnUnreachableRequestAssociation() {
        for (var input : List.of(
                new TaskCreateRequest("invalid", "p", "missing", 1, 1, List.of(), "valid", Map.of()),
                new TaskCreateRequest("invalid", "p", "g", 1, 1, List.of(), " ", Map.of()))) {
            assertThatThrownBy(() -> creator.create(CALLER, input)).isInstanceOf(com.xa.mass.server.error.ServerException.class);
            assertThat(creations.find("p", CALLER.identityKey(), "invalid", "raw", "0".repeat(64))).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"publish", "release", "directory", "finish"})
    void resumesAfterEachCommittedStepLosesItsResponse(String step) {
        String id = create(); closeWithResult(id);
        var interruptedRuntime = spy(runtime);
        var interruptedDirectory = spy(directory);
        var interruptedHistory = spy(archive);
        var interrupted = new TaskRetentionService(interruptedRuntime, catalog, scores, items, interruptedDirectory,
                creations, rpcChannels, interruptedHistory, historyStore, scope.keyspace(), guard, properties, creditStarts, clock::get);
        boolean publishing = step.equals("release") || step.equals("publish");
        clock.addAndGet(publishing ? Duration.ofHours(1).toMillis() : Duration.ofDays(8).toMillis());
        if (step.equals("publish")) {
            try {
                doAnswer(call -> { call.callRealMethod(); throw new IllegalStateException("publication response lost"); })
                        .when(interruptedHistory).publish(any(), any(), any(), anyLong());
            } catch (SQLException failure) { throw new AssertionError(failure); }
        } else if (step.equals("release")) doAnswer(call -> {
            call.callRealMethod(); throw new IllegalStateException("release response lost");
        }).when(interruptedRuntime).releaseTaskPayloads(eq(id), anyLong());
        else if (step.equals("directory")) doAnswer(call -> {
            call.callRealMethod(); throw new IllegalStateException("directory response lost");
        }).when(interruptedDirectory).remove("p", id);
        else doAnswer(call -> {
            call.callRealMethod(); throw new IllegalStateException("final response lost");
        }).when(interruptedRuntime).finishTaskPurge(eq(id), anyLong());
        assertThatThrownBy(() -> interrupted.maintain(id, clock.get())).isInstanceOf(com.xa.mass.server.error.ServerException.class);
        var resumed = maintenance(archive, creations).maintain(id, clock.get());
        assertThat(resumed.retention().phase()).isEqualTo(publishing ? "RELEASED" : "PURGED");
        if (publishing) {
            assertThat(create()).isEqualTo(id);
            assertThat(history.preview(CALLER, historyId(id)).results()).hasSize(1);
        } else {
            assertThat(directory.contains("p", id)).isFalse();
            assertThat(create()).isNotEqualTo(id);
        }
    }

    @Test void interruptedSqlPublicationResumesFromTheFrozenSource() throws Exception {
        String id = create(); closeWithResult(id);
        clock.addAndGet(Duration.ofHours(1).toMillis());
        var interruptedRuntime = spy(runtime);
        doReturn(new TaskItemResultPage("42", Map.of("one", TaskItemResult.succeeded("answer"))))
                .when(interruptedRuntime).scanTaskItemResults(eq(id), eq("0"), anyInt());
        doThrow(new IllegalStateException("process interrupted during scan"))
                .when(interruptedRuntime).scanTaskItemResults(eq(id), eq("42"), anyInt());
        var partialArchive = new TaskHistoryPublisher(interruptedRuntime, items, historyStore, scope.keyspace(), properties);
        assertThatThrownBy(() -> maintenance(partialArchive, creations).maintain(id, clock.get()))
                .isInstanceOf(com.xa.mass.server.error.ServerException.class);
        assertThat(runtime.loadTaskDataStates(List.of(id)).get(id).phase()).isEqualTo(TaskDataPhase.FROZEN);
        assertThat(runtime.loadTaskItemResults(id, List.of("one")).get("one")).isNotNull();
        assertThat(historyStore.get(scope.keyspace().base(), historyId(id), clock.get())).isNull();
        maintenance(archive, creations).maintain(id, clock.get());
        assertThat(history.get(CALLER, historyId(id)).resultRows()).isEqualTo(1);
        assertThat(history.get(CALLER, historyId(id)).itemRows()).isEqualTo(2);
    }

    @Test void sweepAdvancesPastArchivedAndFailingPagesAndLaterDeletesThemAll() throws Exception {
        var failing = spy(archive);
        doThrow(new SQLException("unavailable file")).when(failing).publish(
                argThat(task -> task.taskId().equals("page-0101") || task.taskId().equals("page-0102")), any(), any(), anyLong());
        var service = maintenance(failing, creations);
        for (int i = 0; i < 205; i++) {
            String id = "page-%04d".formatted(i);
            runtime.createTask(new TaskDescriptor(id, "g", TaskIdleDisposition.CLOSE_WHEN_IDLE,
                    Map.of("priority", "1", "maxRetryTimes", "1"), List.of(), null, Map.of()));
            scores.closeScore(id);
        }
        clock.addAndGet(Duration.ofHours(1).toMillis());
        for (int i = 0; i < 101; i++) service.maintain("page-%04d".formatted(i), clock.get());
        service.runOnce();
        assertThat(runtime.loadTaskDataStates(List.of("page-0101", "page-0102", "page-0204")))
                .satisfies(states -> {
                    assertThat(states.get("page-0101").phase()).isEqualTo(TaskDataPhase.FROZEN);
                    assertThat(states.get("page-0102").phase()).isEqualTo(TaskDataPhase.FROZEN);
                    assertThat(states.get("page-0204").phase()).isEqualTo(TaskDataPhase.RELEASED);
                });
        clock.addAndGet(Duration.ofDays(7).toMillis());
        service.runOnce();
        assertThat(connection.sync().zcard(TaskRedisKeys.scores(scope.keyspace()))).isEqualTo(2);
        clock.addAndGet(Duration.ofDays(24).toMillis());
        service.runOnce();
        assertThat(connection.sync().zcard(TaskRedisKeys.scores(scope.keyspace()))).isZero();
    }

    @Test void aTaskWhoseHistoryExpiresDuringTraversalIsDeletedWithoutPublication() throws Exception {
        String id = create(); closeWithResult(id);
        clock.addAndGet(properties.historyRetention().toMillis() - 1);
        var observedScores = spy(scores);
        doAnswer(call -> {
            Object page = call.callRealMethod();
            clock.incrementAndGet();
            return page;
        }).when(observedScores).scanTerminalTasks(anyLong(), anyString(), anyInt());
        var files = spy(archive);
        var service = new TaskRetentionService(runtime, catalog, observedScores, items, directory, creations,
                rpcChannels, files, historyStore, scope.keyspace(), guard, properties, creditStarts, clock::get);
        service.runOnce();
        verify(files, never()).publish(any(), any(), any(), anyLong());
        assertThat(scores.getScoreStates(List.of(id)).get(id)).isNull();
    }

    @Test void purgingHasAnExplicitRejectionAndCannotReopenOrRepairTheDirectory() {
        String id = create(); long terminal = closeWithResult(id);
        runtime.beginTaskPurge(id, terminal);
        directory.remove("p", id);
        for (Runnable operation : List.<Runnable>of(() -> create(), () -> directory.ensure(CALLER, id),
                () -> exports.preview(CALLER, id), () -> exports.export(CALLER, id))) {
            assertThatThrownBy(operation::run).isInstanceOfSatisfying(com.xa.mass.server.error.ServerException.class,
                    error -> assertThat(error.errorCode()).isEqualTo(com.xa.mass.server.error.ServerErrorCode.TASK_CLEANUP_IN_PROGRESS));
        }
        assertThat(directory.contains("p", id)).isFalse();
        assertThat(runtime.loadTaskDataStates(List.of(id)).get(id).phase()).isEqualTo(TaskDataPhase.PURGING);
    }

    @Test void closedRpcChannelFreesSlotImmediatelyAndPurgesWithoutWritingSqliteHistory() throws Exception {
        var lifecycleCommands = new com.xa.mass.kernel.task.DefaultTaskLifecycleCommands(scores, catalog);
        var users = TaskCallers.directory(new com.xa.mass.server.user.UserDirectory.User("1000", "Admin", "admin", List.of()));
        var rpcProps = new com.xa.mass.server.task.call.TaskRpcProperties(Duration.ofDays(7), 1000, 1000, 10, 10, 10, 50, 100, 250, Map.of());
        var rpcPrep = new com.xa.mass.server.task.call.TaskRpcPreparationService(
                groups, catalog, runtime, lifecycleCommands, matching, rpcProps, projects, guard, directory, scores, rpcChannels, users);
        var callSubmission = mock(com.xa.mass.server.task.call.TaskCallSubmissionService.class);
        var taskLifecycle = new TaskLifecycleService(lifecycleCommands, catalog, guard, items, scores, runtime, List.of(), rpcChannels, callSubmission);
        var req = new com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest("p", "g", null, Map.of(), List.of());

        String firstId = rpcPrep.ensureRawChannel(CALLER, req).taskId();
        runtime.appendItems(firstId, List.of(new TaskItem("rpc-item", "event", clock.get(), Map.of("k", "v"), 1,
                clock.get() + 60_000, new WorkerQuery("workerId", "w"))));
        runtime.storeTaskItemSuccessResults(firstId, Map.of("rpc-item", new TaskItemSuccessResult(6, clock.get(), "ok")));

        // Close frees the active channel slot immediately and evicts descriptor cache.
        assertThat(taskLifecycle.close(CALLER, firstId).status().wireValue()).isEqualTo("applied");
        verify(callSubmission).evictDescriptor(firstId);
        String secondId = rpcPrep.ensureRawChannel(CALLER, req).taskId();
        assertThat(secondId).isNotEqualTo(firstId);

        // Before grace, retention keeps the closed RPC Task's Redis data intact.
        var service = maintenance(archive, creations);
        clock.addAndGet(Duration.ofMinutes(59).toMillis());
        assertThat(service.maintain(firstId, clock.get()).retention().phase()).isEqualTo("OPEN");
        assertThat(runtime.loadTaskItemResults(firstId, List.of("rpc-item")).get("rpc-item")).isNotNull();

        // At grace, retention runs purge-only Redis cleanup with ZERO SQLite rows and leaves secondId intact.
        clock.addAndGet(Duration.ofMinutes(1).toMillis());
        service.runOnce();
        assertThat(directory.contains("p", firstId)).isFalse();
        assertThat(catalog.loadTaskAllocationDescriptors(List.of(firstId)).get(firstId)).isNull();
        assertThat(scores.getScoreStates(List.of(firstId)).get(firstId)).isNull();
        assertThat(connection.sync().exists(
                TaskRedisKeys.items(scope.keyspace(), firstId),
                TaskRedisKeys.results(scope.keyspace(), firstId),
                TaskRedisKeys.itemScores(scope.keyspace(), firstId))).isZero();
        assertThat(historyStore.list(scope.keyspace().base(), null, null, null, null, 10, clock.get()).entries()).isEmpty();
        assertThat(rpcPrep.ensureRawChannel(CALLER, req).taskId()).isEqualTo(secondId);

        // Admin retention:run immediately purges a closed RPC channel before grace with zero SQLite rows.
        assertThat(taskLifecycle.close(CALLER, secondId).status().wireValue()).isEqualTo("applied");
        var manual = service.run(CALLER, secondId);
        assertThat(manual.outcome().status().wireValue()).isEqualTo("applied");
        assertThat(manual.retention().phase()).isEqualTo("PURGED");
        assertThat(scores.getScoreStates(List.of(secondId)).get(secondId)).isNull();
        assertThat(historyStore.list(scope.keyspace().base(), null, null, null, null, 10, clock.get()).entries()).isEmpty();
    }
}
