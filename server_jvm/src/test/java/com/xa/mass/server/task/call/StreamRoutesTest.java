package com.xa.mass.server.task.call;

import static com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension.Dispatch.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class StreamRoutesTest {
    private final RecordingIngress receiver = new RecordingIngress();
    private final StreamRoutes routes = new StreamRoutes(receiver, new TaskRpcStreamService.Definition("extension.worker.sse.proxy", "short-sse-workers", false, 64,
            java.time.Duration.ofSeconds(10), java.time.Duration.ofSeconds(10)));
    private final Route original = new Route("worker-1");
    private final DeliveryCommand command = command("opaque-forward");
    private final DeliveryReport data = DeliveryReport.create(WORKER, "worker-1", SERVER, "platform.worker.stream.data",
            "", "{\"streamId\":\"session\",\"seq\":1,\"data\":\"hello\"}", command.forward());
    private final DeliveryReport result = DeliveryReport.fromCommand(command, WORKER, "worker-1",
            "platform.worker.command.succeeded", "", "{\"streamId\":\"session\",\"lastSeq\":1,\"bytes\":5,\"sha256\":\"" + "a".repeat(64) + "\"}");

    @Test
    void onlyTheFirstSchedulerCommandCanStartTheUpstream() {
        var other = new Route("worker-2");
        assertThat(routes.deliver(original, command)).isEqualTo(SENT);
        assertThat(routes.deliver(original, command)).isEqualTo(REJECTED);
        assertThat(routes.deliver(other, command("retry-forward"))).isEqualTo(REJECTED);
        assertThat(original.writes).containsExactly(command);
        assertThat(other.writes).isEmpty();
        assertThat(routes.receive(other, data)).isTrue();
        assertThat(routes.receive(other, result)).isTrue();
        assertThat(receiver.data).isEmpty();
        assertThat(routes.receive(original, data)).isTrue();
        assertThat(receiver.data).containsExactly("1:hello");
        // Valid final Report must continue to the normal TASK owner.
        assertThat(routes.receive(original, result)).isFalse();
    }

    @Test
    void replacedRouteCannotSupplyLateDataOrFinalEvidenceForTheActiveStream() {
        assertThat(routes.deliver(original, command)).isEqualTo(SENT);
        original.current = false;
        var replacement = new Route(original.workerId());
        assertThat(routes.receive(original, data)).isTrue();
        assertThat(routes.receive(replacement, data)).isTrue();
        assertThat(routes.receive(original, result)).isTrue();
        assertThat(routes.receive(replacement, result)).isTrue();
        assertThat(receiver.data).isEmpty();
        routes.disconnected(original);
        routes.disconnected(original);
        assertThat(receiver.failures).containsExactly("worker-disconnected");
        assertThat(routes.deliver(replacement, command("retry-forward"))).isEqualTo(REJECTED);
    }

    @Test
    void cancellationSendsOneControlOnTheOriginalRouteAndRejectsLaterData() {
        assertThat(routes.deliver(original, command)).isEqualTo(SENT);
        receiver.control.run();
        receiver.control.run();
        assertThat(original.writes).hasSize(2);
        var cancel = original.writes.getLast();
        assertThat(cancel.messageType()).isEqualTo("worker.stream.cancel");
        assertThat(cancel.forward()).isEqualTo(command.forward());
        assertThat(routes.receive(original, data)).isTrue();
        assertThat(receiver.data).isEmpty();
        var failure = DeliveryReport.fromCommand(command, WORKER, "worker-1", "platform.worker.command.failed",
                "3303", "null");
        assertThat(routes.receive(original, failure)).isFalse();
        assertThat(receiver.failures).isEmpty();
    }

    @Test
    void aLateCancelCannotTargetAnExecutionThatReplacedAnExpiredHold() throws InterruptedException {
        long expiry = System.currentTimeMillis() + 250;
        var old = DeliveryCommand.create(TASK, WORKER, command.messageType(), expiry, command.payload(), "previous");
        assertThat(routes.deliver(original, old)).isEqualTo(SENT);
        Thread.sleep(260);
        var late = DeliveryReport.fromCommand(old, WORKER, "worker-1", "platform.worker.command.failed", "3303", "null");
        assertThat(original.acceptTerminal(late)).isFalse();
        assertThat(original.send(command)).isTrue();
        receiver.control.run();
        assertThat(original.writes).containsExactly(old, command);
        assertThat(original.acceptTerminal(late)).isFalse();
        assertThat(original.acceptTerminal(result)).isTrue();
    }

    private static DeliveryCommand command(String forward) {
        return DeliveryCommand.create(TASK, WORKER, "extension.worker.sse.proxy",
                System.currentTimeMillis() + 5000, "{\"streamId\":\"session\"}", forward);
    }

    private static final class RecordingIngress implements StreamIngress, StreamIngress.Binding {
        final List<String> data = new ArrayList<>(), failures = new ArrayList<>();
        Control control;

        @Override public Binding bind(String id, String worker, String forward, long deadline, Control control) {
            if (this.control != null || !"session".equals(id)) return null;
            this.control = control;
            return this;
        }
        @Override public void data(long seq, String value) { data.add(seq + ":" + value); }
        @Override public void failed(String reason) { failures.add(reason); }
    }

    private static final class Route extends VerifiedRouteExtension.Route {
        final List<DeliveryCommand> writes = new ArrayList<>();
        final String workerId;
        boolean current = true;
        Route(String workerId) { this.workerId = workerId; }
        @Override public String verifiedGroupId() { return "short-sse-workers"; }
        @Override public String workerId() { return workerId; }
        @Override public boolean current() { return current; }
        @Override protected boolean write(DeliveryCommand command) { return writes.add(command); }
        @Override public void close() { current = false; }
    }
}
