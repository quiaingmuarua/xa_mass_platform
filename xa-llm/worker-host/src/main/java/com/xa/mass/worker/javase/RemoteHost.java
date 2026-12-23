package com.xa.mass.worker.javase;

import com.google.gson.Gson;
import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.javase.HostManagement.RemoteInstance;
import com.xa.mass.worker.javase.HostManagement.Reply;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A single management identity survives withdrawal of every inference installation. */
final class RemoteHost implements AutoCloseable {
    private static final Gson JSON = new Gson();
    private final RemoteFile file;
    private final String boot = UUID.randomUUID().toString();
    private final Map<String, Installation> installed = new LinkedHashMap<>();
    private volatile String managerState = "preparing";
    private volatile String managerId;
    private boolean closed;
    private long nextStatus;
    private Map<String, ?> published = Map.of();

    RemoteHost(Path path) throws IOException { file = new RemoteFile(path); }

    private static final class Installation {
        final WorkerStreamDefinition.Drain drain = new WorkerStreamDefinition.Drain();
        final Thread thread;
        volatile ManagedChatHost host;
        volatile boolean failed;
        boolean retiring;

        Installation(ChatHostConfig config, String id) {
            thread = Thread.ofVirtual().name("llm-provider-" + id).start(() -> {
                try (var current = new ManagedChatHost(config, id, drain)) {
                    host = current;
                    current.run();
                } catch (Exception failure) {
                    failed = true;
                } finally { host = null; }
            });
        }

        int connected() {
            var current = host;
            return current == null ? 0 : current.connected();
        }

        void withdraw() {
            drain.withdraw();
            retiring = true;
        }
        boolean finish() {
            if (!retiring || drain.active() != 0) return false;
            if (!thread.isAlive()) return true;
            thread.interrupt();
            return false;
        }
    }

    private void startProviders() {
        var config = file.config();
        var slots = new LinkedHashMap<String, List<ChatHostConfig.Replica>>();
        for (var r : config.replicas()) slots.computeIfAbsent(r.provider(), ignored -> new ArrayList<>()).add(r);
        slots.forEach((id, replicas) -> {
            if (file.enabled(id)) install(id, replicas);
        });
    }

    private void install(String id, List<ChatHostConfig.Replica> replicas) {
        // Each installation pins only its own replica settings, never the old Host snapshot.
        var c = file.config();
        var local = new ChatHostConfig(c.hostKey(), c.runtime(), c.status(), c.authenticationMode(),
                c.credential(), List.copyOf(replicas),
                SupplySummary.capture(c.hostKey(), "remote", Map.of(),
                        Map.of(id, c.supply().providers().get(id))), true);
        installed.put(id, new Installation(local, id));
    }

    void run() throws Exception {
        startProviders();
        String hostKey = file.config().hostKey();
        var event = WorkerEventDefinition.extension(HostManagement.CAPABILITY,
                WorkerEventParameterResolvers.jsonMap(), this::handle);
        try (var manager = JavaWorker.create(file.config().runtime(), HostManagement.GROUP, "manager/" + hostKey,
                WorkerTransportType.WEBSOCKET, () -> Map.of("llm.hostKey", hostKey, "llm.hostManagementVersion", "1"),
                List.of(event), ChatWorker.options(file.config().credential()))) {
            var control = Thread.ofVirtual().name("llm-host-manager").start(() -> {
                try {
                    ChatWorkerHost.runReplica(manager, (id, phase) -> {
                        if (id != null) managerId = id;
                        managerState = phase;
                    }, TextMessageReconnectPolicy.defaults());
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (Exception failure) { managerState = "unavailable"; }
            });
            try {
                while (!Thread.interrupted()) {
                    maintain();
                    Thread.sleep(100);
                }
            } catch (InterruptedException stopped) {
                // The shutdown hook waits for the local managers to close.
            } finally {
                control.interrupt();
                control.join();
            }
        }
    }

    private synchronized void maintain() {
        installed.values().removeIf(Installation::finish);
        long now = System.nanoTime();
        if (now - nextStatus < 0) return;
        nextStatus = now + TimeUnit.SECONDS.toNanos(1);
        var config = file.config();
        var providers = new TreeMap<String,Object>();
        for (String id : config.supply().providers().keySet()) {
            var p = observe(id);
            providers.put(id, Map.of("state", p.state(), "socketOpen", p.connected(),
                    "maxParallel", p.maxParallel(), "active", p.active()));
        }
        try {
            var status = Map.of("hostKey", config.hostKey(),
                    "authenticationMode", config.authenticationMode(), "providers", providers,
                    "managerState", managerState, "managerWorkerId", Objects.toString(managerId, ""),
                    "revision", file.revision());
            if (!status.equals(published)) {
                ChatWorkerHost.atomicJson(config.status(), status);
                published = status;
            }
        } catch (IOException failure) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Host status file unavailable");
            nextStatus = now + TimeUnit.MINUTES.toNanos(1);
        }
    }

    private RemoteInstance observe(String id) {
        var p = file.config().supply().providers().get(id);
        var live = installed.get(id);
        int count = live == null ? 0 : live.connected();
        String state = InstanceChange.state(file.enabled(id), count, p.maxParallel(),
                live != null && live.retiring, live != null && live.thread.isAlive() && !live.failed);
        return new RemoteInstance(p.apiProvider(), p.authentication(), p.usageType(), p.models(), p.maxParallel(),
                p.credentialConfigured(), file.enabled(id), state, count, live == null ? 0 : live.drain.active(), file.restriction(id));
    }

    private Reply reply(Map<String, SupplySummary.SupplyChannel> channels, Map<String, RemoteInstance> instances,
                        Integer next, String error) {
        return new Reply(1, file.config().hostKey(), boot, file.revision(), file.lastOperation(),
                Instant.now().toString(), channels, instances, next, error);
    }

    private String reject(String error) { return JSON.toJson(reply(Map.of(), Map.of(), null, error)); }

    private String page(int offset) {
        var supply = file.config().supply();
        var channels = new TreeMap<String, SupplySummary.SupplyChannel>();
        var instances = new TreeMap<String, RemoteInstance>();
        var ids = new ArrayList<>(new TreeSet<>(supply.apiProviders().keySet()));
        int channelCount = ids.size();
        ids.addAll(new TreeSet<>(supply.providers().keySet()));
        if (offset > ids.size()) return reject("invalid_offset");
        int end = offset, bytes = 1024;
        while (end < ids.size() && end - offset < 50) {
            String id = ids.get(end);
            boolean channel = end < channelCount;
            Object value = channel ? supply.apiProviders().get(id) : observe(id);
            bytes += JSON.toJson(value).getBytes(StandardCharsets.UTF_8).length + 80;
            if (bytes > HostManagement.LIMIT) break;
            if (channel) channels.put(id, (SupplySummary.SupplyChannel)value);
            else instances.put(id, (RemoteInstance)value);
            end++;
        }
        if (offset < ids.size() && offset == end) return reject("page_too_large");
        return JSON.toJson(reply(channels, instances, end == ids.size() ? null : end, null));
    }

    synchronized String handle(Map<String, Object> command) {
        try {
            if (closed) return reject("unavailable");
            command = new LinkedHashMap<>(command);
            if (!Long.valueOf(1L).equals(command.remove("schemaVersion"))) return reject("invalid_configuration");
            String op = ProviderConfig.text(command.get("operation"));
            boolean write = !op.equals("DESCRIBE") && !op.equals("OBSERVE");
            HostManagement.validate(command, write);
            if (!file.config().hostKey().equals(command.get("hostKey"))) return reject("identity_changed");
            if (command.containsKey("bootId") && !boot.equals(command.get("bootId"))) return reject("identity_changed");
            file.checkSource();
            if (op.equals("DESCRIBE") && Long.valueOf(0).equals(command.get("offset"))) return page(0);
            String id = (String)command.get("providerId");
            if (write && command.get("operationId").equals(file.lastOperation())) {
                if (!file.repeated(command)) return reject("operation_conflict");
            } else {
                if (!Long.valueOf(file.revision()).equals(command.get("expectedRevision"))) return reject("revision_conflict");
                if (op.equals("DESCRIBE")) return page(Math.toIntExact((Long)command.get("offset")));
                if (!file.config().supply().providers().containsKey(id)) return reject("unknown_instance");
                if (write) {
                    String restriction = file.restriction(id);
                    if (restriction != null) return reject(restriction);
                    var current = installed.get(id);
                    if (current != null && current.retiring) return reject("draining");
                    if ((op.equals("CONFIGURE") || op.equals("RESIZE")) && (file.enabled(id) || current != null)) return reject("disable_first");
                    if (op.equals("ENABLE") && current != null) return reject("already_enabled");
                    if (op.equals("DISABLE") && !file.enabled(id)) return reject("already_disabled");
                    file.save(id, command);
                    if (op.equals("DISABLE") && current != null) current.withdraw();
                    if (op.equals("ENABLE")) install(id, file.config().replicas().stream().filter(r -> r.provider().equals(id)).toList());
                }
            }
            return JSON.toJson(reply(Map.of(), Map.of(id, observe(id)), null, null));
        } catch (IllegalArgumentException invalid) { return reject("invalid_configuration"); }
        catch (IOException failure) { return reject("save_failed"); }
        catch (RuntimeException failed) { return reject("management_failed"); }
    }

    @Override public void close() throws IOException {
        synchronized (this) {
            closed = true;
            installed.values().forEach(i -> { i.withdraw(); i.thread.interrupt(); });
        }
        try {
            for (var i : installed.values()) i.thread.join();
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } finally { file.close(); }
    }
}
