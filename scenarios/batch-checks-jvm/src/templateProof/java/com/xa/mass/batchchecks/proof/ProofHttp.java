package com.xa.mass.batchchecks.proof;

import static com.xa.mass.batchchecks.proof.ProofSupport.*;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/** One HTTP path for JSON, seed text and exports. No retry of an unconfirmed write. */
final class ProofHttp implements AutoCloseable {
    static final class Unconfirmed extends IllegalStateException {
        Unconfirmed(String operation) { super(operation); }
    }
    static final class Rejected extends IllegalStateException {
        final int status;
        Rejected(String operation, int status) { super(operation + ": HTTP " + status); this.status = status; }
    }
    private final URI base;
    private final String accessKey;
    private final Consumer<Map<String,Object>> journal;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();

    ProofHttp(String base, String accessKey, Consumer<Map<String,Object>> journal) {
        this.base = URI.create(base); this.accessKey = accessKey; this.journal = journal;
    }
    Map<String,Object> get(String path) throws Exception { return json("GET", path, null, false); }
    Map<String,Object> post(String path, Object body, boolean write) throws Exception { return json("POST", path, body, write); }
    Map<String,Object> json(String method, String path, Object body, boolean write) throws Exception {
        return jsonBody(method, path, body == null ? null : Jsons.toJson(body), "application/json", write, body);
    }
    Map<String,Object> importSeeds(String path, List<String> seeds) throws Exception {
        return jsonBody("POST", path, String.join("\n", seeds), "text/plain;charset=UTF-8", true, null);
    }
    private Map<String,Object> jsonBody(String method, String path, String body, String contentType, boolean write, Object identity) throws Exception {
        var operation = operation(method, path, identity, write);
        var response = send(method, path, body, contentType, write, operation);
        try {
            var result = Jsons.parseObject(response.body());
            if (write && result.get("taskId") instanceof String taskId) operation.put("taskId", taskId);
            operation.put("status", "confirmed");
            return result;
        } catch (IllegalArgumentException invalid) {
            operation.put("status", "unconfirmed");
            if (write) throw new Unconfirmed(method + " " + path + ": invalid response");
            throw new Failure(method + " " + path + ": invalid response");
        }
    }
    HttpResponse<String> export(String path) throws Exception {
        return send("POST", path, null, "application/json", false, new LinkedHashMap<>());
    }
    private Map<String,Object> operation(String method, String path, Object identity, boolean write) {
        var entry = new LinkedHashMap<String,Object>();
        entry.put("method", method); entry.put("path", path); entry.put("status", "started");
        if (identity instanceof Map<?,?> body) {
            Object request = body.get("requestId");
            if (request == null && body.get("credits") instanceof Map<?,?> credits) request = credits.get("requestId");
            if (request instanceof String) entry.put("requestId", request);
        }
        if (write) journal.accept(entry);
        return entry;
    }
    private HttpResponse<String> send(String method, String path, String body, String contentType,
                                     boolean write, Map<String,Object> operation) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(30));
        if (accessKey != null && path.startsWith("/api/")) request.header("Authorization", "Bearer " + accessKey);
        request.header("Content-Type", contentType).method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        HttpResponse<String> response;
        try { response = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)); }
        catch (IOException | InterruptedException error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            operation.put("status", write ? "unconfirmed" : "read-failed");
            if (write) throw new Unconfirmed(method + " " + path + ": " + error.getClass().getSimpleName());
            throw new Failure(method + " " + path + ": " + error.getClass().getSimpleName());
        }
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            operation.put("status", status);
            if (write && status >= 500) throw new Unconfirmed(method + " " + path + ": HTTP " + status);
            throw new Rejected(method + " " + path, status);
        }
        return response;
    }
    @Override public void close() { client.shutdownNow(); }
}
