package com.xa.mass.kernel.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xa.mass.kernel.worker.WorkerLeaseReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class ResultContextCodecTest {

    private final ResultContextCodec codec = new ResultContextCodec();

    @Test
    void matchesOnlyTheClaimedTaskItemAndWorker() {
        var forward = context("123");
        assertTrue(codec.matchesExecution(forward, "task-1", "message-1", "worker-1"));
        assertFalse(codec.matchesExecution(forward, "other", "message-1", "worker-1"));
        assertFalse(codec.matchesExecution(forward, "task-1", "other", "worker-1"));
        assertFalse(codec.matchesExecution(forward, "task-1", "message-1", "other"));
        assertFalse(codec.matchesExecution("malformed", "task-1", "message-1", "worker-1"));
    }

    @Test
    void decodesGoldenContextAndIgnoresUnknownFields() {
        var decoded = codec.decodeForRouting("""
                {
                  "taskId":"task-1",
                  "messageId":"message-1",
                  "workerId":"worker-1",
                  "workerGroupId":"group-1",
                  "workerLeaseScore":123,
                  "futureField":true
                }
                """).orElseThrow();

        assertEquals("task-1", decoded.taskId());
        assertEquals("message-1", decoded.messageId());
        assertEquals("worker-1", decoded.workerId());
        assertEquals("group-1", decoded.workerGroupId());
        assertEquals(
                WorkerLeaseReference.fromEncodedScore(123),
                decoded.workerLease()
        );
        assertEquals(
                "WorkerLeaseReference[opaque]",
                decoded.workerLease().toString()
        );
        assertEquals(null, decoded.messageEventName());
    }

    @Test
    void roundTripsOptionalMessageEventNameAndNormalizesBlankToNull() {
        var encoded = codec.encode(new ResultContextCodec.ResultContext(
                "task-1", "message-1", "worker-1", "group-1", 456L, "extension.worker.app.check"
        ));
        var decoded = codec.decodeForRouting(encoded).orElseThrow();
        assertEquals("extension.worker.app.check", decoded.messageEventName());
        assertEquals(WorkerLeaseReference.fromEncodedScore(456L), decoded.workerLease());

        var blankEncoded = codec.encode(new ResultContextCodec.ResultContext(
                "task-1", "message-1", "worker-1", "group-1", 456L, "   "
        ));
        assertFalse(blankEncoded.contains("messageEventName"));
        assertEquals(null, codec.decodeForRouting(blankEncoded).orElseThrow().messageEventName());
    }

    @Test
    void rejectsMalformedMissingAndNonPositiveOrNonIntegralScores() {
        for (String value : new String[]{
                "not-json",
                "{}",
                context("0"),
                context("-1"),
                context("1.5"),
                context("true"),
                context("\"1\"")
        }) {
            assertTrue(codec.decodeForRouting(value).isEmpty(), value);
        }
    }

    @Test
    void routedLeaseReferenceExposesNoNumericAccessor() {
        assertFalse(Arrays.stream(
                        WorkerLeaseReference.class.getDeclaredMethods()
                )
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .map(Method::getReturnType)
                .anyMatch(type -> type == long.class
                        || type == Long.class));
    }

    private static String context(String score) {
        return """
                {
                  "taskId":"task-1",
                  "messageId":"message-1",
                  "workerId":"worker-1",
                  "workerGroupId":"group-1",
                  "workerLeaseScore":%s
                }
                """.formatted(score);
    }
}
