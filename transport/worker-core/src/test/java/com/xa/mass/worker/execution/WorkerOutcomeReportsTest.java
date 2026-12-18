package com.xa.mass.worker.execution;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static org.junit.jupiter.api.Assertions.*;

import com.xa.mass.worker.error.WorkerErrorCode;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkerOutcomeReportsTest {
    private final WorkerDeliveryCodec codec = new WorkerDeliveryCodec();

    @Test void terminalGoesBackToTheSenderWithTheOriginalCorrelation() {
        for (var sender : List.of(TASK, SERVER)) {
            var command = DeliveryCommand.create(sender, WORKER, "extension.worker.echo", Long.MAX_VALUE, "in", "opaque");
            assertEquals(DeliveryReport.create(WORKER, "w", sender, "platform.worker.command.succeeded", "", "answer", "opaque"),
                    WorkerCommandOutcome.succeeded("answer").toReport("w", command));
            assertEquals(DeliveryReport.create(WORKER, "w", sender, "platform.worker.command.failed", "3302", "null", "opaque"),
                    WorkerCommandOutcome.failed(WorkerErrorCode.EVENT_NOT_FOUND, "null").toReport("w", command));
            assertEquals(DeliveryReport.create(WORKER, "w", sender, "platform.worker.command.failed", "3303", "null", "opaque"),
                    WorkerCommandOutcome.failed(WorkerErrorCode.EVENT_EXECUTION_FAILED, "null").toReport("w", command));
        }
    }

    @Test void localAndRemoteObservationsShareTheExactWireFields() {
        for (int tag = 6; tag <= 9; tag++) {
            var report = WorkerOutcomeReports.local("id", "original", tag, 42L, null);
            assertEquals(WORKER, report.src());
            assertEquals("id", report.sourceId());
            assertEquals(TASK, report.dst());
            assertEquals("platform.worker.task-outcome.observed", report.messageType());
            assertEquals("", report.diagnosticCode());
            assertEquals("original", report.forward());
            assertEquals(Map.of("tag", (long) tag, "observedAtMillis", 42L), Jsons.parseObject(report.payload()));
            assertEquals(report, codec.decodeDeliveryReport(WorkerOutcomeReports.encoded("id", "original", tag, 42L, null)));
        }
    }

    @Test void completeEscapedFrameUsesUtf8BytesIncludingItsForward() {
        String prefix = "测\"\\";
        String forward = "关联";
        String sample = WorkerOutcomeReports.encoded("w", forward, 9, 42, prefix);
        String exact = prefix + "x".repeat(1_000_000 - sample.getBytes(StandardCharsets.UTF_8).length);
        String encoded = WorkerOutcomeReports.encoded("w", forward, 9, 42, exact);
        assertEquals(1_000_000, encoded.getBytes(StandardCharsets.UTF_8).length);
        var report = WorkerOutcomeReports.local("w", forward, 9, 42, exact);
        assertEquals(encoded, codec.encodeDeliveryReport(report));
        assertEquals(exact, Jsons.parseObject(report.payload()).get("opaqueResultPayload"));
        assertNull(WorkerOutcomeReports.encoded("w", forward, 9, 42, exact + "x"));
        assertNull(WorkerOutcomeReports.local("w", forward, 9, 42, exact + "x"));
    }
}
