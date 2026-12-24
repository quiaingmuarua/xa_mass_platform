package com.xa.mass.kernel.pacer;

import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerMatching;
import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.kernel.delivery.TaskEvidenceRuntime;
import com.xa.mass.kernel.delivery.WorkerCommandRuntime;
import com.xa.mass.kernel.pacer.dispatch.DispatchConvergenceRuntime;
import com.xa.mass.kernel.pacer.result.ResultConvergenceRuntime;
import com.xa.mass.kernel.score.TaskItemScoreBandCore;
import com.xa.mass.kernel.score.TaskScoreBandCore;
import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.kernel.serviceability.WorkerServiceabilityRuntime;
import com.xa.mass.kernel.task.DefaultTaskItemResultEvents;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.worker.DefaultWorkerExecutionResultEvents;
import com.xa.mass.kernel.worker.DefaultWorkerServiceabilityEvents;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * The single external assembly and lifecycle boundary for all production
 * Kernel Pacers.
 *
 * <p>The runtime owns only fixed policy selection and Pacer threads. The
 * mechanical owners supplied to {@link #assemble} retain their own lifecycle
 * and storage ownership.</p>
 */
public final class KernelPacerRuntime {

    /** One explicitly assembled service. Metadata keys are supplied by the trusted Server assembly. */
    public record RefillPlan(String group, Map<String, String> requiredMetadata, String absentKey,
                             String creationKey, RefillTarget original, long revision,
                             List<RefillTarget> replacements) {
        public RefillPlan {
            requiredMetadata = Map.copyOf(requiredMetadata);
            replacements = List.copyOf(replacements);
            if (requiredMetadata.isEmpty() || replacements.size() > 100
                    || !original.target().query().isEmpty()
                    || replacements.stream().anyMatch(t -> !original.poolName().equals(t.poolName())))
                throw new IllegalArgumentException("Invalid service refill scope");
        }

        public boolean owns(TaskRuntime.TaskDescriptor descriptor) {
            var metadata = descriptor.metadata();
            return group.equals(descriptor.workerGroupId())
                    && descriptor.idleDisposition() == TaskRuntime.TaskIdleDisposition.PARK_WHEN_IDLE
                    && descriptor.name() == null
                    && descriptor.refill().size() == 1 && original.equals(descriptor.refill().getFirst())
                    && metadata.size() == requiredMetadata.size() + 1
                    && !metadata.containsKey(absentKey) && metadata.containsKey(creationKey)
                    && metadata.entrySet().containsAll(requiredMetadata.entrySet());
        }
    }

    /** Last successful shortage observation, never a reservation or a source of demand. */
    public record RefillRound(long revision, long observedAtMillis, boolean active, List<RefillTarget> others) {
        public RefillRound { others = List.copyOf(others); }
    }

    public static final class RefillControl {
        private volatile RefillPlan plan;
        private volatile RefillRound last;

        public void publish(RefillPlan value) { plan = Objects.requireNonNull(value); }
        public RefillPlan current() { return plan; }
        public void observed(RefillRound value) { last = value; }
        public RefillRound lastRound() { return last; }
    }

    /** Best-effort source observation, not execution truth or a delivery acknowledgement. */
    public record WorkerObservation(
            String workerGroupId,
            List<String> workerIds,
            long observedAtMillis,
            String messageEventName,
            String observationEventName
    ) {
        public WorkerObservation {
            Objects.requireNonNull(workerGroupId, "workerGroupId");
            workerIds = List.copyOf(workerIds);
            Objects.requireNonNull(messageEventName, "messageEventName");
            Objects.requireNonNull(observationEventName, "observationEventName");
        }
    }

    /**
     * Best-effort notice that these Items' Result content or Dispatch-terminal failure
     * marker was just stored. It carries no Result, is not Result truth and may be lost;
     * readers still load stored Results through their Owner.
     */
    public record ResultObservation(
            String taskId,
            List<String> messageIds
    ) {
        public ResultObservation {
            Objects.requireNonNull(taskId, "taskId");
            messageIds = List.copyOf(messageIds);
        }
    }

    /**
     * Passive, best-effort batch telemetry sink for Pacer rounds and Result lanes.
     * Callbacks must be non-blocking; ordinary sink exceptions are ignored and never
     * affect scheduling, claiming, or Result handling.
     */
    public interface MetricsSink {
        MetricsSink NOOP = new MetricsSink() {};

        default void onDispatchRound(
                String producer,
                int outputCount,
                long durationNanos,
                boolean failed
        ) {}

        default void onResultBatch(
                String lane,
                int batchSize,
                long durationNanos,
                boolean failed
        ) {}

        default void onResultConsumeFailure(String lane) {}
    }

    public enum PolicyPreset {
        DEFAULT,
        SERVICEABILITY_DEFAULT,
        SCENARIO_LAB,
        RUNTIME_BOUNDARY_PROOF
    }

    public enum State {
        STOPPED,
        STARTING,
        RUNNING,
        FAILED,
        STOPPING
    }

    public record Snapshot(
            State state,
            String resultConvergenceState,
            String dispatchConvergenceState
    ) {
        public Snapshot {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(
                    resultConvergenceState,
                    "resultConvergenceState"
            );
            Objects.requireNonNull(
                    dispatchConvergenceState,
                    "dispatchConvergenceState"
            );
        }
    }

    private final Duration shutdownTimeout;
    private final ResultConvergenceRuntime resultConvergence;
    private final DispatchConvergenceRuntime dispatchConvergence;
    private State state = State.STOPPED;

    KernelPacerRuntime(
            Duration shutdownTimeout,
            ResultConvergenceRuntime resultConvergence,
            DispatchConvergenceRuntime dispatchConvergence
    ) {
        this.shutdownTimeout = requirePositive(
                shutdownTimeout,
                "shutdownTimeout"
        );
        this.resultConvergence = Objects.requireNonNull(
                resultConvergence,
                "resultConvergence"
        );
        this.dispatchConvergence = Objects.requireNonNull(
                dispatchConvergence,
                "dispatchConvergence"
        );
    }

    public static KernelPacerRuntime assemble(
            PolicyPreset policyPreset,
            Duration shutdownTimeout,
            int assignmentBatchLimit,
            Map<String, Duration> executionLeaseByGroup,
            int failedOutcomeTag,
            int successOutcomeTag,
            TaskEvidenceRuntime taskEvidence,
            TaskRuntime taskRuntime,
            TaskScoreBandCore taskScores,
            TaskItemScoreBandCore itemScores,
            TaskResourceCatalog taskCatalog,
            WorkerScoreCore workerScores,
            WorkerResourceCatalog workerCatalog,
            WorkerCommandRuntime workerCommands,
            WorkerServiceabilityRuntime serviceability,
            WorkerMatching workerMatching,
            RefillControl refillControl,
            BiFunction<String, Map<String, Long>, Set<String>> networkEvidenceFilter,
            Consumer<WorkerObservation> workerObservations,
            Consumer<ResultObservation> resultObservations
    ) {
        if (assignmentBatchLimit < 1 || assignmentBatchLimit > 1_000) {
            throw new IllegalArgumentException("assignmentBatchLimit must be in 1..1000");
        }
        KernelPacerPolicyConfig policy = KernelPacerPolicyConfig.forPreset(
                Objects.requireNonNull(policyPreset, "policyPreset")
        );
        ResultConvergenceRuntime resultConvergence =
                ResultConvergenceRuntime.assemble(
                        policy.preset(),
                        taskEvidence,
                        new DefaultTaskItemResultEvents(
                                taskRuntime,
                                itemScores,
                                successOutcomeTag
                        ),
                        new DefaultWorkerExecutionResultEvents(
                                workerScores
                        ),
                        new DefaultWorkerServiceabilityEvents(
                                workerScores,
                                policy.activationFloorMillis()
                        ),
                        workerCatalog,
                        networkEvidenceFilter,
                        serviceability,
                        resultObservations,
                        workerObservations
                );
        DispatchConvergenceRuntime dispatchConvergence =
                DispatchConvergenceRuntime.assemble(
                        policy.preset(),
                        policy.hotEligibilityFloorMillis(),
                        assignmentBatchLimit,
                        executionLeaseByGroup,
                        failedOutcomeTag,
                        taskScores,
                        itemScores,
                        taskCatalog,
                        workerScores,
                        workerCatalog,
                        taskRuntime,
                        workerCommands,
                        serviceability,
                        new ResultContextCodec(),
                        workerMatching,
                        refillControl,
                        resultConvergence::initialNetworkEvidencePending,
                        workerObservations,
                        resultObservations
                );
        return new KernelPacerRuntime(
                shutdownTimeout,
                resultConvergence,
                dispatchConvergence
        );
    }

    public void setMetricsSink(MetricsSink metricsSink) {
        MetricsSink nonNull = Objects.requireNonNull(metricsSink, "metricsSink");
        resultConvergence.setMetricsSink(nonNull);
        dispatchConvergence.setMetricsSink(nonNull);
    }

    public synchronized void start() {
        if (state != State.STOPPED) {
            throw new IllegalStateException(
                    "operation=kernelPacer.start invalid state=" + state
            );
        }
        state = State.STARTING;
        boolean resultStarted = false;
        boolean dispatchStarted = false;
        try {
            resultConvergence.start();
            resultStarted = true;
            dispatchConvergence.start();
            dispatchStarted = true;
            state = State.RUNNING;
        } catch (RuntimeException failure) {
            rollbackStarted(
                    failure,
                    resultStarted,
                    dispatchStarted
            );
            state = State.FAILED;
            throw failure;
        }
    }

    public synchronized void stop() {
        if (state == State.STOPPED) {
            return;
        }
        state = State.STOPPING;
        RuntimeException firstFailure = null;
        long deadline = System.nanoTime() + shutdownTimeout.toNanos();
        try {
            dispatchConvergence.stop(remainingMillis(deadline));
        } catch (RuntimeException failure) {
            firstFailure = failure;
        }
        try {
            resultConvergence.stop(remainingMillis(deadline));
        } catch (RuntimeException failure) {
            firstFailure = accumulate(firstFailure, failure);
        }
        if (firstFailure == null) {
            state = State.STOPPED;
            return;
        }
        state = State.FAILED;
        throw firstFailure;
    }

    public synchronized boolean isRunning() {
        refreshUnexpectedExit();
        return state == State.RUNNING;
    }

    public synchronized Snapshot snapshot() {
        refreshUnexpectedExit();
        return new Snapshot(
                state,
                resultConvergence.state(),
                dispatchConvergence.state()
        );
    }

    private void refreshUnexpectedExit() {
        if (state == State.RUNNING
                && (!resultConvergence.isRunning()
                || !dispatchConvergence.isRunning())) {
            state = State.FAILED;
        }
    }

    private void rollbackStarted(
            RuntimeException startFailure,
            boolean resultStarted,
            boolean dispatchStarted
    ) {
        long deadline = System.nanoTime() + shutdownTimeout.toNanos();
        if (dispatchStarted) {
            stopForRollback(
                    startFailure,
                    () -> dispatchConvergence.stop(
                            remainingMillis(deadline)
                    )
            );
        }
        if (resultStarted) {
            stopForRollback(
                    startFailure,
                    () -> resultConvergence.stop(remainingMillis(deadline))
            );
        }
    }

    private static void stopForRollback(
            RuntimeException startFailure,
            Runnable stop
    ) {
        try {
            stop.run();
        } catch (RuntimeException rollbackFailure) {
            startFailure.addSuppressed(rollbackFailure);
        }
    }

    private static RuntimeException accumulate(
            RuntimeException first,
            RuntimeException next
    ) {
        if (first == null) {
            return next;
        }
        first.addSuppressed(next);
        return first;
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(
                1,
                Duration.ofNanos(Math.max(
                        1,
                        deadlineNanos - System.nanoTime()
                )).toMillis()
        );
    }

    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }
}
