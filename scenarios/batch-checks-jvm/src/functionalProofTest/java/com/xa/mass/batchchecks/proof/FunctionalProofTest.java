package com.xa.mass.batchchecks.proof;

import com.sun.net.httpserver.HttpServer;
import com.xa.mass.client.RuntimeClient;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FunctionalProofTest {
    @Test void independentVectorCasesContinueAndNameTheFailedCheck() throws InterruptedException {
        var ran = new ArrayList<String>();
        var result = FunctionalProof.vectors(check -> {
            ran.add(check);
            if (check.equals("uint32-prime")) throw new IllegalStateException("Injected failed vector");
            return Map.of("passed", true, "checkId", check);
        });
        assertEquals(List.of("original-carrier", "uint32-prime", "md5-prefix"), ran);
        assertEquals(false, result.get("passed"));
        var checks = ProofData.object(result.get("checks"));
        assertEquals(false, ProofData.object(checks.get("uint32-prime")).get("passed"));
        assertEquals(true, ProofData.object(checks.get("md5-prefix")).get("passed"));
    }

    @Test void retriesTransientFailureAtReadOnlyObservationBoundary() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var attempts = new AtomicInteger();
        server.createContext("/api/v1/runtime-view/worker-groups/app-a-sim/workers:preview", exchange -> {
            try (exchange) {
                byte[] bytes = "{\"workers\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(attempts.incrementAndGet() == 1 ? 503 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try (var client = new RuntimeClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "fixture")) {
            ProofData.awaitRead("Worker preview", 4,
                    () -> client.operations().runtimeWorkerPreview("app-a-sim", 100).containsKey("workers"));
            assertEquals(2, attempts.get());
        } finally {
            server.stop(0);
        }
    }

    @Test void fractionalDelayAndOutOfRangeCountCannotPassAnIntegerOracle() {
        assertThrows(IllegalStateException.class, () -> ProofData.number(7.5));
        assertThrows(IllegalStateException.class, () -> ProofData.number(new java.math.BigInteger("9223372036854775808")));
        assertEquals(7L, ProofData.number(7));
    }

    @Test void registrationHashesMatchDocumentedVectors() {
        String seed = "+8613800000001", salt = "fixed-salt";
        assertEquals(258, SeedOracle.bucket("outcome", "worker-a", salt, seed, 1000));
        assertEquals(3920, 2000 + SeedOracle.bucket("delay", "worker-a", salt, seed, 3001));
        assertEquals(996, SeedOracle.bucket("outcome", "worker-j", salt, seed, 1000));
    }

    @Test void csvWitnessPreservesQuotedCommasDoubleQuotesBomAndEmbeddedCrLf() throws Exception {
        byte[] document = "\uFEFFseed,detail\r\n\"逗,号\",\"line\r\n\"\"two\"\"\"\r\n".getBytes(StandardCharsets.UTF_8);
        try (var csv = VectorProof.csv(document)) {
            var rows = csv.getRecords();
            assertEquals(2, rows.size());
            assertEquals(List.of("seed", "detail"), rows.getFirst().toList());
            assertEquals(List.of("逗,号", "line\r\n\"two\""), rows.getLast().toList());
        }
    }

    @Test void rejectsInvalidUtf8AnywhereInAnExport() {
        assertThrows(java.nio.charset.CharacterCodingException.class,
                () -> VectorProof.csv(new byte[]{'a', ',', (byte) 0xff, '\n'}));
    }
}
