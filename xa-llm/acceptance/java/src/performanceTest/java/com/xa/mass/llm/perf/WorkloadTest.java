package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkloadTest {
    static final JsonObject old = resource("legacy.json");
    @Test
    void frozenMainAndManualSequences() {
        var positions = new Job(30, 600, 60, 0, 1, 4, true, "sample").plan();
        var all = new StringBuilder();
        for (int i = 0; i < 4; i++)
            for (var p : positions)
                if (p.shard() == i)
                    all.append(i + ":" + p.id() + ":" + Math.round(p.due() * 1e6) + ":" + p.kind() + ":"
                            + p.parent() + "\n");
        assertEquals(str(old, "mainPlan"), sha(all.toString()));
        assertEquals(54000,
                positions.stream()
                        .filter(p -> p.due() >= 60 && p.due() < 660)
                        .mapToInt(p -> rounds(p.kind()))
                        .sum());
        var rng = new ReplayRandom(SEED);
        old.getAsJsonArray("mix").forEach(e -> assertEquals(e.getAsString(), mix(rng)));
    }

    @Test
    void frozenWireBytesAndToolHistory() {
        assertEquals(str(old, "short"), sha(payload("probe", A, SHORT, "normal")));
        int index = 0;
        for (int kind = 0; kind < 3; kind++) {
            var transcript = new JsonArray();
            transcript.add(initial("sample-11-2", kind));
            for (int i = 0; i < rounds(kind); i++) {
                var sample = old.getAsJsonArray("calls").get(index++).getAsJsonObject();
                String cid = str(sample, "cid");
                var p = profile(cid);
                assertEquals(d(sample, "first"), p.first());
                assertEquals(num(sample, "count"), p.count());
                assertEquals(d(sample, "toolWait"), toolWait(cid, 1), 1e-12);
                assertEquals(str(sample, "sha256"), sha(request(cid, A, transcript, p)));
                verifyHistory(cid, transcript);
                var wrong = transcript.deepCopy();
                wrong.remove(0);
                assertThrows(Failure.class, () -> verifyHistory(cid, wrong));
                history(transcript, p.answer(cid));
            }
        }
    }

    @Test
    void rotationAndLimits() {
        var job = new Job(100, 1, 0, 0, 1, 4, false, "s");
        for (int i = 0; i < 4; i++) {
            var models = new TreeSet<Integer>();
            for (var p : job.plan())
                if (p.shard() == i)
                    models.add(p.index() % 2);
            assertEquals(Set.of(0, 1), models);
        }

        assertEquals("late", Generator.refusal(.101, false));
        assertEquals("refused", Generator.refusal(.100, false));
        assertNull(Generator.refusal(.100, true));
        assertThrows(Failure.class, () -> new Transport.Target("https://localhost:123@outside.invalid", "key"));
    }

    @Test
    void eventBoundaryAndTruncation() throws Exception {
        var out = new ByteArrayOutputStream();
        var observation = new OriginServer.Observation();
        observation.cid = "probe";
        observation.model = A;
        OriginServer.stream(out, observation, PROFILES.get(SHORT));
        String input = out.toString(UTF_8).split("\r\n\r\n", 2)[1];
        for (String s : List.of(input, input.replace("\n", "\r\n"))) {
            var row = Attempt.single("probe", A, 0, SHORT, "normal", "a");
            Sse.read(new ByteArrayInputStream(s.getBytes(UTF_8)), row, null);
            assertTrue(row.complete());
        }

        var truncated = Attempt.single("probe", A, 0, SHORT, "normal", "a");
        assertNull(Sse.read(new ByteArrayInputStream(input.stripTrailing().getBytes(UTF_8)), truncated, null));
        assertFalse(truncated.complete());
        for (String s :
                List.of(input.replace("event: message_start", "event: other"), input.replace("msg_probe", "wrong"),
                        input.replace("end_turn", "max_tokens"), input + input)) {
            assertThrows(Failure.class,
                    ()
                            -> Sse.read(new ByteArrayInputStream(s.getBytes(UTF_8)),
                                    Attempt.single("probe", A, 0, SHORT, "normal", "a"), null));
        }
    }

    @Test
    void physicalLoopback() throws Exception {
        try (var server = new OriginServer(); var http = new Transport(null)) {
            var endpoints = server.listen(obj("single", obj("models", List.of(A), "key", "fixture")));
            var target = new Transport.Target(str(endpoints, "single"), "fixture");
            var r = Attempt.single("probe", A, now(), SHORT, "normal", "a");
            http.send(target, r, payload(r.cid, A, SHORT, "normal"), now() + 5);
            assertTrue(r.complete());
            assertTrue(r.wire > 0 && r.wire <= r.first && r.first <= r.stop);
            try (var sdk = new SdkControl(http, target)) {
                var check = Attempt.single("sdk", A, now(), SHORT, "normal", "a");
                sdk.send(check, payload("sdk", A, SHORT, "normal"));
                assertTrue(check.complete());
                assertEquals(1024, check.input);
            }
        }
    }
}
