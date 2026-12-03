package com.xa.mass.batchchecks.proof;

import static com.xa.mass.batchchecks.proof.ProofSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TemplateProofTest {
    @Test void inputsAndAnswersHaveIndependentGoldenVectors() {
        assertEquals("0cc175b9c0f1b6a831c399e269772661", TemplateOracle.digest("MD5", "a"));
        assertEquals("a7bac2239fcdcb3a067903d8077c4a07", TemplateOracle.digest("MD5", "中文"));
        assertEquals(Set.of("group-8095194465ef48470f76994d420c5386edd8f3df2c33926a2a3e892a794e9b14"),
                TemplateOracle.groups("text", List.of("a", "中文"), 10).keySet());
        assertEquals(Set.of("number-1515899513154c12a2d5683e640d770a8f426945d06ea9ea3b4c3ff6f21bc781"),
                TemplateOracle.groups("phonenumber", List.of("+8613800000000"), 1).keySet());
        var actual = Map.<String,Object>of("registered", true, "simulatedDelayMillis", 23);
        assertTrue(TemplateOracle.registration("worker-fixed", "salt-fixed", "+8613800000000", TemplateFixture.simulation("mixed"), actual).matched());
        assertThrows(Failure.class, () -> TemplateOracle.registration("worker-fixed", "salt-fixed", "+8613800000000", TemplateFixture.simulation("mixed"), Map.of("registered", true, "simulatedDelayMillis", 24)));
        assertThrows(Failure.class, () -> TemplateOracle.md5("a", Map.of("input", "wrong", "valid", true, "md5", "0cc175b9c0f1b6a831c399e269772661")));
    }
    @Test void groupingKeepsTailOrderAndNamespace() {
        var grouped = TemplateOracle.groups("text", List.of("a", "b", "c"), 2);
        assertEquals(List.of(List.of("a", "b"), List.of("c")), new ArrayList<>(grouped.values()));
        assertNotEquals(TemplateOracle.groups("text", List.of("c"), 1).keySet(), TemplateOracle.groups("text", List.of("c"), 10).keySet());
        assertNotEquals(TemplateOracle.groups("text", List.of("a", "b"), 2).keySet(), TemplateOracle.groups("text", List.of("b", "a"), 2).keySet());
    }
    @Test void csvPreservesQuotedUnicodeAndNewlines() throws Exception {
        assertEquals(List.of(List.of("seed", "answer"), List.of("中文,\"x\"\nnext", "满足")),
                TemplateOracle.csv("\ufeffseed,answer\r\n\"中文,\"\"x\"\"\nnext\",满足\r\n"));
    }
    @Test void deferredCandidateMustBeTheActualUnexpiredWorkerWithTheSavedDeadline() {
        long until = Instant.parse("2026-12-03T00:00:30Z").toEpochMilli();
        var sample = Map.<String,Object>of("workerId", "probe", "ready", false, "expiredPending", false, "availableAt", "2026-12-03T00:00:30Z");
        assertTrue(TemplateProofMain.deferredProbe(List.of(sample), "probe", until));
        for (var change : List.of(Map.of("workerId", "another"), Map.of("ready", true), Map.of("expiredPending", true), Map.of("availableAt", "2026-12-03T00:00:29Z"))) {
            var changed = new HashMap<>(sample); changed.putAll(change);
            assertFalse(TemplateProofMain.deferredProbe(List.of(changed), "probe", until));
        }
    }
    @Test void exactlyOneThousandWorkersAndFourIndependentIntents() {
        var counts = new HashMap<TemplateFixture.Cohort,Integer>();
        for (int i = 0; i < 1000; i++) counts.merge(TemplateFixture.cohort(i), 1, Integer::sum);
        assertEquals(Map.of(new TemplateFixture.Cohort("US", "android"), 400, new TemplateFixture.Cohort("US", "ios"), 300,
                new TemplateFixture.Cohort("CN", "android"), 299, new TemplateFixture.Cohort("GB", "android"), 1), counts);
        assertThrows(Failure.class, () -> TemplateFixture.cohort(1000));
        assertEquals(List.of(10, 1, 1, 1), TemplateFixture.checks().stream().map(TemplateFixture.Check::size).toList());
        var execution = TemplateFixture.checks().getFirst().execution("other-pool", "worker.other", Map.of("country", List.of("US")));
        assertEquals(Map.of("executorName", "worker.other", "input", Map.of("device", List.of("android"), "country", List.of("US"))), execution.get("workerSelector"));
    }
    @Test void textImportsAndJsonWritesShareRejectionAndUnknownOutcomeRulesWithoutReplay() throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/", exchange -> {
            requests.incrementAndGet(); exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("lost")) { exchange.close(); return; }
            int status = path.endsWith("400") ? 400 : path.endsWith("503") ? 503 : 200;
            byte[] body = (path.endsWith("bad-json") ? "not-json" : "{}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length); exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        var journal = new ArrayList<Map<String,Object>>();
        try (var api = new ProofHttp("http://127.0.0.1:" + server.getAddress().getPort(), "private-test-key", journal::add)) {
            for (String kind : List.of("text", "json")) for (String outcome : List.of("400", "503", "bad-json", "lost")) {
                int before = requests.get();
                var error = assertThrows(IllegalStateException.class, () -> {
                    if (kind.equals("text")) api.importSeeds("/api/" + outcome, List.of("private-seed"));
                    else api.post("/api/" + outcome, Map.of("requestId", "original"), true);
                });
                assertEquals(before + 1, requests.get(), "write must not replay");
                if (outcome.equals("400")) assertEquals(400, ((ProofHttp.Rejected) error).status);
                else assertInstanceOf(ProofHttp.Unconfirmed.class, error);
            }
            assertFalse(journal.toString().contains("private-test-key"));
            assertFalse(journal.toString().contains("private-seed"));
            assertEquals("original", journal.getLast().get("requestId"));
        } finally { server.stop(0); }
    }
}
