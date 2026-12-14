package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import okhttp3.OkHttpClient;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.*;

/** Independent Chat replica lifecycles in one JVM. Runtime alone grants execution eligibility. */
public final class ChatWorkerHost {
    private static final System.Logger LOG = System.getLogger(ChatWorkerHost.class.getName());

    public static void main(String[] args) throws Exception {
        boolean check = args.length == 3 && "--check".equals(args[2]);
        if ((!check && args.length != 2) || !"--config".equals(args[0])) {
            throw new IllegalArgumentException("Expected --config worker.json [--check]");
        }
        ChatHostConfig config;
        try {
            config = ChatHostConfig.read(Path.of(args[1]));
        } catch (ChatHostConfig.InvalidSetting invalid) {
            throw invalid;
        } catch (IOException | RuntimeException invalid) {
            // URI and filesystem exceptions may include user input or credential paths.
            throw new IllegalArgumentException("Check worker.json, Runtime URL, Provider endpoints and credential files");
        }
        if (check) {
            System.out.println(Jsons.toJson(config.summary()));
            return;
        }
        var status = new Status(config);
        var pool = Executors.newVirtualThreadPerTaskExecutor();
        var clients = new ConcurrentHashMap<String, OkHttpClient>();
        var shutdown = new Thread(() -> {
            pool.shutdownNow();
            try { pool.awaitTermination(8, TimeUnit.SECONDS); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            finally { clients.values().forEach(MessagesProvider::close); }
        }, "chat-host-stop");
        Runtime.getRuntime().addShutdownHook(shutdown);
        try (pool) {
            var readiness = new HashMap<String, Future<?>>();
            var runs = new ArrayList<Future<?>>();
            for (var replica : config.replicas()) {
                var ready = readiness.computeIfAbsent(replica.provider(), ignored ->
                        pool.submit(() -> { awaitHealth(replica.health()); return null; }));
                var http = clients.computeIfAbsent(replica.provider(), ignored -> MessagesProvider.http());
                runs.add(pool.submit(() -> {
                    try {
                        ready.get();
                        try (var worker = ChatWorker.create(config.runtime(), replica.clientKey(),
                                config.credential(), replica.upstream(), http, Map.of(
                                        "llm.hostKey", config.hostKey(),
                                        "llm.providerId", replica.provider(),
                                        "llm.replica", Integer.toString(replica.ordinal())))) {
                            runReplica(worker, (id, phase) -> status.update(replica.clientKey(), id, phase),
                                    TextMessageReconnectPolicy.defaults());
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } catch (Exception failure) {
                        LOG.log(System.Logger.Level.WARNING, "Replica stopped ({0})", failure.getClass().getSimpleName());
                        status.update(replica.clientKey(), null, "stopped");
                    } finally {
                        if (pool.isShutdown()) status.update(replica.clientKey(), null, "stopped");
                    }
                    return null;
                }));
            }
            for (var run : runs) run.get();
            throw new IllegalStateException("All Chat replicas have stopped");
        } finally {
            clients.values().forEach(MessagesProvider::close);
            try { Runtime.getRuntime().removeShutdownHook(shutdown); }
            catch (IllegalStateException ignored) { /* JVM shutdown already owns cleanup. */ }
        }
    }

    @FunctionalInterface
    interface Observer { void state(String id, String phase) throws IOException; }

    /** The SDK alone reconnects physical attempts. This loop owns only explicit starts. */
    static void runReplica(WorkerLifecycle worker, Observer observer,
                           TextMessageReconnectPolicy policy) throws Exception {
        var changed = new Semaphore(0);
        WorkerLifecycle.Listener wake = ignored -> changed.release();
        worker.addListener(wake);
        int unavailable = 0;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                observer.state(null, "preparing");
                worker.start();
                WorkerLifecycle.Snapshot state;
                while (true) {
                    changed.acquire();
                    changed.drainPermits();
                    // Notifications can race. Re-read the current level off the SDK threads.
                    state = worker.snapshot();
                    if (state.state() == WorkerLifecycle.State.STOPPED) break;
                    switch (state.connectionState()) {
                        case CONNECTING -> observer.state(state.workerId(), "prepared");
                        case OPEN -> {
                            unavailable = 0;
                            observer.state(state.workerId(), "socket_open");
                        }
                        case DISCONNECTED -> observer.state(state.workerId(), "disconnected");
                        default -> { }
                    }
                }
                if (state.stopReason() == WorkerLifecycle.StopReason.COOLDOWN) {
                    observer.state(state.workerId(), "cooldown");
                    Thread.sleep(Math.max(0, state.cooldownUntilMillis() - System.currentTimeMillis()));
                } else if (state.stopReason() == WorkerLifecycle.StopReason.UNAVAILABLE) {
                    if (state.connectionState() == WorkerLifecycle.ConnectionState.EXHAUSTED
                            || ++unavailable >= policy.maxUnstableAttempts()) {
                        observer.state(null, "exhausted");
                        return;
                    }
                    observer.state(null, "disconnected");
                    Thread.sleep(policy.reconnectInterval().toMillis());
                } else {
                    observer.state(null, state.stopReason() == WorkerLifecycle.StopReason.REJECTED
                            ? "rejected" : "stopped");
                    return;
                }
            }
        } finally {
            worker.removeListener(wake);
        }
    }

    static void atomicJson(Path file, Map<String, ?> value) throws IOException {
        Path staged = Files.createTempFile(file.toAbsolutePath().getParent(), "worker-state-", ".tmp");
        try {
            Files.writeString(staged, Jsons.toJson(value));
            Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(staged);
        }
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
                row.put("provider", r.provider()); row.put("ordinal", r.ordinal()); row.put("models", r.upstream().models());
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
            atomicJson(config.status(), Map.of("hostKey", config.hostKey(),
                    "authenticationMode", config.authenticationMode(), "replicas", replicas.values()));
        }
    }
}
