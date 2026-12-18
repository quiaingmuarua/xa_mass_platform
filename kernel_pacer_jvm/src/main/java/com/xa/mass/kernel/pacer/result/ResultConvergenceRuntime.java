package com.xa.mass.kernel.pacer.result;

import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.kernel.delivery.TaskEvidenceRuntime;
import com.xa.mass.kernel.delivery.TaskEvidenceRuntime.TaskEvidenceType;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.MetricsSink;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.PolicyPreset;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.ResultObservation;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.WorkerObservation;
import com.xa.mass.kernel.serviceability.WorkerServiceabilityRuntime;
import com.xa.mass.kernel.task.TaskItemResultEvents;
import com.xa.mass.kernel.worker.WorkerExecutionResultEvents;
import com.xa.mass.kernel.worker.WorkerServiceabilityEvents;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Module-internal lifecycle bridge for the Result Convergence package.
 *
 * <p>This type is public only so the parent package can assemble the fixed
 * runtime. Consumers outside {@code kernel_pacer_jvm} must use
 * {@code KernelPacerRuntime}.</p>
 */
public final class ResultConvergenceRuntime {

    private static final long LAB_INTERVAL_MILLIS = 20;
    private static final int BOUNDARY_RESULT_REPORT_LIMIT = 100;

    private final ResultConvergenceApplication application;
    private final long evidenceMaxAgeMillis;

    private ResultConvergenceRuntime(
            ResultConvergenceApplication application, long evidenceMaxAgeMillis
    ) {
        this.application = Objects.requireNonNull(
                application,
                "application"
        );
        this.evidenceMaxAgeMillis = evidenceMaxAgeMillis;
    }

    public static ResultConvergenceRuntime assemble(
            PolicyPreset preset,
            TaskEvidenceRuntime taskEvidence,
            TaskItemResultEvents taskItemEvents,
            WorkerExecutionResultEvents workerExecutionEvents,
            WorkerServiceabilityEvents workerServiceabilityEvents,
            WorkerResourceCatalog workerCatalog,
            BiFunction<String, Map<String, Long>, Set<String>> networkEvidenceFilter,
            WorkerServiceabilityRuntime serviceability,
            Consumer<ResultObservation> resultObservations
    ) {
        return assemble(
                preset,
                taskEvidence,
                taskItemEvents,
                workerExecutionEvents,
                workerServiceabilityEvents,
                workerCatalog,
                networkEvidenceFilter,
                serviceability,
                resultObservations,
                ignored -> { }
        );
    }

    public static ResultConvergenceRuntime assemble(
            PolicyPreset preset,
            TaskEvidenceRuntime taskEvidence,
            TaskItemResultEvents taskItemEvents,
            WorkerExecutionResultEvents workerExecutionEvents,
            WorkerServiceabilityEvents workerServiceabilityEvents,
            WorkerResourceCatalog workerCatalog,
            BiFunction<String, Map<String, Long>, Set<String>> networkEvidenceFilter,
            WorkerServiceabilityRuntime serviceability,
            Consumer<ResultObservation> resultObservations,
            Consumer<WorkerObservation> workerObservations
    ) {
        Objects.requireNonNull(preset, "preset");
        Objects.requireNonNull(taskEvidence, "taskEvidence");
        Objects.requireNonNull(taskItemEvents, "taskItemEvents");
        Objects.requireNonNull(
                workerExecutionEvents,
                "workerExecutionEvents"
        );
        Objects.requireNonNull(
                workerServiceabilityEvents,
                "workerServiceabilityEvents"
        );
        Objects.requireNonNull(serviceability, "serviceability");

        ResultConvergenceConfig convergence = configForPreset(preset);
        TaskResultBatchPolicy taskPolicy = new TaskResultBatchPolicy(
                taskItemEvents,
                workerExecutionEvents,
                System::currentTimeMillis,
                new ResultContextCodec(),
                resultObservations,
                workerObservations
        );
        List<ResultLane> lanes = new ArrayList<>();
        lanes.add(new ResultLane(
                ResultLaneId.TASK_SUCCESS,
                ResultConvergenceConfig.TASK_RESULT_BATCH_LIMIT,
                convergence.taskResultIdleMinMillis(),
                convergence.taskResultIdleStepMillis(),
                convergence.taskResultIdleMaxMillis(),
                ResultConvergenceConfig.TASK_SUCCESS_TARGET_CONCURRENCY,
                ResultConvergenceConfig.TASK_SUCCESS_MAX_CONCURRENCY,
                limit -> taskEvidence.consumeTaskEvidence(
                        TaskEvidenceType.EXECUTION_SUCCESS,
                        limit
                ),
                taskPolicy::handleSuccess
        ));
        lanes.add(new ResultLane(
                ResultLaneId.TASK_FAILURE,
                ResultConvergenceConfig.TASK_RESULT_BATCH_LIMIT,
                convergence.taskResultIdleMinMillis(),
                convergence.taskResultIdleStepMillis(),
                convergence.taskResultIdleMaxMillis(),
                ResultConvergenceConfig.TASK_FAILURE_TARGET_CONCURRENCY,
                ResultConvergenceConfig.TASK_FAILURE_MAX_CONCURRENCY,
                limit -> taskEvidence.consumeTaskEvidence(
                        TaskEvidenceType.EXECUTION_FAILURE,
                        limit
                ),
                taskPolicy::handleFailure
        ));
        WorkerServiceabilityResultConfig serviceabilityConfig =
                serviceabilityConfigForPreset(preset);
        WorkerServiceabilityResultPolicy evidencePolicy =
                new WorkerServiceabilityResultPolicy(
                        workerServiceabilityEvents,
                        workerCatalog,
                        networkEvidenceFilter,
                        serviceabilityConfig
                );
        lanes.add(new ResultLane(
                ResultLaneId.NETWORK_EVIDENCE,
                serviceabilityConfig.resultReportLimit(),
                convergence.networkEvidenceIdleIntervalMillis(),
                ResultConvergenceConfig.NETWORK_EVIDENCE_TARGET_CONCURRENCY,
                ResultConvergenceConfig.NETWORK_EVIDENCE_MAX_CONCURRENCY,
                serviceability::consumeNetworkEvidenceResults,
                evidencePolicy::handle
        ));
        lanes.add(new ResultLane(
                ResultLaneId.TASK_OBSERVATION,
                ResultConvergenceConfig.TASK_RESULT_BATCH_LIMIT,
                convergence.taskResultIdleMinMillis(),
                convergence.taskResultIdleStepMillis(),
                convergence.taskResultIdleMaxMillis(),
                ResultConvergenceConfig.TASK_OBSERVATION_TARGET_CONCURRENCY,
                ResultConvergenceConfig.TASK_OBSERVATION_MAX_CONCURRENCY,
                limit -> taskEvidence.consumeTaskEvidence(TaskEvidenceType.OUTCOME_OBSERVATION, limit),
                taskPolicy::handleObservations
        ));
        return new ResultConvergenceRuntime(
                new ResultConvergenceApplication(
                        lanes,
                        ResultConvergenceConfig.GLOBAL_MAX_CONCURRENCY
                ),
                serviceabilityConfig.evidenceMaxAgeMillis()
        );
    }

    public boolean initialNetworkEvidencePending() {
        return application.initialNetworkEvidencePending(evidenceMaxAgeMillis);
    }

    public void setMetricsSink(MetricsSink metricsSink) {
        application.setMetricsSink(metricsSink);
    }

    public void start() {
        application.start();
    }

    public void stop(long timeoutMillis) {
        application.stop(timeoutMillis);
    }

    public boolean isRunning() {
        return application.isRunning();
    }

    public String state() {
        return application.state();
    }

    static ResultConvergenceConfig configForPreset(PolicyPreset preset) {
        return switch (Objects.requireNonNull(preset, "preset")) {
            case DEFAULT, SERVICEABILITY_DEFAULT ->
                    ResultConvergenceConfig.defaults();
            case SCENARIO_LAB -> ResultConvergenceConfig.fixed(
                    LAB_INTERVAL_MILLIS,
                    ResultConvergenceConfig.DEFAULT_IDLE_INTERVAL_MILLIS
            );
            case RUNTIME_BOUNDARY_PROOF -> ResultConvergenceConfig.fixed(
                    ResultConvergenceConfig.DEFAULT_IDLE_INTERVAL_MILLIS,
                    LAB_INTERVAL_MILLIS
            );
        };
    }

    static WorkerServiceabilityResultConfig serviceabilityConfigForPreset(
            PolicyPreset preset
    ) {
        return switch (Objects.requireNonNull(preset, "preset")) {
            case DEFAULT, SERVICEABILITY_DEFAULT, SCENARIO_LAB ->
                    WorkerServiceabilityResultConfig.defaults();
            case RUNTIME_BOUNDARY_PROOF ->
                    new WorkerServiceabilityResultConfig(
                            BOUNDARY_RESULT_REPORT_LIMIT,
                            WorkerServiceabilityResultConfig
                                    .DEFAULT_EVIDENCE_MAX_AGE_MILLIS
                    );
        };
    }

}
