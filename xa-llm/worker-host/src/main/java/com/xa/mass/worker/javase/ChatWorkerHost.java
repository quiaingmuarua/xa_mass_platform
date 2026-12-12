package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.transport.client.TextMessageReconnectState;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Independent Chat replica lifecycles in one JVM. Runtime alone grants execution eligibility. */
public final class ChatWorkerHost {
    private static final System.Logger LOG = System.getLogger(ChatWorkerHost.class.getName());

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !"--config".equals(args[0])) throw new IllegalArgumentException("Expected --config worker.json");
        var config = ChatHostConfig.read(Path.of(args[1]));
        var status = new Status(config);
        var pool = Executors.newVirtualThreadPerTaskExecutor();
        var shutdown = new Thread(() -> {
            pool.shutdownNow();
            try { pool.awaitTermination(8, TimeUnit.SECONDS); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        }, "chat-host-stop");
        Runtime.getRuntime().addShutdownHook(shutdown);
        try (pool) {
            var readiness = new HashMap<String, Future<?>>();
            var runs = new ArrayList<Future<?>>();
            for (var replica : config.replicas()) {
                var ready = readiness.computeIfAbsent(replica.provider(), ignored ->
                        pool.submit(() -> { awaitHealth(replica.health()); return null; }));
                runs.add(pool.submit(() -> {
                    try {
                        ready.get();
                        supervise((observer) -> StreamingWorker.runOnce(config.runtime(), "chat-workers",
                                        replica.clientKey(), replica.upstream(), observer),
                                (id, phase) -> status.update(replica.clientKey(), id, phase),
                                TextMessageReconnectPolicy.defaults());
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        if (pool.isShutdown()) status.update(replica.clientKey(), null, "stopped");
                    }
                    return null;
                }));
            }
            for (var run : runs) run.get();
            throw new IllegalStateException("All Chat replicas have stopped");
        } finally {
            try { Runtime.getRuntime().removeShutdownHook(shutdown); }
            catch (IllegalStateException ignored) { /* JVM shutdown already owns cleanup. */ }
        }
    }

    interface Connection { StreamingWorker.End run(StreamingWorker.Observer observer) throws Exception; }

    static void supervise(Connection connection, StreamingWorker.Observer observer,
                          TextMessageReconnectPolicy policy) throws Exception {
        var attempts = new TextMessageReconnectState(policy);
        try {
            while (!Thread.currentThread().isInterrupted()) {
                observer.state(null, "preparing");
                StreamingWorker.End end;
                try {
                    end = connection.run(observer);
                } catch (InterruptedException ex) { throw ex; }
                catch (Exception ex) {
                    LOG.log(System.Logger.Level.WARNING, "Chat replica connection failed ({0})", ex.getClass().getSimpleName());
                    end = new StreamingWorker.End(0, null);
                }
                if (end.cooldownUntilMillis() != null) {
                    if (end.openedNanos() >= policy.stableConnectionDuration().toNanos()) {
                        attempts.close();
                        attempts = new TextMessageReconnectState(policy);
                    }
                    observer.state(null, "cooldown");
                    Thread.sleep(Math.max(0, end.cooldownUntilMillis() - System.currentTimeMillis()));
                    continue;
                }
                long generation = attempts.beginAttempt();
                if (end.openedNanos() > 0) {
                    attempts.opened(generation);
                    if (end.openedNanos() >= policy.stableConnectionDuration().toNanos()) attempts.becameStable(generation);
                }
                if (attempts.disconnected(generation) == TextMessageReconnectState.DisconnectAction.TERMINATE) {
                    observer.state(null, "exhausted");
                    return;
                }
                observer.state(null, "disconnected");
                Thread.sleep(policy.reconnectInterval());
            }
        } finally { attempts.close(); }
    }

    private static void awaitHealth(URI uri) throws InterruptedException {
        if (uri == null) return;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                var http = (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
                try {
                    http.setConnectTimeout(1000);
                    http.setReadTimeout(1000);
                    http.setInstanceFollowRedirects(false);
                    if (http.getResponseCode() == 200) try (var body = http.getInputStream()) {
                        var bytes = body.readNBytes(4097);
                        if (bytes.length <= 4096 && "ok".equals(Jsons.parseObject(new String(bytes,
                                StandardCharsets.UTF_8)).get("status"))) return;
                    }
                } finally { http.disconnect(); }
            } catch (IOException | IllegalArgumentException unavailable) { /* This Provider alone waits. */ }
            Thread.sleep(500);
        }
        throw new InterruptedException();
    }

    private static final class Status {
        private final ChatHostConfig config;
        private final Map<String, Map<String, Object>> replicas = new LinkedHashMap<>();

        Status(ChatHostConfig config) throws IOException {
            this.config = config;
            for (var r : config.replicas()) {
                var row = new LinkedHashMap<String, Object>();
                row.put("provider", r.provider()); row.put("ordinal", r.ordinal()); row.put("model", r.model());
                row.put("clientWorkerKey", r.clientKey()); row.put("workerId", null);
                row.put("state", r.health() == null ? "preparing" : "awaiting_health");
                replicas.put(r.clientKey(), row);
            }
            write();
        }
        synchronized void update(String key, String id, String state) throws IOException {
            var row = replicas.get(key);
            if (id != null) row.put("workerId", id);
            row.put("state", state);
            write();
        }
        private void write() throws IOException {
            StreamingWorker.atomicJson(config.status(), Map.of("hostKey", config.hostKey(),
                    "authenticationMode", config.authenticationMode(), "replicas", replicas.values()));
        }
    }
}
