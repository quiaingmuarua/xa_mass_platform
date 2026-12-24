package com.xa.mass.kernel.pacer.dispatch;

import com.xa.mass.kernel.pacer.KernelPacerRuntime.MetricsSink;
import com.xa.mass.kernel.score.TaskScoreBandCore;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

final class DispatchMainScheduler {

    private static final int TASK_BATCH_LIMIT = 100;
    private static final System.Logger LOGGER = System.getLogger(
            DispatchMainScheduler.class.getName()
    );

    private final TaskScoreBandCore taskScores;
    private final TaskResourceCatalog taskCatalog;
    private final TaskInitializationPolicy initialization;
    private final TaskDispatchPolicy dispatch;
    private final WorkerEligibilityRefillPolicy refill;
    private final WorkerServiceabilityDispatchPolicy serviceability;
    private final AssignmentDispatchConfig assignmentConfig;
    private final WorkerServiceabilityDispatchConfig serviceabilityConfig;
    private volatile MetricsSink metricsSink = MetricsSink.NOOP;

    DispatchMainScheduler(
            TaskScoreBandCore taskScores,
            TaskResourceCatalog taskCatalog,
            TaskInitializationPolicy initialization,
            TaskDispatchPolicy dispatch,
            WorkerEligibilityRefillPolicy refill,
            WorkerServiceabilityDispatchPolicy serviceability,
            AssignmentDispatchConfig assignmentConfig,
            WorkerServiceabilityDispatchConfig serviceabilityConfig
    ) {
        this.taskScores = Objects.requireNonNull(taskScores, "taskScores");
        this.taskCatalog = Objects.requireNonNull(
                taskCatalog,
                "taskCatalog"
        );
        this.initialization = Objects.requireNonNull(
                initialization,
                "initialization"
        );
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        this.refill=Objects.requireNonNull(refill,"refill");
        this.serviceability = serviceability;
        this.assignmentConfig = Objects.requireNonNull(
                assignmentConfig,
                "assignmentConfig"
        );
        if (serviceabilityConfig != null && serviceability == null) {
            throw new IllegalArgumentException(
                    "serviceability config requires its dispatch policy"
            );
        }
        if (serviceabilityConfig == null && serviceability != null) {
            throw new IllegalArgumentException(
                    "serviceability policy requires its config"
            );
        }
        this.serviceabilityConfig = serviceabilityConfig;
    }

    void setMetricsSink(MetricsSink metricsSink) {
        this.metricsSink = Objects.requireNonNull(metricsSink, "metricsSink");
    }

    void run() {
        ThreadFactory batchThreads = Thread.ofVirtual()
                .name("dispatch-convergence-batch-", 0)
                .factory();
        ExecutorService executor = Executors.newThreadPerTaskExecutor(
                batchThreads
        );
        try {
            new SchedulerRun(executor, System::nanoTime).execute();
        } finally {
            executor.shutdownNow();
        }
    }

    private List<ObservedTask> loadNormalTasks(
            Map<String, Long> observedScores,
            Set<String> initialTaskIds
    ) {
        List<String> normalTaskIds = observedScores.keySet().stream()
                .filter(taskId -> !initialTaskIds.contains(taskId))
                .toList();
        if (normalTaskIds.isEmpty()) {
            return List.of();
        }
        Map<String, TaskDescriptor> descriptors = Objects.requireNonNull(
                taskCatalog.loadTaskAllocationDescriptors(normalTaskIds),
                "Task catalog returned null descriptors"
        );
        List<ObservedTask> tasks = new ArrayList<>();
        for (String taskId : normalTaskIds) {
            TaskDescriptor descriptor = descriptors.get(taskId);
            if (descriptor == null || !taskId.equals(descriptor.taskId())) {
                continue;
            }
            tasks.add(new ObservedTask(
                    descriptor,
                    observedScores.get(taskId)
            ));
        }
        return List.copyOf(tasks);
    }

    /**
     * Refill roots are NORMAL RUNNING Tasks below idle park, independent of due time. A Task
     * that Dispatch just rewrote into the current slot keeps its supply declarations, so its
     * Workers are never offered while its targets are absent. Descriptors already loaded for
     * Dispatch are reused.
     */
    private List<TaskDescriptor> loadSupplyTasks(List<ObservedTask> normalTasks) {
        Map<String, Long> runningScores = Objects.requireNonNull(
                taskScores.observeNormalRunningTasksAscending(TASK_BATCH_LIMIT),
                "Task score owner returned null NORMAL RUNNING scores"
        );
        LinkedHashMap<String, TaskDescriptor> descriptors = new LinkedHashMap<>();
        normalTasks.forEach(task -> descriptors.put(task.descriptor().taskId(), task.descriptor()));
        List<String> missingTaskIds = runningScores.keySet().stream()
                .filter(taskId -> !descriptors.containsKey(taskId))
                .toList();
        if (!missingTaskIds.isEmpty()) {
            descriptors.putAll(Objects.requireNonNull(
                    taskCatalog.loadTaskAllocationDescriptors(missingTaskIds),
                    "Task catalog returned null descriptors"
            ));
        }
        List<TaskDescriptor> tasks = new ArrayList<>();
        for (String taskId : runningScores.keySet()) {
            TaskDescriptor descriptor = descriptors.get(taskId);
            if (descriptor != null && taskId.equals(descriptor.taskId())) {
                tasks.add(descriptor);
            }
        }
        return List.copyOf(tasks);
    }

    private List<String> loadServiceabilityGroups(
            List<ObservedTask> normalTasks
    ) {
        Map<String, Long> runningScores = Objects.requireNonNull(
                taskScores.observeRunningTasksAscending(TASK_BATCH_LIMIT),
                "Task score owner returned null RUNNING scores"
        );
        LinkedHashMap<String, TaskDescriptor> descriptors =
                new LinkedHashMap<>();
        normalTasks.forEach(task -> descriptors.put(
                task.descriptor().taskId(),
                task.descriptor()
        ));
        List<String> missingTaskIds = runningScores.keySet().stream()
                .filter(taskId -> !descriptors.containsKey(taskId))
                .toList();
        if (!missingTaskIds.isEmpty()) {
            descriptors.putAll(Objects.requireNonNull(
                    taskCatalog.loadTaskAllocationDescriptors(missingTaskIds),
                    "Task catalog returned null descriptors"
            ));
        }
        LinkedHashSet<String> groupIds = new LinkedHashSet<>();
        for (String taskId : runningScores.keySet()) {
            TaskDescriptor descriptor = descriptors.get(taskId);
            if (descriptor != null && taskId.equals(descriptor.taskId())) {
                groupIds.add(descriptor.workerGroupId());
            }
        }
        return List.copyOf(groupIds);
    }

    final class SchedulerRun {

        private final ExecutorService executor;
        private final LongSupplier nanoTime;
        private final CandidateRecycleHints recycleHints;
        private final BlockingQueue<ProducerCompletion> completions =
                new LinkedBlockingQueue<>();
        private final Map<DispatchProducerId, ProducerRuntime> runtimes;

        SchedulerRun(ExecutorService executor, LongSupplier nanoTime) {
            this.executor = Objects.requireNonNull(executor, "executor");
            this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
            this.recycleHints = new CandidateRecycleHints(nanoTime);
            this.runtimes = createRuntimes(
                    assignmentConfig,
                    serviceabilityConfig
            );
        }

        private void execute() {
            try {
                while (isRunning()) {
                    step();
                    if (!isRunning()) {
                        break;
                    }
                    ProducerCompletion completion = waitForWork();
                    if (completion != null) {
                        applyCompletion(completion);
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        /** One scheduler decision, also exercised with a deterministic clock and executor. */
        void step() {
            drainCompletions();
            dispatchEligible();
        }

        private void dispatchEligible() {
            Set<DispatchProducerId> eligible = eligibleProducers();
            if (eligible.isEmpty()) {
                return;
            }
            boolean serviceabilityEligible = eligible.remove(
                    DispatchProducerId.WORKER_SERVICEABILITY
            );
            List<ObservedTask> normalTasks = dispatchDueTasks(eligible);
            if (serviceabilityEligible) {
                scheduleServiceability(normalTasks);
            }
        }

        /** Returns the NORMAL Tasks it loaded, for descriptor reuse by Serviceability. */
        private List<ObservedTask> dispatchDueTasks(
                Set<DispatchProducerId> eligible
        ) {
            if (eligible.isEmpty()) {
                return List.of();
            }
            Map<String, Long> observedScores;
            Map<String, Long> initialScores;
            try {
                observedScores = Objects.requireNonNull(
                        taskScores.acquireSchedulingTasks(
                                TASK_BATCH_LIMIT
                        ),
                        "Task score owner returned null scores"
                );
                initialScores = Objects.requireNonNull(
                        taskScores.filterInitialTaskScores(observedScores),
                        "Task score owner returned null INITIAL scores"
                );
            } catch (RuntimeException failure) {
                deferProducers(eligible);
                logFailure("taskSource", null, 0, failure);
                return List.of();
            }
            scheduleInitialization(eligible, initialScores);

            Set<DispatchProducerId> normalEligible = EnumSet.copyOf(eligible);
            normalEligible.remove(DispatchProducerId.TASK_INITIALIZATION);
            if (normalEligible.isEmpty()) {
                return List.of();
            }

            List<ObservedTask> normalTasks;
            try {
                normalTasks = loadNormalTasks(
                        observedScores,
                        initialScores.keySet()
                );
            } catch (RuntimeException failure) {
                deferProducers(normalEligible);
                logFailure("taskProjection", null, 0, failure);
                return List.of();
            }
            if (normalEligible.remove(DispatchProducerId.ELIGIBILITY_REFILL)) {
                scheduleRefill(normalTasks);
            }
            scheduleNormalProducers(normalEligible, normalTasks);
            return normalTasks;
        }

        /**
         * Serviceability roots are RUNNING Tasks in ascending Score order from the
         * INITIAL slot through idle park, independent of due time, so an idle
         * platform still rechecks the Groups of parked Tasks. A root failure
         * defers only Serviceability.
         */
        private void scheduleServiceability(List<ObservedTask> normalTasks) {
            List<String> workerGroupIds;
            try {
                workerGroupIds = loadServiceabilityGroups(normalTasks);
            } catch (RuntimeException failure) {
                deferProducer(Objects.requireNonNull(
                        runtimes.get(DispatchProducerId.WORKER_SERVICEABILITY),
                        "producer runtime"
                ));
                logFailure(
                        "serviceabilitySource",
                        DispatchProducerId.WORKER_SERVICEABILITY,
                        0,
                        failure
                );
                return;
            }
            startProducer(
                    DispatchProducerId.WORKER_SERVICEABILITY,
                    workerGroupIds.size(),
                    () -> {
                        Objects.requireNonNull(
                                serviceability,
                                "serviceability"
                        ).dispatchProbes(
                                workerGroupIds,
                                Objects.requireNonNull(
                                        serviceabilityConfig,
                                        "serviceabilityConfig"
                                )
                        );
                        return 0;
                    }
            );
        }

        private void scheduleInitialization(
                Set<DispatchProducerId> eligible,
                Map<String, Long> initialScores
        ) {
            if (!eligible.contains(DispatchProducerId.TASK_INITIALIZATION)) {
                return;
            }
            Map<String, Long> immutableScores =
                    Collections.unmodifiableMap(
                            new LinkedHashMap<>(initialScores)
                    );
            startProducer(
                    DispatchProducerId.TASK_INITIALIZATION,
                    immutableScores.size(),
                    () -> {
                        initialization.initialize(immutableScores);
                        return 0;
                    }
            );
        }

        /** A supply-root failure defers only Refill. */
        private void scheduleRefill(List<ObservedTask> normalTasks) {
            List<TaskDescriptor> supplyTasks;
            try {
                supplyTasks = loadSupplyTasks(normalTasks);
            } catch (RuntimeException failure) {
                deferProducer(Objects.requireNonNull(
                        runtimes.get(DispatchProducerId.ELIGIBILITY_REFILL),
                        "producer runtime"
                ));
                logFailure("supplySource", DispatchProducerId.ELIGIBILITY_REFILL, 0, failure);
                return;
            }
            LinkedHashSet<String> groupIds = new LinkedHashSet<>();
            supplyTasks.forEach(task -> groupIds.add(task.workerGroupId()));
            List<String> workerGroupIds = List.copyOf(groupIds);
            recycleHints.retainGroups(workerGroupIds);
            if (supplyTasks.isEmpty()) refill.observeIdle();
            startProducer(DispatchProducerId.ELIGIBILITY_REFILL, supplyTasks.size(), () -> {
                long started=DispatchStageEvent.start();
                int added=0;
                boolean failed=true;
                try {
                    added=refill.refill(workerGroupIds, supplyTasks, recycleHints);
                    failed=false;
                    return added;
                } finally {
                    DispatchStageEvent.batch(started,"REFILL_ROUND",supplyTasks.size(),added,failed);
                    recycleHints.observe();
                }
            });
        }

        private void scheduleNormalProducers(
                Set<DispatchProducerId> eligible,
                List<ObservedTask> normalTasks
        ) {
            if (eligible.contains(DispatchProducerId.TASK_DISPATCH)) {
                startProducer(
                        DispatchProducerId.TASK_DISPATCH,
                        normalTasks.size(),
                        () -> {
                            long started = DispatchStageEvent.start();
                            int published = 0;
                            boolean failed = true;
                            try {
                                published = dispatch.dispatchTasks(normalTasks);
                                failed = false;
                                return published;
                            } finally {
                                DispatchStageEvent.batch(started, "DISPATCH_ROUND", normalTasks.size(), published, failed);
                            }
                        }
                );
            }
        }

        private void startProducer(
                DispatchProducerId producerId,
                int batchSize,
                IntSupplier producer
        ) {
            ProducerRuntime runtime = Objects.requireNonNull(
                    runtimes.get(producerId),
                    "producer runtime"
            );
            if (!isRunning()) {
                return;
            }
            if (batchSize == 0) {
                if (producerId == DispatchProducerId.ELIGIBILITY_REFILL) {
                    // Keep eligibility for the next existing Task observation.
                    // Another full interval can repeatedly miss a paced Task.
                    runtime.waitingForTaskSource = true;
                } else {
                    deferProducer(runtime);
                }
                return;
            }
            runtime.waitingForTaskSource = false;
            runtime.inflight = true;
            try {
                executor.submit(() -> {
                    long startedNanos = nanoTime.getAsLong();
                    int outputCount = 0;
                    Throwable failure = null;
                    try {
                        outputCount = producer.getAsInt();
                    } catch (RuntimeException runtimeFailure) {
                        failure = runtimeFailure;
                    } catch (Error fatalFailure) {
                        failure = fatalFailure;
                        throw fatalFailure;
                    } finally {
                        long durationNanos = Math.max(0L, nanoTime.getAsLong() - startedNanos);
                        recordDispatchRound(runtime.id, outputCount, durationNanos, failure != null);
                        completions.offer(new ProducerCompletion(
                                runtime.id,
                                batchSize,
                                failure
                        ));
                    }
                });
            } catch (RejectedExecutionException failure) {
                runtime.inflight = false;
                throw new IllegalStateException(
                        "Dispatch Convergence executor rejected producer="
                                + runtime.id,
                        failure
                );
            }
        }

        private Set<DispatchProducerId> eligibleProducers() {
            long now = nanoTime.getAsLong();
            Set<DispatchProducerId> eligible = EnumSet.noneOf(
                    DispatchProducerId.class
            );
            runtimes.forEach((producerId, runtime) -> {
                if (runtime.idleAndEligible(now)) {
                    eligible.add(producerId);
                }
            });
            // Waiting for input must not create another source poll or busy loop.
            if (eligible.stream().allMatch(id -> runtimes.get(id).waitingForTaskSource)) {
                eligible.clear();
            }
            return eligible;
        }

        private void drainCompletions() {
            ProducerCompletion completion;
            while ((completion = completions.poll()) != null) {
                applyCompletion(completion);
            }
        }

        private void applyCompletion(ProducerCompletion completion) {
            ProducerRuntime runtime = runtimes.get(completion.id());
            if (runtime == null || !runtime.inflight) {
                throw new IllegalStateException(
                        "Unexpected Dispatch producer completion: "
                                + completion.id()
                );
            }
            runtime.inflight = false;
            deferProducer(runtime);
            if (completion.failure() == null) {
                return;
            }
            if (completion.failure() instanceof Error fatal) {
                throw fatal;
            }
            logFailure(
                    "producer",
                    runtime.id,
                    completion.batchSize(),
                    (RuntimeException) completion.failure()
            );
        }

        private ProducerCompletion waitForWork()
                throws InterruptedException {
            long now = nanoTime.getAsLong();
            long waitNanos = Long.MAX_VALUE;
            boolean inflight = false;
            for (ProducerRuntime runtime : runtimes.values()) {
                if (runtime.waitingForTaskSource) {
                    continue;
                }
                if (runtime.inflight) {
                    inflight = true;
                    continue;
                }
                waitNanos = Math.min(
                        waitNanos,
                        Math.max(0, runtime.nextEligibleNanos - now)
                );
            }
            if (waitNanos == 0) {
                return null;
            }
            if (waitNanos == Long.MAX_VALUE) {
                return inflight ? completions.take() : null;
            }
            return completions.poll(waitNanos, TimeUnit.NANOSECONDS);
        }

        private void deferProducers(Set<DispatchProducerId> producers) {
            producers.forEach(producerId -> deferProducer(
                    Objects.requireNonNull(
                            runtimes.get(producerId),
                            "producer runtime"
                    )
            ));
        }

        private boolean isRunning() {
            return !Thread.currentThread().isInterrupted();
        }

        private void deferProducer(ProducerRuntime runtime) {
            runtime.waitingForTaskSource = false;
            runtime.nextEligibleNanos = Math.addExact(nanoTime.getAsLong(), runtime.intervalNanos);
            if (runtime.id == DispatchProducerId.TASK_DISPATCH)
                DispatchStageEvent.batch(DispatchStageEvent.start(), "DISPATCH_DEFER", 0, 0, false);
        }
    }

    private static Map<DispatchProducerId, ProducerRuntime> createRuntimes(
            AssignmentDispatchConfig assignmentConfig,
            WorkerServiceabilityDispatchConfig serviceabilityConfig
    ) {
        Map<DispatchProducerId, ProducerRuntime> result = new EnumMap<>(
                DispatchProducerId.class
        );
        result.put(
                DispatchProducerId.TASK_INITIALIZATION,
                ProducerRuntime.fromMillis(
                        DispatchProducerId.TASK_INITIALIZATION,
                        assignmentConfig.taskInitializationIntervalMillis()
                )
        );
        result.put(
                DispatchProducerId.TASK_DISPATCH,
                ProducerRuntime.fromMillis(
                        DispatchProducerId.TASK_DISPATCH,
                        assignmentConfig.taskDispatchIntervalMillis()
                )
        );
        result.put(DispatchProducerId.ELIGIBILITY_REFILL,
                ProducerRuntime.fromMillis(DispatchProducerId.ELIGIBILITY_REFILL, 50));
        if (serviceabilityConfig != null) {
            result.put(
                    DispatchProducerId.WORKER_SERVICEABILITY,
                    ProducerRuntime.fromMillis(
                            DispatchProducerId.WORKER_SERVICEABILITY,
                            serviceabilityConfig.intervalMillis()
                    )
            );
        }
        return result;
    }

    private void recordDispatchRound(
            DispatchProducerId producer,
            int outputCount,
            long durationNanos,
            boolean failed
    ) {
        try {
            metricsSink.onDispatchRound(
                    producer.name(),
                    outputCount,
                    durationNanos,
                    failed
            );
        } catch (RuntimeException ignored) {
            // Best-effort telemetry must never affect scheduling.
        }
    }

    private static void logFailure(
            String operation,
            DispatchProducerId producer,
            int batchSize,
            RuntimeException failure
    ) {
        LOGGER.log(
                System.Logger.Level.ERROR,
                "operation=dispatchMainScheduler.{0} producer={1} "
                        + "batchSize={2} failureType={3}",
                operation,
                producer,
                batchSize,
                failure.getClass().getName()
        );
    }

    private static final class ProducerRuntime {
        private final DispatchProducerId id;
        private final long intervalNanos;
        private boolean inflight;
        private boolean waitingForTaskSource;
        private long nextEligibleNanos;

        private ProducerRuntime(
                DispatchProducerId id,
                long intervalNanos
        ) {
            this.id = Objects.requireNonNull(id, "id");
            if (intervalNanos < 1) {
                throw new IllegalArgumentException(
                        "Dispatch producer interval must be positive"
                );
            }
            this.intervalNanos = intervalNanos;
        }

        private static ProducerRuntime fromMillis(
                DispatchProducerId id,
                long intervalMillis
        ) {
            if (intervalMillis < 1) {
                throw new IllegalArgumentException(
                        "Dispatch producer interval must be positive"
                );
            }
            return new ProducerRuntime(
                    id,
                    TimeUnit.MILLISECONDS.toNanos(intervalMillis)
            );
        }

        private boolean idleAndEligible(long nowNanos) {
            return !inflight && nowNanos >= nextEligibleNanos;
        }
    }

    private record ProducerCompletion(
            DispatchProducerId id,
            int batchSize,
            Throwable failure
    ) {
    }
}
