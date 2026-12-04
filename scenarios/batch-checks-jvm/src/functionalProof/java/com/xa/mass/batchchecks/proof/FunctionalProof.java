package com.xa.mass.batchchecks.proof;

import com.xa.mass.client.RuntimeClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.xa.mass.batchchecks.proof.ProofData.*;

/** Shipped registration checks use the original configuration; Demo vector checks have independent verdicts. */
final class FunctionalProof {
    private FunctionalProof() {}

    static Map<String,Object> baseline(RuntimeClient admin, RuntimeClient operator, URI lab) throws Exception {
        var config = object(object(admin.batchChecks().configuration().get("effective")).get("configuration"));
        return Map.of("passed", true, "registration", RegistrationProof.run(admin, operator, config, workers(lab)));
    }

    @FunctionalInterface interface VectorCase {
        Map<String,Object> run(String check) throws Exception;
    }

    static Map<String,Object> vectors(VectorCase workload) throws InterruptedException {
        var checks = new LinkedHashMap<String,Object>();
        boolean passed = true;
        for (String check : List.of("original-carrier", "uint32-prime", "md5-prefix")) {
            try {
                var result = workload.run(check);
                require(Boolean.TRUE.equals(result.get("passed")), "Missing vector verdict");
                checks.put(check, result);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } catch (Exception | AssertionError failure) {
                System.err.println("Vector check failed: " + check);
                failure.printStackTrace(System.err);
                checks.put(check, Map.of("passed", false, "failureType", failure.getClass().getSimpleName()));
                passed = false;
            }
        }
        return Map.of("phase", "vectors", "passed", passed, "checks", checks);
    }

    // Lab is a separate trust boundary. The Runtime access key is never sent to the Simulator.
    static List<Map<String, Object>> workers(URI host) throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(host.resolve("/lab/v1/workers")).timeout(Duration.ofSeconds(10)).GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            require(response.statusCode() == 200, "Simulator inventory unavailable");
            return rows(object(JSON.readValue(response.body(), Map.class)).get("workers"));
        }
    }
}
