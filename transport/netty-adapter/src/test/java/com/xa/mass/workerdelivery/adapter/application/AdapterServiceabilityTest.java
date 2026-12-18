package com.xa.mass.workerdelivery.adapter.application;

import static com.xa.mass.workerdelivery.adapter.application.WorkerConnectionState.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static org.assertj.core.api.Assertions.*;

import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AdapterServiceabilityTest {
    @Test void probePreservesOrderAndAcceptsTheWholeBatch() {
        assertThat(AdapterServiceability.CONNECTION_SNAPSHOT_EVENT).isEqualTo("platform.adapter.worker-connections.snapshot");
        assertThat(AdapterServiceability.parseWorkerIds("{\"workerIds\":[\"only\"]}")).containsExactly("only");
        var ids = IntStream.range(0, 100).mapToObj(i -> "worker-" + (100 - i)).toList();
        assertThat(AdapterServiceability.parseWorkerIds(Jsons.toJson(Map.of("workerIds", ids)))).isEqualTo(ids);
        assertThatThrownBy(() -> AdapterServiceability.parseWorkerIds(
                Jsons.toJson(Map.of("workerIds", IntStream.rangeClosed(0, 100).mapToObj(String::valueOf).toList()))))
                .isInstanceOf(AdapterServiceability.InvalidPayload.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "bad", "{}", "{\"workerIds\":null}", "{\"workerIds\":[]}",
            "{\"workerIds\":[\" \"]}", "{\"workerIds\":[\"a\",\"a\"]}", "{\"workerIds\":[1]}",
            "{\"workerIds\":[null]}", "{\"workerIds\":[\"a\"],\"extra\":true}"})
    void rejectsMalformedProbe(String payload) {
        assertThatThrownBy(() -> AdapterServiceability.parseWorkerIds(payload))
                .isInstanceOf(AdapterServiceability.InvalidPayload.class);
    }

    @Test void unknownIsAQueryAnswerOnly() {
        String json = AdapterServiceability.snapshotPayload(Map.of("on", CONNECTED, "off", DISCONNECTED, "none", UNKNOWN));
        assertThat(Jsons.parseObject(json)).isEqualTo(Map.of("stateByWorkerId",
                Map.of("on", "CONNECTED", "off", "DISCONNECTED", "none", "UNKNOWN")));
        assertThatThrownBy(() -> AdapterServiceability.connectionChanged("a", "w", UNKNOWN, 42))
                .isInstanceOf(IllegalArgumentException.class);
        for (var state : List.of(CONNECTED, DISCONNECTED)) {
            var change = AdapterServiceability.connectionChanged("a", "w", state, 42);
            assertThat(change.src()).isEqualTo(ADAPTER);
            assertThat(change.sourceId()).isEqualTo("a");
            assertThat(change.dst()).isEqualTo(KERNEL);
            assertThat(change.messageType()).isEqualTo("platform.adapter.worker-connection.changed");
            assertThat(change.forward()).isEqualTo("worker-serviceability-evidence:v1");
            assertThat(change.diagnosticCode()).isEmpty();
            assertThat(Jsons.parseObject(change.payload())).isEqualTo(
                    Map.of("workerId", "w", "state", state.name(), "observedAtMillis", 42L));
        }
    }

    @Test void expiryKeepsTaskCorrelationOutOfTheIndependentResourceEvidence() {
        var pending = new UndeliveredTask("w", DeliveryCommand.create(TASK, WORKER, "test.observe", 42, "private", "original"));
        assertThat(pending.deadline()).isEqualTo(42L);
        var failure = pending.failure("a");
        assertThat(failure.dst()).isEqualTo(TASK);
        assertThat(failure.messageType()).isEqualTo("platform.adapter.command.delivery-failed");
        assertThat(failure.forward()).isEqualTo("original");
        assertThat(failure.diagnosticCode()).isEqualTo("23002");
        assertThat(Jsons.parseObject(failure.payload())).isEqualTo(Map.of("workerId", "w", "reason", "DEADLINE_EXCEEDED"));
        var evidence = pending.evidence("a", 43);
        assertThat(evidence.dst()).isEqualTo(KERNEL);
        assertThat(evidence.messageType()).isEqualTo("platform.adapter.worker-delivery.expired");
        assertThat(evidence.forward()).isEqualTo("worker-serviceability-evidence:v1");
        assertThat(Jsons.parseObject(evidence.payload())).isEqualTo(Map.of("workerId", "w", "observedAtMillis", 43L));
    }
}
