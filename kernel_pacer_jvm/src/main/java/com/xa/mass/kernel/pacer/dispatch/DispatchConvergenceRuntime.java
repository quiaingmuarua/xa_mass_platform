package com.xa.mass.kernel.pacer.dispatch;

import com.xa.mass.kernel.assignment.WorkerMatching;
import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.kernel.delivery.WorkerCommandRuntime;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.MetricsSink;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.PolicyPreset;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.ResultObservation;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.WorkerObservation;
import com.xa.mass.kernel.score.TaskItemScoreBandCore;
import com.xa.mass.kernel.score.TaskScoreBandCore;
import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.kernel.serviceability.WorkerServiceabilityRuntime;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Module-internal lifecycle bridge for the Dispatch Convergence package.
 *
 * <p>This type is public only so the parent package can assemble the fixed
 * runtime. Consumers outside {@code kernel_pacer_jvm} must use
 * {@code KernelPacerRuntime}.</p>
 */
public final class DispatchConvergenceRuntime {

    private static final long LAB_INTERVAL_MILLIS = 20;
    private static final long BOUNDARY_RECHECK_DELAY_MILLIS = 10;
    private static final long BOUNDARY_HOT_PROBE_STALE_AFTER_MILLIS = 10;
    // Well above the 50ms Refill interval: a candidate keeps its old HOT time, so a
    // shorter age recycles every candidate in the next round before Dispatch takes it.
    private static final long BOUNDARY_CANDIDATE_RECYCLE_AFTER_MILLIS = 1_000;

    private final DispatchMainScheduler mainScheduler;
    private Thread schedulerThread;

    DispatchConvergenceRuntime(DispatchMainScheduler mainScheduler) {
        this.mainScheduler = Objects.requireNonNull(
                mainScheduler,
                "mainScheduler"
        );
    }

    public static DispatchConvergenceRuntime assemble(
            PolicyPreset preset,
            long hotEligibilityFloorMillis,
            int assignmentBatchLimit,
            Map<String, Duration> executionLeaseByGroup,
            int failedOutcomeTag,
            TaskScoreBandCore taskScores,
            TaskItemScoreBandCore itemScores,
            TaskResourceCatalog taskCatalog,
            WorkerScoreCore workerScores,
            WorkerResourceCatalog workerCatalog,
            TaskRuntime taskRuntime,
            WorkerCommandRuntime workerCommands,
            WorkerServiceabilityRuntime serviceability,
            ResultContextCodec resultContextCodec,
            WorkerMatching workerMatching,
            Consumer<WorkerObservation> workerObservations,
            Consumer<ResultObservation> resultObservations
    ) {
        Objects.requireNonNull(preset, "preset");
        Objects.requireNonNull(
                resultContextCodec,
                "resultContextCodec"
        );

        AssignmentDispatchConfig assignment = assignmentConfigForPreset(
                preset
        );
        WorkerServiceabilityDispatchConfig serviceabilityConfig =
                serviceabilityConfigForPreset(
                        preset,
                        hotEligibilityFloorMillis
                );
        // Only HOT-probing presets apply the startup floor to Assignment scans.
        Long assignmentHotFloor = serviceabilityConfig == null
                || !serviceabilityConfig.hotProbeEnabled()
                ? null
                : serviceabilityConfig.hotEligibilityFloorMillis();
        WorkerCandidateSelectionPolicy candidateSelection =
                new WorkerCandidateSelectionPolicy(workerCatalog, workerMatching);
        WorkerEligibilityRefillPolicy refill=new WorkerEligibilityRefillPolicy(workerScores, workerMatching, assignmentHotFloor, assignmentBatchLimit,
                candidateRecycleAfterMillisForPreset(preset),
                System::currentTimeMillis);
        TaskInitializationPolicy initialization =
                new TaskInitializationPolicy(
                        itemScores,
                        taskScores
                );
        TaskAssignmentDispatcher assignmentDispatcher =
                new TaskAssignmentDispatcher(
                        itemScores,
                        workerScores,
                        workerCommands,
                        resultContextCodec,
                        workerObservations
                );
        TaskIdleSettlement idleSettlement = new TaskIdleSettlement(
                taskScores,
                itemScores
        );
        TaskDispatchPolicy dispatch = new TaskDispatchPolicy(
                taskScores,
                itemScores,
                taskRuntime,
                assignmentDispatcher,
                idleSettlement,
                candidateSelection,
                assignmentBatchLimit,
                failedOutcomeTag,
                System::currentTimeMillis,
                executionLeaseByGroup,
                resultObservations
        );
        WorkerServiceabilityDispatchPolicy serviceabilityDispatch =
                serviceabilityConfig == null
                        ? null
                        : new WorkerServiceabilityDispatchPolicy(
                                workerScores,
                                workerCatalog,
                                Objects.requireNonNull(
                                        serviceability,
                                        "serviceability"
                                )
                        );
        DispatchMainScheduler scheduler = new DispatchMainScheduler(
                taskScores,
                taskCatalog,
                initialization,
                dispatch,
                refill,
                serviceabilityDispatch,
                assignment,
                serviceabilityConfig
        );
        return new DispatchConvergenceRuntime(scheduler);
    }

    public void setMetricsSink(MetricsSink metricsSink) {
        mainScheduler.setMetricsSink(metricsSink);
    }

    public synchronized void start() {
        if (schedulerThread != null) {
            throw new IllegalStateException(
                    "Dispatch Convergence is already started"
            );
        }
        Thread started = Thread.ofPlatform()
                .name("dispatch-main-scheduler")
                .daemon(false)
                .unstarted(mainScheduler::run);
        schedulerThread = started;
        try {
            started.start();
        } catch (RuntimeException | Error failure) {
            schedulerThread = null;
            throw failure;
        }
    }

    public void stop(long timeoutMillis) {
        if (timeoutMillis < 1) {
            throw new IllegalArgumentException(
                    "timeoutMillis must be positive"
            );
        }
        Thread current;
        synchronized (this) {
            current = schedulerThread;
            if (current == null) {
                return;
            }
            current.interrupt();
        }
        try {
            current.join(timeoutMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Dispatch Convergence shutdown was interrupted",
                    interrupted
            );
        }
        if (current.isAlive()) {
            throw new IllegalStateException(
                    "Dispatch Main Scheduler did not stop within its budget"
            );
        }
        synchronized (this) {
            if (schedulerThread == current) {
                schedulerThread = null;
            }
        }
    }

    public synchronized boolean isRunning() {
        return schedulerThread != null && schedulerThread.isAlive();
    }

    public synchronized String state() {
        if (schedulerThread == null) {
            return "STOPPED";
        }
        return schedulerThread.isAlive() ? "RUNNING" : "FAILED";
    }

    static AssignmentDispatchConfig assignmentConfigForPreset(
            PolicyPreset preset
    ) {
        return switch (Objects.requireNonNull(preset, "preset")) {
            case SCENARIO_LAB -> AssignmentDispatchConfig.create(
                    LAB_INTERVAL_MILLIS,
                    LAB_INTERVAL_MILLIS
            );
            case DEFAULT, SERVICEABILITY_DEFAULT,
                    RUNTIME_BOUNDARY_PROOF ->
                    AssignmentDispatchConfig.defaults();
        };
    }

    static long candidateRecycleAfterMillisForPreset(PolicyPreset preset) {
        return Objects.requireNonNull(preset, "preset")
                == PolicyPreset.RUNTIME_BOUNDARY_PROOF
                ? BOUNDARY_CANDIDATE_RECYCLE_AFTER_MILLIS
                : WorkerEligibilityRefillPolicy.CANDIDATE_RECYCLE_AFTER_MILLIS;
    }

    static WorkerServiceabilityDispatchConfig
            serviceabilityConfigForPreset(
                    PolicyPreset preset,
                    long hotEligibilityFloorMillis
            ) {
        return switch (Objects.requireNonNull(preset, "preset")) {
            case DEFAULT -> {
                if (hotEligibilityFloorMillis != 0) {
                    throw new IllegalArgumentException(
                            "RECOVERY-only Serviceability must not carry a "
                                    + "HOT floor"
                    );
                }
                yield WorkerServiceabilityDispatchConfig.recoveryOnly();
            }
            case SERVICEABILITY_DEFAULT, SCENARIO_LAB ->
                    WorkerServiceabilityDispatchConfig.defaults(
                            hotEligibilityFloorMillis
                    );
            case RUNTIME_BOUNDARY_PROOF ->
                    new WorkerServiceabilityDispatchConfig(
                            WorkerServiceabilityDispatchConfig
                                    .DEFAULT_INTERVAL_MILLIS,
                            hotEligibilityFloorMillis,
                            BOUNDARY_RECHECK_DELAY_MILLIS,
                            BOUNDARY_HOT_PROBE_STALE_AFTER_MILLIS,
                            WorkerServiceabilityDispatchConfig
                                    .DEFAULT_PROBE_EXCLUDED_ENDPOINT_IDS
                    );
        };
    }
}
