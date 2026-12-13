package com.xa.mass.worker.javase;

import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/** The source proof uses an upstream of literal SSE data events. */
public final class ShortSseWorker {
    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("Expected runtime, group, client key, upstream and ready file");
        var origin = URI.create(args[3]);
        Path ready = Path.of(args[4]).toAbsolutePath();
        Path control = ready.getParent();
        if (!"http".equals(origin.getScheme()) || origin.getHost() == null || origin.getUserInfo() != null
                || origin.getQuery() != null || origin.getFragment() != null
                || !(origin.getPath().isEmpty() || origin.getPath().equals("/"))) {
            throw new IllegalArgumentException("Expected a fixture HTTP origin");
        }
        var http = new OkHttpClient.Builder().retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false)
                .addNetworkInterceptor(chain -> {
                    var sent = chain.request().tag(AtomicBoolean.class);
                    if (!sent.compareAndSet(false, true)) throw new IOException("Duplicate upstream request");
                    return chain.proceed(chain.request());
                }).build();
        var proxy = WorkerStreamDefinition.extension("sse.proxy", ShortSseWorker::source, (source, execution) -> {
            boolean gated = source.equals("cancel") || source.equals("lostexit") || source.equals("writerlost");
            if (gated) Files.writeString(control.resolve(source + ".deadline"), Long.toString(execution.deadlineMillis()));
            var request = new Request.Builder().url(origin.resolve("/events/" + source).toString())
                    .tag(AtomicBoolean.class, new AtomicBoolean())
                    .header("Accept", "text/event-stream").header("X-Stream-Id", execution.streamId()).build();
            var call = http.newCall(request);
            execution.onCancel(call::cancel);
            try (var response = call.execute()) {
                var type = response.body().contentType();
                if (response.code() != 200 || type == null || !"text".equals(type.type())
                        || !"event-stream".equals(type.subtype())) throw new IOException("Invalid fixture response");
                SseDataReader.read(response.body().byteStream(), execution::emit);
            } finally {
                if (gated && execution.isCancelled()) {
                    Files.createFile(control.resolve(source + ".aborted"));
                    while (!Files.exists(control.resolve(source + ".exit"))
                            && System.currentTimeMillis() < execution.deadlineMillis()) Thread.sleep(5);
                }
            }
        });
        try (var worker = JavaWorker.createStreaming(URI.create(args[0]), args[1], args[2],
                () -> Map.of("label", args[2]), proxy, WorkerConnectionOptions.defaults())) {
            var prepared = new CompletableFuture<String>();
            var stopped = new CompletableFuture<Void>();
            worker.start();
            worker.addListener(snapshot -> {
                if (snapshot.state() == WorkerLifecycle.State.STOPPED) {
                    prepared.completeExceptionally(new IOException("Worker stopped during startup"));
                    stopped.complete(null);
                } else if (snapshot.workerId() != null) {
                    prepared.complete(snapshot.workerId());
                }
            });
            // The independent caller verifies Runtime HOT state before submitting work.
            String value = Jsons.toJson(Map.of("workerId", prepared.get(), "clientKey", args[2]));
            Path staged = Files.createTempFile(ready.getParent(), "worker-", ".tmp");
            try {
                Files.writeString(staged, value);
                Files.move(staged, ready, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(staged);
            }
            stopped.get();
        } finally {
            http.connectionPool().evictAll();
            http.dispatcher().executorService().shutdownNow();
        }
    }

    private static String source(String payload) throws IOException {
        if (!(Jsons.parseObject(payload).get("source") instanceof String source)
                || !source.matches("[a-zA-Z0-9_-]{1,96}")) throw new IOException("Invalid fixture source");
        return source;
    }
}
