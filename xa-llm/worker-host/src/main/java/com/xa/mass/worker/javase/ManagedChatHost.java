package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.error.WorkerErrorCode;
import com.xa.mass.worker.error.WorkerException;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import okhttp3.OkHttpClient;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** One control loop per Host. Only stopped runs are eligible for explicit preparation. */
final class ManagedChatHost implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(ManagedChatHost.class.getName());
    private static final TextMessageReconnectPolicy POLICY = TextMessageReconnectPolicy.defaults();
    private static final int BATCH = 100;
    private final Path status;
    private final String hostKey;
    private final String authentication;
    private final Map<String, Provider> providers = new LinkedHashMap<>();
    private final ExecutorService health = Executors.newVirtualThreadPerTaskExecutor();
    private final JavaWorkerManager manager;
    private long nextWrite;
    private boolean dirty = true;

    private final String instance;
    private final WorkerStreamDefinition.Drain drain;
    private volatile int connected;

    ManagedChatHost(ChatHostConfig config) { this(config, null, null); }

    ManagedChatHost(ChatHostConfig config, String instance, WorkerStreamDefinition.Drain drain) {
        this.status = config.status();
        this.hostKey = config.hostKey();
        this.authentication = config.authenticationMode();
        this.instance = instance;
        this.drain = drain;
        var builder = JavaWorkerManager.builder(config.runtime(), "chat-workers", WorkerTransportType.WEBSOCKET)
                .batchWorkerKind("CLIENT_KEY").options(ChatWorker.options(config.credential()));
        try {
            for (var replica : config.replicas()) {
                if (instance != null && !replica.provider().equals(instance)) continue;
                var provider = providers.computeIfAbsent(replica.provider(), ignored -> new Provider());
                var slot = new Slot(replica);
                provider.slots.add(slot);
                var stream = new ChatStreamingHandler(replica.upstream(), provider.http, provider.calls).definition();
                slot.stream = drain == null ? stream : stream.withDrain(drain);
                builder.streamingReplica(replica.clientKey(),
                        () -> replica.upstream().properties(replica.clientKey(), replica.ordinal()),
                        slot.stream);
            }
            manager = builder.build();
        } catch (RuntimeException failure) {
            closeProviders();
            throw failure;
        }
    }

    void run() throws Exception {
        publish(true);
        for (var provider : providers.values()) {
            provider.ready = health.submit(() -> {
                ChatWorkerHost.awaitHealth(provider.slots.getFirst().replica.health());
                return null;
            });
        }
        try {
            for (;;) {
                boolean live = false;
                for (var provider : providers.values()) {
                    if (Thread.interrupted()) throw new InterruptedException();
                    if (!provider.ready.isDone()) {
                        live = true;
                        continue;
                    }
                    provider.ready.get();
                    live |= advance(provider);
                }
                publish(false);
                if (!live) throw new IllegalStateException("All Chat replicas have stopped");
                Thread.sleep(100);
            }
        } catch (InterruptedException shutdown) {
            // Clear interruption before closing the Manager and publishing the final snapshot.
        }
    }

    private boolean advance(Provider provider) {
        long now = System.currentTimeMillis();
        int opening = 0;
        boolean live = false;
        var batch = new ArrayList<Slot>(BATCH);
        for (var slot : provider.slots) {
            if (drain != null && drain.withdrawn()) {
                if (slot.terminal) continue;
                if (slot.stream.withdrawnAndIdle()) {
                    manager.stop(slot.key());
                    slot.end("stopped");
                    dirty = true;
                } else live = true;
                continue;
            }
            if (slot.running) {
                dirty |= slot.observe(manager.snapshot(slot.key()), now);
                if (slot.state.equals("prepared")) opening++;
            }
            if (slot.terminal) continue;
            live = true;
            if (!slot.running && slot.retryAt <= now && batch.size() < BATCH) batch.add(slot);
        }
        // One wave per Provider. Physical reconnects are owned by the SDK and do not block new runs.
        if (opening == 0 && !batch.isEmpty()) {
            try {
                manager.prepareAndStart(batch.stream().map(Slot::key).toList());
                for (var slot : batch) {
                    slot.running = true;
                    dirty |= slot.observe(manager.snapshot(slot.key()), System.currentTimeMillis());
                }
            } catch (WorkerException failure) {
                LOG.log(System.Logger.Level.WARNING, "Batch Prepare failed ({0})", failure.errorCode());
                for (var slot : batch) {
                    if (failure.errorCode() == WorkerErrorCode.WORKER_CONTROL_UNAVAILABLE) {
                        slot.unavailable(System.currentTimeMillis());
                    } else slot.end("rejected");
                }
                dirty = true;
            }
        }
        return live;
    }

    int connected() { return connected; }

    private void publish(boolean force) throws IOException {
        if (instance != null) {
            if (force || dirty) {
                connected = (int) providers.get(instance).slots.stream().filter(s -> s.state.equals("socket_open")).count();
                dirty = false;
            }
            return;
        }
        long now = System.nanoTime();
        if (!force && now - nextWrite < 0) return;
        nextWrite = now + TimeUnit.SECONDS.toNanos(1);
        var summaries = new LinkedHashMap<String, Object>();
        for (var entry : providers.entrySet()) {
            var provider = entry.getValue();
            var counts = provider.calls.snapshot();
            dirty |= !counts.equals(provider.last);
            provider.last = counts;
            var summary = new LinkedHashMap<String, Object>(counts);
            summary.put("maxParallel", provider.slots.size());
            summary.put("socketOpen", provider.slots.stream().filter(s -> s.state.equals("socket_open")).count());
            summaries.put(entry.getKey(), summary);
        }
        if (!force && !dirty) return;
        var rows = providers.values().stream().flatMap(p -> p.slots.stream()).map(Slot::row).toList();
        ChatWorkerHost.atomicJson(status, Map.of("hostKey", hostKey,
                "authenticationMode", authentication, "providers", summaries, "replicas", rows));
        dirty = false;
    }

    @Override public void close() throws IOException {
        try {
            manager.close();
        } finally {
            closeProviders();
            for (var provider : providers.values()) {
                for (var slot : provider.slots) if (!slot.terminal) slot.end("stopped");
            }
            publish(true);
        }
    }

    private void closeProviders() {
        health.shutdownNow();
        providers.values().forEach(provider -> MessagesProvider.close(provider.http));
    }

    private static final class Provider {
        final OkHttpClient http = MessagesProvider.http();
        final ChatStreamingHandler.Calls calls = new ChatStreamingHandler.Calls();
        final List<Slot> slots = new ArrayList<>();
        Future<?> ready;
        Map<String, Long> last;
    }

    static final class Slot {
        final ChatHostConfig.Replica replica;
        WorkerStreamDefinition<?> stream;
        String state, id;
        boolean running, terminal;
        long retryAt;
        int failures;

        Slot(ChatHostConfig.Replica replica) {
            this.replica = replica;
            state = replica.health() == null ? "preparing" : "awaiting_health";
        }

        String key() { return replica.clientKey(); }

        boolean observe(WorkerLifecycle.Snapshot snapshot, long now) {
            String old = state, previous = id;
            if (snapshot.workerId() != null) id = snapshot.workerId();
            running = snapshot.state() == WorkerLifecycle.State.RUNNING;
            if (running) {
                state = switch (snapshot.connectionState()) {
                    case OPEN -> { failures = 0; yield "socket_open"; }
                    case DISCONNECTED -> "disconnected";
                    default -> "prepared";
                };
            } else if (snapshot.stopReason() == WorkerLifecycle.StopReason.COOLDOWN) {
                state = "cooldown";
                retryAt = snapshot.cooldownUntilMillis();
            } else if (snapshot.connectionState() == WorkerLifecycle.ConnectionState.EXHAUSTED) {
                end("exhausted");
            } else if (snapshot.stopReason() == WorkerLifecycle.StopReason.UNAVAILABLE) {
                unavailable(now);
            } else {
                end(snapshot.stopReason() == WorkerLifecycle.StopReason.REJECTED ? "rejected" : "stopped");
            }
            return !state.equals(old) || !Objects.equals(id, previous);
        }

        void unavailable(long now) {
            if (++failures >= POLICY.maxUnstableAttempts()) end("exhausted");
            else {
                state = "disconnected";
                retryAt = now + POLICY.reconnectInterval().toMillis();
            }
        }

        void end(String phase) {
            state = phase;
            terminal = true;
        }

        Map<String, Object> row() {
            var row = new LinkedHashMap<String, Object>();
            row.put("provider", replica.provider());
            row.put("ordinal", replica.ordinal());
            row.put("models", replica.upstream().models());
            row.put("clientWorkerKey", key());
            row.put("workerId", id);
            row.put("state", state);
            return row;
        }
    }
}
