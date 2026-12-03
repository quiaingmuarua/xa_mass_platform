package com.xa.mass.kernel.pacer.result;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_TASK_OUTCOME_OBSERVED;
import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.kernel.delivery.ResultContextCodec.RoutedResultContext;
import com.xa.mass.kernel.task.TaskItemResultEvents;
import com.xa.mass.kernel.task.TaskItemResultEvents.TaskItemOutcomeObservation;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.kernel.worker.WorkerExecutionResultEvents;
import com.xa.mass.kernel.worker.WorkerLeaseReference;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol
        .DeliveryEndpoint;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol
        .DeliveryReport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.ResultObservation;
import com.xa.mass.kernel.pacer.KernelPacerRuntime.WorkerObservation;

final class TaskResultBatchPolicy {

    static final String EXECUTION_SUCCEEDED_OBSERVATION = "worker.execution.succeeded";
    static final String EXECUTION_FAILED_OBSERVATION = "worker.execution.failed";

    private final TaskItemResultEvents taskItemEvents;
    private final WorkerExecutionResultEvents workerEvents;
    private final LongSupplier currentTimeMillis;
    private final ResultContextCodec contextCodec;
    private final Consumer<ResultObservation> resultObservations;
    private final Consumer<WorkerObservation> workerObservations;

    TaskResultBatchPolicy(
            TaskItemResultEvents taskItemEvents,
            WorkerExecutionResultEvents workerEvents
    ) {
        this(
                taskItemEvents,
                workerEvents,
                System::currentTimeMillis,
                new ResultContextCodec()
        );
    }

    TaskResultBatchPolicy(
            TaskItemResultEvents taskItemEvents,
            WorkerExecutionResultEvents workerEvents,
            LongSupplier currentTimeMillis,
            ResultContextCodec contextCodec
    ) {
        this(taskItemEvents, workerEvents, currentTimeMillis, contextCodec, ignored -> { });
    }

    TaskResultBatchPolicy(
            TaskItemResultEvents taskItemEvents,
            WorkerExecutionResultEvents workerEvents,
            LongSupplier currentTimeMillis,
            ResultContextCodec contextCodec,
            Consumer<ResultObservation> resultObservations
    ) {
        this(
                taskItemEvents,
                workerEvents,
                currentTimeMillis,
                contextCodec,
                resultObservations,
                ignored -> { }
        );
    }

    TaskResultBatchPolicy(
            TaskItemResultEvents taskItemEvents,
            WorkerExecutionResultEvents workerEvents,
            LongSupplier currentTimeMillis,
            ResultContextCodec contextCodec,
            Consumer<ResultObservation> resultObservations,
            Consumer<WorkerObservation> workerObservations
    ) {
        this.resultObservations = java.util.Objects.requireNonNull(
                resultObservations,
                "resultObservations"
        );
        this.workerObservations = java.util.Objects.requireNonNull(
                workerObservations,
                "workerObservations"
        );
        this.taskItemEvents = java.util.Objects.requireNonNull(
                taskItemEvents,
                "taskItemEvents"
        );
        this.workerEvents = java.util.Objects.requireNonNull(
                workerEvents,
                "workerEvents"
        );
        this.currentTimeMillis = java.util.Objects.requireNonNull(
                currentTimeMillis,
                "currentTimeMillis"
        );
        this.contextCodec = java.util.Objects.requireNonNull(
                contextCodec,
                "contextCodec"
        );
    }

    void handleSuccess(List<DeliveryReport> batch) {
        long started = ResultStageEvent.start();
        DecodedBatch decoded = decode(batch);
        ResultStageEvent.batch(started, "RESULT_DECODE", batch.size(), decoded.decodedCount(), false);
        if (decoded.decodedCount() == 0) {
            return;
        }
        long resultTimeMillis = currentTimeMillis.getAsLong();
        decoded.resultsByTask().forEach((taskId, evidence) -> {
            LinkedHashMap<String, String> payloads = new LinkedHashMap<>();
            for (TaskResultEvidence result : evidence) {
                payloads.put(
                        result.messageId(),
                        result.opaqueResultPayload()
                );
            }
            long storedAt = ResultStageEvent.start();
            boolean stored = false;
            try {
                taskItemEvents.onItemsSucceeded(taskId, payloads, resultTimeMillis);
                stored = true;
            } finally {
                ResultStageEvent.items(storedAt, "RESULT_PROCESS", taskId, payloads.keySet(), stored ? payloads.size() : 0, !stored);
            }
            observeStored(taskId, payloads.keySet());
        });
        long releasedAt = ResultStageEvent.start();
        boolean released = false;
        try {
            publishWorkerEvents(decoded.resultsByWorkerGroup(), true);
            released = true;
        } finally {
            ResultStageEvent.batch(releasedAt, "WORKER_RELEASE", decoded.decodedCount(), released ? decoded.decodedCount() : 0, !released);
        }
    }

    /** A lost or failing notice never changes Result handling; readers keep their own probe. */
    private void observeStored(String taskId, java.util.Collection<String> messageIds) {
        try {
            resultObservations.accept(new ResultObservation(taskId, List.copyOf(messageIds)));
        } catch (RuntimeException ignored) {
            // Best-effort hint only: no retry, replay or tracing state.
        }
    }

    void handleFailure(List<DeliveryReport> batch) {
        long started = ResultStageEvent.start();
        DecodedBatch decoded = decode(batch);
        ResultStageEvent.batch(started, "RESULT_FAILURE_DECODE", batch.size(), decoded.decodedCount(), false);
        if (decoded.decodedCount() == 0) {
            return;
        }
        publishWorkerEvents(decoded.resultsByWorkerGroup(), false);
    }

    void handleObservations(List<DeliveryReport> batch) {
        Map<String, List<TaskItemOutcomeObservation>> byTask = new LinkedHashMap<>();
        WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
        for (DeliveryReport report : batch) {
            if (report == null || report.src() != DeliveryEndpoint.WORKER
                    || report.dst() != DeliveryEndpoint.TASK
                    || !WORKER_TASK_OUTCOME_OBSERVED.equals(report.messageType())) {
                continue;
            }
            var context = contextCodec.decodeForRouting(report.forward());
            var observation = codec.decodeTaskOutcomeObservation(report.payload());
            if (context.isEmpty() || observation == null
                    || !context.get().workerId().equals(report.sourceId())) {
                continue;
            }
            TaskItemOutcomeObservation event;
            try {
                event = new TaskItemOutcomeObservation(context.get().messageId(), observation.tag(),
                        observation.observedAtMillis(), observation.opaqueResultPayload());
            } catch (IllegalArgumentException invalid) {
                continue;
            }
            byTask.computeIfAbsent(context.get().taskId(), ignored -> new ArrayList<>()).add(event);
        }
        byTask.forEach(taskItemEvents::onItemOutcomesObserved);
    }

    private DecodedBatch decode(List<DeliveryReport> batch) {
        java.util.Objects.requireNonNull(batch, "batch");
        int decodedCount = 0;
        LinkedHashMap<String, List<TaskResultEvidence>> resultsByTask =
                new LinkedHashMap<>();
        LinkedHashMap<String, List<WorkerResultEvidence>>
                resultsByWorkerGroup = new LinkedHashMap<>();
        for (DeliveryReport result : batch) {
            if (result == null || result.dst() != DeliveryEndpoint.TASK) {
                continue;
            }
            Optional<RoutedResultContext> context =
                    contextCodec.decodeForRouting(
                            result.forward()
                    );
            if (context.isEmpty()) {
                continue;
            }
            RoutedResultContext value = context.get();
            if (result.src() == DeliveryEndpoint.WORKER
                    && !value.workerId().equals(result.sourceId())) {
                continue;
            }
            decodedCount++;
            resultsByTask.computeIfAbsent(
                    value.taskId(),
                    ignored -> new ArrayList<>()
            ).add(new TaskResultEvidence(
                    value.taskId(),
                    value.messageId(),
                    result.payload()
            ));
            resultsByWorkerGroup.computeIfAbsent(
                    value.workerGroupId(),
                    ignored -> new ArrayList<>()
            ).add(new WorkerResultEvidence(
                    value.workerId(),
                    value.workerLease(),
                    value.messageEventName()
            ));
        }
        return new DecodedBatch(
                decodedCount,
                resultsByTask,
                resultsByWorkerGroup
        );
    }

    private void publishWorkerEvents(
            Map<String, List<WorkerResultEvidence>> resultsByWorkerGroup,
            boolean succeeded
    ) {
        resultsByWorkerGroup.forEach((workerGroupId, evidence) -> {
            LinkedHashMap<String, WorkerLeaseReference> leases =
                    new LinkedHashMap<>();
            LinkedHashMap<String, String> eventByWorker = new LinkedHashMap<>();
            for (WorkerResultEvidence result : evidence) {
                leases.put(result.workerId(), result.workerLease());
                String eventName = result.messageEventName() == null ? "" : result.messageEventName();
                eventByWorker.put(result.workerId(), eventName);
            }
            long observedAtMillis = currentTimeMillis.getAsLong();
            java.util.Set<String> transitioned = succeeded
                    ? workerEvents.onTaskSucceeded(
                            workerGroupId,
                            leases,
                            observedAtMillis
                    )
                    : workerEvents.onTaskFailed(
                            workerGroupId,
                            leases,
                            observedAtMillis
                    );
            if (transitioned == null || transitioned.isEmpty()) {
                return;
            }
            LinkedHashMap<String, List<String>> workersByEvent = new LinkedHashMap<>();
            for (var entry : eventByWorker.entrySet()) {
                if (transitioned.contains(entry.getKey())) {
                    workersByEvent.computeIfAbsent(entry.getValue(), ignored -> new ArrayList<>())
                            .add(entry.getKey());
                }
            }
            String observationEvent = succeeded
                    ? EXECUTION_SUCCEEDED_OBSERVATION
                    : EXECUTION_FAILED_OBSERVATION;
            workersByEvent.forEach((messageEventName, workers) -> {
                try {
                    workerObservations.accept(new WorkerObservation(
                            workerGroupId,
                            workers,
                            observedAtMillis,
                            messageEventName,
                            observationEvent
                    ));
                } catch (RuntimeException ignored) {
                    // Best-effort execution outcome observation must never affect Result convergence.
                }
            });
        });
    }

    private record DecodedBatch(
            int decodedCount,
            Map<String, List<TaskResultEvidence>> resultsByTask,
            Map<String, List<WorkerResultEvidence>> resultsByWorkerGroup
    ) {
    }
}
