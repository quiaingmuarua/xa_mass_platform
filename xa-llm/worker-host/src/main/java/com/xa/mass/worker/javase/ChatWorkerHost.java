package com.xa.mass.worker.javase;

import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.worker.runtime.WorkerLifecycle;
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

    static String supplyJson(SupplySummary supply) {
        return new com.google.gson.Gson().toJson(supply);
    }

    public static void main(String[] args) throws Exception {
        var flags = args.length < 2 ? List.<String>of() : Arrays.asList(args).subList(2, args.length);
        boolean check = flags.contains("--check");
        boolean review = flags.contains("--channel-review");
        boolean detailed = flags.contains("--supply-summary");
        if (args.length < 2 || !"--config".equals(args[0]) || (!check && !flags.isEmpty())
                || review && (detailed || flags.contains("--built-in"))
                || !Set.of("--check", "--built-in", "--supply-summary", "--channel-review").containsAll(flags)
                || new HashSet<>(flags).size() != flags.size()) {
            throw new IllegalArgumentException("Expected --config file [--check [--built-in] [--supply-summary | --channel-review]]");
        }
        if (flags.contains("--built-in")) {
            var supply = BuiltInHostConfig.read(args[1]).supply();
            System.out.println(detailed ? supplyJson(supply) : Jsons.toJson(supply.basic("built-in")));
            return;
        }
        ChatHostConfig config;
        try {
            if (review) {
                System.out.println(new com.google.gson.Gson().toJson(ChatHostConfig.review(Path.of(args[1]))));
                return;
            }
            config = check ? ChatHostConfig.read(Path.of(args[1]), false) : ChatHostConfig.launch(Path.of(args[1]));
        } catch (ProviderConfig.InvalidSetting invalid) {
            throw invalid;
        } catch (IOException | RuntimeException invalid) {
            // URI and filesystem exceptions may include user input or credential paths.
            throw new IllegalArgumentException("Check worker.json, Runtime URL, Provider endpoints and credential files");
        }
        if (check) {
            System.out.println(detailed ? supplyJson(config.supply()) : Jsons.toJson(config.summary()));
            return;
        }
        var main = Thread.currentThread();
        var stopped = new CountDownLatch(1);
        var shutdown = new Thread(() -> {
            main.interrupt();
            try { stopped.await(8, TimeUnit.SECONDS); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        }, "chat-host-stop");
        Runtime.getRuntime().addShutdownHook(shutdown);
        if (config.managed()) {
            try (var host = new RemoteHost(Path.of(args[1]))) {
                host.run();
            } finally {
                stopped.countDown();
            }
            return;
        }
        try (var host = new ManagedChatHost(config)) {
            host.run();
        } finally {
            stopped.countDown();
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
                    Thread.sleep(policy.reconnectDelayMillis(unavailable));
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

    static void awaitHealth(URI uri) throws InterruptedException {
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
}
