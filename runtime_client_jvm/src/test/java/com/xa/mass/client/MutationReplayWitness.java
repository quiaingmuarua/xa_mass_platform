package com.xa.mass.client;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs in a separate JVM with JDK retries enabled, using only a loopback listener. */
public final class MutationReplayWitness {
    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger controlBodies = new AtomicInteger();
        AtomicInteger sdkBodies = new AtomicInteger();
        AtomicInteger emptyBodies = new AtomicInteger();
        AtomicInteger putBodies = new AtomicInteger();
        server.createContext("/api/v1/ready", exchange -> {
            exchange.sendResponseHeaders(200, 2);
            try (var out = exchange.getResponseBody()) {
                out.write("{}".getBytes(StandardCharsets.UTF_8));
            }
        });
        endpoint(server, "/api/v1/control", "{\"work\":42}", controlBodies);
        endpoint(server, "/api/v1/mutation", "{\"work\":42}", sdkBodies);
        endpoint(server, "/api/v1/empty", "", emptyBodies);
        endpoint(server, "/api/v1/save", "{\"work\":42}", putBodies);
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (var raw = HttpClient.newHttpClient(); var client = new RuntimeClient(base, "fixture", Duration.ofSeconds(5))) {
            // Warm the connection. The peer then reads the whole mutation and loses its first response.
            raw.send(HttpRequest.newBuilder(base.resolve("/api/v1/ready")).build(),
                    HttpResponse.BodyHandlers.discarding());
            var post = HttpRequest.newBuilder(base.resolve("/api/v1/control"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"work\":42}")).build();
            int status = raw.send(post, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (controlBodies.get() != 2 || status != 200) throw new AssertionError("Control did not reproduce replay");

            client.get("/api/v1/ready");
            requireUnconfirmed(() -> client.post("/api/v1/mutation", Map.of("work", 42)));
            client.get("/api/v1/ready");
            requireUnconfirmed(() -> client.postText("/api/v1/empty", ""));
            client.get("/api/v1/ready");
            requireUnconfirmed(() -> client.put("/api/v1/save", Map.of("work", 42)));
            if (sdkBodies.get() != 1 || emptyBodies.get() != 1 || putBodies.get() != 1) {
                throw new AssertionError("Repeated mutation body");
            }
        } finally {
            server.stop(0);
        }
    }

    private static void endpoint(HttpServer server, String path, String expected, AtomicInteger completeBodies) {
        server.createContext(path, exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!expected.equals(body)) throw new AssertionError("Unexpected request body");
                if (completeBodies.incrementAndGet() > 1) {
                    exchange.sendResponseHeaders(200, 2);
                    exchange.getResponseBody().write("{}".getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException incompleteBody) {
                // A repeat subscription may create headers; an aborted body cannot commit the mutation.
            }
        });
    }

    private static void requireUnconfirmed(Runnable call) {
        try {
            call.run();
        } catch (RuntimeApiException failure) {
            if (failure.status() == 0 && failure.outcomeUnconfirmed()) return;
            throw failure;
        }
        throw new AssertionError("Lost mutation response was reported as confirmed");
    }
}
