package com.xa.mass.llm.perf;

import com.google.gson.JsonArray;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class StreamTest {
    @Test
    void toolsUseTheActualResponseAndRejectTruncation() throws Exception {
        String task = "fixture-1-1", cid = task + ".1.0.10";
        var profile = profile(cid);
        var origin = new OriginServer.Observation();
        origin.at = now() - 1;
        origin.cid = cid;
        origin.model = A;
        var raw = new ByteArrayOutputStream();
        OriginServer.stream(raw, origin, profile);
        String sse = raw.toString(UTF_8).split("\r\n\r\n", 2)[1];
        var turn = new Attempt(cid, task, task, A, 0, 0, profile, "normal", A);
        var answer = Sse.read(new ByteArrayInputStream(sse.getBytes(UTF_8)), turn, null);
        assertEquals(profile.answer(cid), answer);
        var messages = new JsonArray();
        messages.add(initial(task, 1));
        history(messages, answer);
        verifyHistory(task + ".1.1.10", messages);
        messages.get(2).getAsJsonObject().getAsJsonArray("content").get(0).getAsJsonObject().addProperty(
                "tool_use_id", "wrong");
        assertThrows(Failure.class, () -> verifyHistory(task + ".1.1.10", messages));
        for (String fragment :
                List.of(sse.substring(0, sse.indexOf("event: message_stop")), sse.stripTrailing())) {
            var row = new Attempt(cid, task, task, A, 0, 0, profile, "normal", A);
            assertNull(Sse.read(new ByteArrayInputStream(fragment.getBytes(UTF_8)), row, null));
            assertFalse(row.complete());
        }
        var bad = sse.replace("read_file", "unexpected_tool");
        assertThrows(Failure.class,
                ()
                        -> Sse.read(new ByteArrayInputStream(bad.getBytes(UTF_8)),
                                new Attempt(cid, task, task, A, 0, 0, profile, "normal", A), null));
    }

    @Test
    @Timeout(value = 25, unit = TimeUnit.SECONDS)
    void aPausedReaderStopsWithoutDrainingAndTheNextRequestStillWorks() throws Exception {
        try (var server = new OriginServer(); var client = new Transport(null)) {
            var endpoints = server.listen(obj("test", obj("models", List.of(A), "key", "fixture")));
            var target = new Transport.Target(str(endpoints, "test"), "fixture");
            var paused = Attempt.single("stall", A, now(), "pressure", "stall", "A");
            client.send(target, paused, payload(paused.cid, A, "pressure", "stall"), now() + 20);
            assertEquals("stall_close", paused.outcome);
            assertTrue(paused.close - paused.first >= 12);
            assertEquals(3, paused.events);
            assertFalse(paused.complete());
            assertTrue(paused.buffer > 0);
            var cancel = Attempt.single("stop", A, now(), "pressure", "cancel", "A");
            client.send(target, cancel, payload(cancel.cid, A, "pressure", "cancel"), now() + 3);
            assertEquals("cancel", cancel.outcome);
            var rejected = Attempt.single("reject", A, now(), SHORT, "reject", "A");
            client.send(target, rejected, payload(rejected.cid, A, SHORT, "reject"), now() + 3);
            assertEquals(429, rejected.http);
            var ok = Attempt.single("recovery", A, now(), SHORT, "normal", "A");
            client.send(target, ok, payload(ok.cid, A, SHORT, "normal"), now() + 3);
            assertTrue(ok.complete());
        }
    }
}
