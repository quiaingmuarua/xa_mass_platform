package com.xa.mass.server.task.call;

import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.kernel.redis.TaskRedisKeys;
import com.xa.mass.kernel.score.TaskItemScoreBandCore.TaskItemOutcomeTarget;
import com.xa.mass.kernel.score.TaskScoreBandCore.TaskScoreBand;
import com.xa.mass.kernel.score.redis.RedisTaskItemScoreBandCore;
import com.xa.mass.kernel.score.redis.RedisTaskScoreBandCore;
import com.xa.mass.kernel.task.DefaultTaskCallItemSubmission;
import com.xa.mass.kernel.task.DefaultTaskLifecycleCommands;
import com.xa.mass.kernel.task.TaskRuntime.*;
import com.xa.mass.kernel.task.redis.RedisTaskResourceCatalog;
import com.xa.mass.kernel.task.redis.RedisTaskRuntime;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;
import com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.credit.TaskCreditStartStore;
import com.xa.mass.server.task.directory.*;
import com.xa.mass.server.task.directory.TaskRpcChannelRegistry.Phase;
import com.xa.mass.server.task.directory.TaskRpcChannelRegistry.ServiceSlot;
import com.xa.mass.server.task.history.TaskHistoryPublisher;
import com.xa.mass.server.task.history.TaskHistoryStore;
import com.xa.mass.server.task.retention.TaskRetentionProperties;
import com.xa.mass.server.task.retention.TaskRetentionService;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.server.testsupport.RedisTestScope;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;

@Tag("redis-owner")
class ServiceTaskRotationRedisIntegrationTest {
    private final AtomicLong clock = new AtomicLong(System.currentTimeMillis());
    private final RedisTestScope scope = RedisTestScope.create("rpc_rotation");
    private final RedisClient client = RedisClient.create(REDIS_URL);
    private final StatefulRedisConnection<String,String> connection = client.connect();
    private final RedisTaskScoreBandCore scores = new RedisTaskScoreBandCore(client, scope.keyspace(), clock::get);
    private final RedisTaskItemScoreBandCore items = new RedisTaskItemScoreBandCore(client, scope.keyspace(), clock::get);
    private final RedisTaskRuntime runtime = new RedisTaskRuntime(client, scores, items, scope.keyspace(), 600000, clock::get);
    private final RedisTaskResourceCatalog catalog = new RedisTaskResourceCatalog(client, scope.keyspace());
    private final TaskRpcChannelRegistry registry = spy(new TaskRpcChannelRegistry(client, scope.keyspace()));
    private final ProjectDefinition project = ProjectDefinition.targeted("example", List.of("g","control"), "example");
    private final TaskCaller caller = TaskCaller.forProjectService(project);
    private final TaskRpcPrepareRequest request = new TaskRpcPrepareRequest("example", "g", null, Map.of(), List.of());
    private final TaskCallSubmissionService submissions = mock(TaskCallSubmissionService.class);
    private final String logical = "project-rpc-llm-example";
    private TaskDirectory directory;
    private TaskRpcPreparationService preparation;
    private ServiceTaskRotation service;

    @BeforeEach void setup() {
        var guard = new OperationGuard();
        var projects = new ProjectDirectory(new ProjectAssemblyProperties(List.of()), List.of(project));
        var groups = mock(WorkerResourceCatalog.class);
        when(groups.getWorkerGroupDescriptors(List.of("g"))).thenReturn(Map.of("g",
                new WorkerGroupDescriptor("g", Map.of(), Set.of("event"))));
        when(groups.getWorkerGroupDescriptors(List.of("control"))).thenReturn(Map.of("control",
                new WorkerGroupDescriptor("control", Map.of(), Set.of("event"))));
        var matching = mock(WorkerMatchingCatalog.class);
        when(matching.normalizeRefill(anyString(), anyList())).thenReturn(List.of());
        directory = new TaskDirectory(client, scope.keyspace(), projects, catalog, scores, groups, guard, runtime);
        preparation = new TaskRpcPreparationService(groups, catalog, runtime, new DefaultTaskLifecycleCommands(scores, catalog),
                matching, mock(TaskRpcProperties.class), projects, guard, directory, scores, registry, mock(UserDirectory.class));
        var policy = new TaskRetentionProperties(false, Duration.ofSeconds(1), Duration.ofDays(7), Duration.ofDays(30),
                Duration.ofHours(1), Path.of("unused"), false, Duration.ofHours(1), Duration.ofHours(24));
        var retention = new TaskRetentionService(runtime, catalog, scores, items, directory, mock(TaskCreationRegistry.class),
                registry, mock(TaskHistoryPublisher.class), mock(TaskHistoryStore.class), scope.keyspace(), guard, policy,
                mock(TaskCreditStartStore.class), clock::get);
        service = new ServiceTaskRotation(preparation, registry, directory, catalog, scores, items, runtime, submissions,
                retention, guard, policy);
    }

    @AfterEach void stop() {
        scope.cleanup(connection.sync());
        directory.close(); registry.close(); catalog.close(); runtime.close();
        items.close(); scores.close(); connection.close(); client.shutdown();
    }

    private ServiceTaskRotation.Channel restart(boolean enabled) {
        return service.new Channel(caller, logical, request, enabled, 60000,
                () -> Math.max(clock.get(), System.currentTimeMillis()));
    }

    private void park(String id) {
        var state = scores.getScoreStates(List.of(id)).get(id);
        if (state.isInitial()) {
            scores.promoteObservedInitialTasks(Map.of(id, state.score()));
            state = scores.getScoreStates(List.of(id)).get(id);
        }
        scores.parkObservedIdleTask(id, state.score());
        assertThat(scores.getScoreStates(List.of(id)).get(id).isIdleParked()).isTrue();
    }

    private void finish(String id, int count) {
        var submit = new DefaultTaskCallItemSubmission(scores, runtime);
        long now = clock.get();
        for (int base = 0; base < count; base += 100) {
            var batch = new ArrayList<TaskItem>();
            var results = new LinkedHashMap<String,TaskItemSuccessResult>();
            var targets = new LinkedHashMap<String,TaskItemOutcomeTarget>();
            for (int i = base; i < Math.min(base + 100, count); i++) {
                String message = "turn-" + i;
                batch.add(new TaskItem(message, "event", now, Map.of("streamId", "private-token"), 1,
                        now + 5000, new WorkerQuery("workerId", "w")));
                results.put(message, new TaskItemSuccessResult(6, now, "receipt"));
                targets.put(message, new TaskItemOutcomeTarget(6, now));
            }
            assertThat(submit.submit(id, batch).itemResults().values())
                    .allMatch(v -> v.status() == TaskItemAppendStatus.APPENDED);
            runtime.storeTaskItemSuccessResults(id, results);
            items.promoteItemOutcomes(id, targets);
            assertThat(runtime.takeTaskItemResults(id, new ArrayList<>(targets.keySet()))).hasSize(batch.size());
        }
        park(id);
    }

    private void absent(String id) {
        var space = scope.keyspace();
        assertThat(connection.sync().exists(TaskRedisKeys.items(space,id), TaskRedisKeys.results(space,id),
                TaskRedisKeys.itemScores(space,id), TaskRedisKeys.descriptor(space,id))).isZero();
        assertThat(scores.getScoreStates(List.of(id)).get(id)).isNull();
        assertThat(directory.contains("example", id)).isFalse();
    }

    @Test void separateGroupsRetainTheirOwnReservationsAndRefuseDuplicateBinding() {
        var control = new TaskRpcPrepareRequest("example", "control", null, Map.of(), List.of());
        var inference = service.bind(caller, logical, request, true, Duration.ofMinutes(1));
        service.bindGroup(caller, "project-rpc-control", control, true, Duration.ofMinutes(1));
        // Use the same adjustable clock as the Redis test owners to advance through rotation and grace.
        var management = service.new Channel(caller, "project-rpc-control", control, true, 60000,
                clock::get, true);
        assertThatThrownBy(() -> service.bindGroup(caller, "project-rpc-other", request, true, Duration.ofMinutes(1)))
                .isInstanceOf(IllegalStateException.class);
        try (var first = inference.acquire(); var second = management.acquire()) {
            assertThat(second.taskId()).isNotEqualTo(first.taskId());
            assertThat(registry.readService("example", "example").current()).isEqualTo(first.taskId());
            assertThat(registry.readService("example", "example/control").current()).isEqualTo(second.taskId());
            finish(second.taskId(), 1);
            clock.addAndGet(65000);
            management.maintain();
            assertThat(management.observe().otherTaskId()).isEqualTo(second.taskId());
            var afterRestart = service.new Channel(caller, "project-rpc-control", control, true, 60000,
                    clock::get, true);
            try (var resumed = afterRestart.acquire()) {
                assertThat(resumed.taskId()).isEqualTo(management.observe().currentTaskId());
            }
            second.close();
            management.maintain();
            clock.addAndGet(2000);
            management.maintain();
            management.maintain();
            absent(second.taskId());
            assertThat(registry.readService("example", "example/control").other()).isEmpty();
            try (var again = restart(true).acquire()) {
                assertThat(again.taskId()).isEqualTo(first.taskId());
            }
        }
    }

    @Test void threeGenerationsKeepOneIntakeAndAtMostOneDrainingTask() {
        var channel = restart(true);
        channel.maintain();
        assertThat(channel.observe().state()).isEqualTo("NOT_CREATED");
        assertThat(registry.readService("example","example")).isNull();
        var identities = new HashSet<String>();
        for (int n = 0; n < 3; n++) {
            var hold = channel.acquire();
            String id = hold.taskId();
            assertThat(identities.add(id)).isTrue();
            finish(id, 10000);
            assertThat(items.observeItemScoreCounts(List.of(id)).get(id).total()).isEqualTo(10000);
            var space = scope.keyspace();
            var cmd = connection.sync();
            System.out.printf("rotation-load round=%d inputs=%d scores=%d%n", n,
                    cmd.memoryUsage(TaskRedisKeys.items(space,id)), cmd.memoryUsage(TaskRedisKeys.itemScores(space,id)));
            clock.addAndGet(65000);
            channel.maintain();
            assertThat(channel.observe().otherTaskId()).isEqualTo(id);
            String next = channel.observe().currentTaskId();
            assertThat(next).isNotEqualTo(id);
            try (var use = channel.acquire()) { assertThat(use.taskId()).isEqualTo(next); }
            clock.addAndGet(65000);
            channel.maintain();
            assertThat(channel.observe().state()).isEqualTo("DEFERRED");
            assertThat(directory.list("example", null, 5).members()).hasSize(2);
            hold.close(); hold.close();
            channel.maintain();
            assertThat(scores.getScoreStates(List.of(id)).get(id).band()).isEqualTo(TaskScoreBand.TERMINAL);
            clock.addAndGet(2000);
            channel.maintain();
            channel.maintain();
            absent(id);
            verify(submissions, atLeastOnce()).evictDescriptor(id);
            assertThat(channel.observe().currentTaskId()).isEqualTo(next);
            assertThat(channel.observe().otherTaskId()).isNull();
            runtime.storeTaskItemSuccessResults(id, Map.of("turn-0",new TaskItemSuccessResult(6, clock.get(),"late")));
            absent(id);
        }
    }

    @Test void resumeBeforeAndAfterSwitchAndPartiallyRemovedDirectory() {
        var prior = restart(false);
        try (var use = prior.acquire()) { assertThat(use.taskId()).isEqualTo(logical); }
        finish(logical, 1);
        clock.addAndGet(65000);
        var channel = restart(true);
        var plan = preparation.servicePlan(caller, logical, request);
        String next = "rpc-" + "b".repeat(32);
        var slot = new ServiceSlot(plan.fingerprint(), 1, logical, next, Phase.PREPARING);
        registry.publishService("example","example",null,slot);
        preparation.prepareReserved(plan,slot);
        channel.maintain();
        assertThat(channel.observe().currentTaskId()).isEqualTo(next);
        assertThatThrownBy(() -> registry.publishService("example","example",slot,slot.next(logical,"",Phase.SINGLE)))
                .isInstanceOf(ServerException.class);
        channel = restart(false);
        channel.maintain();
        assertThat(channel.observe().state()).isEqualTo("WAITING_FOR_PURGE");
        var score = scores.getScoreStates(List.of(logical)).get(logical).score();
        runtime.beginTaskPurge(logical,score);
        runtime.purgeTaskData(logical,score);
        directory.remove("example",logical);
        channel = restart(false);
        channel.maintain();
        channel = restart(false);
        channel.maintain();
        absent(logical);
        try (var use = channel.acquire()) { assertThat(use.taskId()).isEqualTo(next); }
        assertThat(channel.observe().state()).isEqualTo("DISABLED");
        assertThat(registry.readService("example","example").other()).isEmpty();
    }

    @Test void recoverOnlyTheReservedPreReviewIdentity() {
        String id = "rpc-" + "d".repeat(32);
        var plan = preparation.servicePlan(caller, logical, request);
        registry.publishService("example", "example", null,
                new ServiceSlot(plan.fingerprint(), 1, "", id, Phase.PREPARING));
        scores.initializeScore(id, 0, 100);
        clock.addAndGet(1500);
        var channel = restart(true);
        channel.maintain();
        assertThat(channel.observe().currentTaskId()).isEqualTo(id);
        assertThat(directory.list("example", null, 2).members()).hasSize(1);
        clock.addAndGet(65000);
        channel.maintain();
        assertThat(channel.observe().currentTaskId()).isEqualTo(id);
        assertThat(channel.observe().otherTaskId()).isNull();
        clearInvocations(registry);
        for (int i = 0; i < 1000; i++) {
            try (var use = channel.acquire()) { assertThat(use.taskId()).isEqualTo(id); }
        }
        verifyNoInteractions(registry);
    }

    @Test void fullRunningBudgetRetainsCurrentAndTheSameReservationAcrossRestart() {
        var channel = restart(true);
        String first;
        try (var use = channel.acquire()) { first = use.taskId(); finish(first, 1); }
        for (int i=1; i<100; i++) {
            String id = "unrelated-" + i;
            var initialized = scores.initializeScore(id, 0, 100);
            scores.startObservedPreReviewTask(id, initialized.score(), 1);
        }
        clock.addAndGet(65000);
        channel.maintain();
        assertThat(channel.observe().state()).isEqualTo("BLOCKED");
        try (var use = channel.acquire()) { assertThat(use.taskId()).isEqualTo(first); }
        var reservation = registry.readService("example", "example");
        assertThat(reservation.phase()).isEqualTo(Phase.PREPARING);
        channel.maintain();
        assertThat(registry.readService("example", "example")).isEqualTo(reservation);
        scores.closeScore("unrelated-1");
        var resumed = restart(true);
        resumed.maintain();
        assertThat(resumed.observe().currentTaskId()).isEqualTo(reservation.other());
        assertThat(resumed.observe().otherTaskId()).isEqualTo(first);
        assertThat(scores.getScoreStates(List.of("unrelated-2")).get("unrelated-2").band())
                .isEqualTo(TaskScoreBand.RUNNING_VISIBLE);
    }

    @Test void pauseAndLostReservationCannotRemoveCurrent() {
        var channel = restart(true);
        String id;
        try (var use = channel.acquire()) { id = use.taskId(); finish(id, 1); }
        clock.addAndGet(65000);
        doThrow(new IllegalStateException("before write")).doCallRealMethod()
                .when(registry).publishService(anyString(),anyString(),any(),any());
        channel.maintain();
        try (var use = channel.acquire()) { assertThat(use.taskId()).isEqualTo(id); }
        channel.maintain();
        scores.rewriteSameBandTimeMillis(id, TaskScoreBand.RUNNING_VISIBLE,
                com.xa.mass.kernel.score.TaskScoreBandCore.PAUSE_TIME_MILLIS);
        channel.maintain();
        assertThat(channel.observe().state()).isEqualTo("BLOCKED");
        assertThat(directory.contains("example", id)).isTrue();
        assertThat(scores.getScoreStates(List.of(id)).get(id).band()).isEqualTo(TaskScoreBand.RUNNING_VISIBLE);
    }

    @Test void lostPublicationReplyReusesExactlyOneIdentity() {
        var channel = restart(true);
        try (var use = channel.acquire()) { finish(use.taskId(),1); }
        clock.addAndGet(65000);
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("reply lost");
        }).when(registry).publishService(anyString(),anyString(),any(),any());
        channel.maintain();
        assertThat(channel.observe().state()).isEqualTo("DRAINING");
        assertThat(directory.list("example",null,5).members()).hasSize(2);
        assertThat(channel.observe().currentUses()).isZero();
    }

    @Test void restoredReservationRebuildsTheMissingDirectoryBeforeApproval() {
        var plan = preparation.servicePlan(caller, logical, request);
        var task = "rpc-" + "f".repeat(32);
        registry.publishService("example","example",null,
                new ServiceSlot(plan.fingerprint(),1,"",task,Phase.PREPARING));
        runtime.createTask(plan.expected(task, null));
        assertThat(directory.contains("example", task)).isFalse();
        var channel = restart(true);
        channel.maintain();
        assertThat(channel.observe().currentTaskId()).isEqualTo(task);
        assertThat(directory.contains("example", task)).isTrue();
        assertThat(scores.getScoreStates(List.of(task)).get(task).band()).isEqualTo(TaskScoreBand.RUNNING_VISIBLE);
    }

    @Test void unconfirmedSwitchCannotReplayOrReleaseAnOutstandingUse() {
        var channel = restart(true);
        var active = channel.acquire();
        String old = active.taskId();
        finish(old,1);
        clock.addAndGet(65000);
        doAnswer(call -> {
            call.callRealMethod();
            ServiceSlot next = call.getArgument(3);
            if (next.phase() == Phase.RETIRING) {
                doThrow(new IllegalStateException("read unavailable")).doCallRealMethod()
                        .when(registry).readService("example", "example");
                throw new IllegalStateException("publication unconfirmed");
            }
            return null;
        }).when(registry).publishService(anyString(), anyString(), any(), any());
        channel.maintain();
        assertThat(channel.observe().state()).isEqualTo("UNAVAILABLE");
        assertThatThrownBy(channel::acquire).isInstanceOf(ServerException.class);
        // The replacement was created on the real Server clock, not the artificial first expiry.
        clock.set(System.currentTimeMillis());
        channel.maintain();
        assertThat(channel.observe().otherUses()).isEqualTo(1);
        assertThat(channel.observe().otherTaskId()).isEqualTo(old);
        try (var next = channel.acquire()) { assertThat(next.taskId()).isNotEqualTo(old); }
        active.close();
        channel.maintain();
        assertThat(channel.observe().state()).isEqualTo("WAITING_FOR_PURGE");
        var closed = scores.getScoreStates(List.of(old)).get(old).score();
        runtime.beginTaskPurge(old, closed);
        var resumed = restart(true);
        resumed.maintain();
        absent(old);
        assertThat(resumed.observe().otherTaskId()).isNull();
    }

    @Test void noFurtherSwitchWhenDisabledWithAPendingPreparation() {
        var prior = restart(true);
        String id;
        try (var use = prior.acquire()) { id = use.taskId(); }
        var slot = registry.readService("example","example");
        String unused = "rpc-" + "a".repeat(32);
        registry.publishService("example","example",slot,slot.next(id, unused, Phase.PREPARING));
        var channel = restart(false);
        channel.maintain();
        assertThat(channel.observe().currentTaskId()).isEqualTo(id);
        park(unused);
        channel.maintain();
        var terminal = scores.getScoreStates(List.of(unused)).get(unused).score();
        runtime.beginTaskPurge(unused, terminal);
        runtime.purgeTaskData(unused, terminal);
        directory.remove("example", unused);
        runtime.finishTaskPurge(unused, terminal);
        var resumed = restart(false);
        assertThat(resumed.maintain()).isFalse();
        assertThat(resumed.observe().currentTaskId()).isEqualTo(id);
        assertThat(resumed.observe().otherTaskId()).isNull();
        absent(unused);
    }

    @Test void serviceOnlyAndDeclarationConflictFailsClosed() {
        assertThatThrownBy(() -> service.bind(TaskCallers.caller("proof","admin"), logical, request, true,
                Duration.ofHours(6))).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> service.bind(caller, logical, request,true,Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        var active = restart(true);
        try (var old = active.acquire()) {
            var mismatch = service.new Channel(caller,logical+"-different",request,true,60000,clock::get);
            assertThatThrownBy(mismatch::acquire).isInstanceOf(ServerException.class);
            assertThat(mismatch.observe().state()).isEqualTo("UNAVAILABLE");
            assertThat(directory.contains("example",old.taskId())).isTrue();
        }
    }
}
