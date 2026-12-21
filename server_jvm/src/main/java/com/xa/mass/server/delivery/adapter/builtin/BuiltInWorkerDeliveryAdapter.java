package com.xa.mass.server.delivery.adapter.builtin;

import static com.xa.mass.server.worker.endpoint.WorkerEndpointDirectory.BUILT_IN;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.*;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;

import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog.RegistrationStatus;
import com.xa.mass.server.delivery.application.WorkerDeliveryService;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.task.call.TaskRpcStreamService.Definition;
import com.xa.mass.server.worker.identity.WorkerIdentityService;
import com.xa.mass.worker.execution.WorkerOutcomeReports;
import com.xa.mass.worker.runtime.WorkerStreams;
import com.xa.mass.workerdelivery.adapter.application.AdapterServiceability;
import com.xa.mass.workerdelivery.adapter.application.UndeliveredTask;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.adapter.application.WorkerConnectionState;
import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapter;
import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapterErrorCode;
import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapterState;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/** One in-process consumer of the ordinary Worker mailbox. The entry key is the scheduling decision. */
public final class BuiltInWorkerDeliveryAdapter implements WorkerDeliveryAdapter, BuiltInWorkerHost.Routes {
    private static final System.Logger LOG = System.getLogger(BuiltInWorkerDeliveryAdapter.class.getName());
    private static final int BATCH = WorkerDeliveryService.MAX_ADAPTER_RESULT_BATCH_SIZE;
    // Only unclean stops leave entries. Do not overlap an old Handler after a same-JVM restart.
    private static final Map<String, ExecutorService> DRAINING = new ConcurrentHashMap<>();
    private final List<BuiltInWorkers> declarations;
    private final WorkerIdentityService identities;
    private final WorkerResourceCatalog catalog;
    private final WorkerDeliveryService delivery;
    private final VerifiedRouteExtension extension;
    private final boolean privateDelivery;
    private final Map<String, Binding> routes = new ConcurrentHashMap<>();
    private final Map<String, Installation> managed = new ConcurrentHashMap<>();
    private final Set<String> previous = ConcurrentHashMap.newKeySet();
    private final Definition streaming;
    private final BuiltInWorkerHost host;
    private int changes;
    private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("built-in-deadlines").factory());
    private final Thread reader = Thread.ofPlatform().daemon().name("built-in-commands").unstarted(this::consume);
    private volatile WorkerDeliveryAdapterState state = WorkerDeliveryAdapterState.REGISTERED;

    public BuiltInWorkerDeliveryAdapter(List<BuiltInWorkers> declarations, WorkerIdentityService identities,
            WorkerResourceCatalog catalog, WorkerDeliveryService delivery, @Nullable Definition streaming,
            @Nullable VerifiedRouteExtension extension) {
        this(declarations, identities, catalog, delivery, streaming, extension, null);
    }

    public BuiltInWorkerDeliveryAdapter(List<BuiltInWorkers> declarations, WorkerIdentityService identities,
            WorkerResourceCatalog catalog, WorkerDeliveryService delivery, @Nullable Definition streaming,
            @Nullable VerifiedRouteExtension extension, @Nullable BuiltInWorkerHost host) {
        this.streaming = streaming;
        this.host = host;
        this.declarations = List.copyOf(declarations);
        this.identities = identities;
        this.catalog = catalog;
        this.delivery = delivery;
        this.extension = extension;
        this.privateDelivery = streaming != null && streaming.privateDelivery();
        timer.setRemoveOnCancelPolicy(true);
        var names = new HashSet<String>();
        for (var workers : declarations) {
            if (!names.add(workers.name)) throw new IllegalArgumentException("Duplicate built-in Worker declaration");
            validate(workers);
        }
    }

    private void validate(BuiltInWorkers workers) {
        if (workers.stream != null) {
            if (streaming == null || extension == null || !workers.streams(streaming.group(), streaming.event()))
                throw new IllegalArgumentException("Built-in streaming requires the matching local RPC definition");
        } else if (streaming != null && (workers.events.contains(streaming.event())
                || privateDelivery && workers.group.equals(streaming.group()))) {
            throw new IllegalArgumentException("Streaming event or private Group cannot run ordinary Handlers");
        }
    }

    @Override public String adapterId() { return BUILT_IN; }
    @Override public WorkerDeliveryAdapterState state() { return state; }
    @Override public void revokeWorkerConnection(String id, long until) {
        throw new UnsupportedOperationException("Built-in Workers have no network connection");
    }

    @Override public synchronized void start() {
        if (state != WorkerDeliveryAdapterState.REGISTERED) throw new IllegalStateException("Already started or closed");
        DRAINING.values().removeIf(ExecutorService::isTerminated);
        for (var workers : declarations) register(workers, null);
        state = WorkerDeliveryAdapterState.RUNNING;
        availability(routes.values(), WorkerConnectionState.CONNECTED);
        if (host != null) previous.addAll(host.priorDeclarations());
        if (!routes.isEmpty() || !previous.isEmpty()) reader.start();
        if (host != null) host.started(this);
    }

    private void register(BuiltInWorkers workers, @Nullable Installation owner) {
        var group = catalog.getWorkerGroupDescriptors(List.of(workers.group)).get(workers.group);
        if (group == null || !group.eventCodes().containsAll(workers.events))
            throw new IllegalArgumentException("Missing built-in Worker Group or event: " + workers.group);
        for (int offset = 0; offset < workers.count; ) {
            int size = Math.min(BATCH, workers.count - offset);
            var keys = new ArrayList<String>(size);
            var properties = new ArrayList<DeliveryReport>(size);
            for (int i = 1; i <= size; i++) {
                keys.add("built-in:" + workers.name.length() + ":" + workers.name + ":" + (offset + i));
            }
            var ids = identities.registerAll(workers.group, keys);
            var bindings = catalog.registerWorkers(workers.group, ids, BUILT_IN);
            for (int i = 0; i < size; i++) {
                String id = ids.get(i);
                if (DRAINING.containsKey(id))
                    throw new IllegalStateException("Previous built-in Handler has not stopped: " + id);
                var result = bindings.get(id);
                if (result == null || !(result.status() == RegistrationStatus.OK || result.status() == RegistrationStatus.NOOP)
                        || !BUILT_IN.equals(result.endpointManagerId()) || routes.containsKey(id))
                    throw new IllegalStateException("Built-in Worker binding conflict: " + id);
                var facts = WorkerDeliveryCodec.copyWorkerProperties(workers.properties.apply(offset + i + 1));
                var route = new Binding(id, workers, owner);
                if (routes.putIfAbsent(id, route) != null) throw new IllegalStateException("Duplicate route");
                if (owner != null) owner.installed.add(route);
                if (route.streams != null)
                    facts = extension.observe(route, true, null, true, facts);
                properties.add(DeliveryReport.create(ADAPTER, BUILT_IN, SYSTEM, ADAPTER_WORKER_PROPERTIES_OBSERVED,
                        "", Jsons.toJson(Map.of("workerId", id, "properties", facts)), ""));
            }
            publish(properties);
            offset += size;
        }
    }

    private synchronized void beginChange() {
        if (state != WorkerDeliveryAdapterState.RUNNING) throw new IllegalStateException("Adapter unavailable");
        changes++;
    }

    private synchronized void endChange() {
        changes--;
        notifyAll();
    }

    @Override public void install(BuiltInWorkers workers, Runnable release) {
        var owner = new Installation(workers.name, release);
        try {
            beginChange();
        } catch (RuntimeException failure) {
            release.run();
            throw failure;
        }
        try {
            validate(workers);
            if (host == null || workers.stream == null || !host.supports(workers.group, workers.stream.eventName())
                    || managed.putIfAbsent(workers.name, owner) != null)
                throw new IllegalStateException("Invalid or duplicate managed declaration");
            register(workers, owner);
            synchronized (this) {
                if (state != WorkerDeliveryAdapterState.RUNNING) throw new IllegalStateException("Adapter stopping");
                if (reader.getState() == Thread.State.NEW) reader.start();
            }
            owner.open();
            availability(owner.installed, WorkerConnectionState.CONNECTED);
            owner.ready = true;
        } catch (RuntimeException failure) {
            owner.stop(false);
            owner.retire();
            throw failure;
        } finally {
            endChange();
        }
    }

    @Override public boolean withdraw(String name, boolean onlyIfIdle) {
        beginChange();
        try {
            var owner = managed.get(name);
            if (owner == null) return true;
            if (!owner.ready || !owner.stop(onlyIfIdle)) return false;
            owner.retire();
            return true;
        } finally {
            endChange();
        }
    }

    /** Snapshot accepting replicas of one declaration. A draining installation cannot be targeted. */
    public List<String> installedIds(String group, String name) {
        var owner = managed.get(name);
        if (owner != null) {
            synchronized (owner) {
                if (!owner.ready || !owner.accepting) return List.of();
                return owner.installed.stream().filter(r -> r.workers.group.equals(group)).map(Binding::workerId).toList();
            }
        }
        return routes.values().stream().filter(r -> r.owner == null && r.current()
                && r.workers.group.equals(group) && r.workers.name.equals(name)).map(Binding::workerId).toList();
    }

    @Override public BuiltInWorkerHost.Observation observe(String name) {
        var owner = managed.get(name);
        return owner == null ? BuiltInWorkerHost.Observation.ABSENT : owner.observe();
    }

    // Synchronization only covers admission and local reference counts. A ref spans the
    // handoff, then the complete WorkerStreams runnable (including its terminal send).
    private final class Installation {
        final String name;
        final Runnable release;
        final List<Binding> installed = new ArrayList<>();
        long opened;
        boolean reused;
        volatile boolean accepting;
        volatile boolean ready;
        private boolean withdrawn;
        private boolean retiring;
        private int active;

        Installation(String name, Runnable release) {
            this.name = name;
            this.release = release;
        }

        void open() {
            reused = !previous.add(name);
            opened = System.nanoTime();
            accepting = true;
        }

        synchronized boolean enter(Binding route) {
            if (!accepting) return false;
            retain(route);
            return true;
        }

        synchronized void retain(Binding route) {
            if (route.refs++ == 0) active++;
        }

        void exit(Binding route) {
            synchronized (this) {
                if (--route.refs != 0 || --active != 0 || !retiring) return;
            }
            dispose();
        }

        synchronized boolean stop(boolean onlyIfIdle) {
            if (withdrawn || onlyIfIdle && active != 0) return false;
            accepting = false;
            withdrawn = true;
            return true;
        }

        synchronized BuiltInWorkerHost.Observation observe() {
            return new BuiltInWorkerHost.Observation(accepting ? installed.size() : 0, active, withdrawn);
        }

        void retire() {
            try {
                if (opened != 0) availability(installed, WorkerConnectionState.DISCONNECTED);
            } catch (RuntimeException failure) {
                log("withdraw", failure);
            }
            synchronized (this) {
                retiring = true;
                if (active != 0) return;
            }
            dispose();
        }

        void dispose() {
            for (var route : installed) {
                routes.remove(route.id, route);
                route.close();
            }
            try { release.run(); }
            finally { managed.remove(name, this); }
        }
    }

    private void publish(List<DeliveryReport> batch) {
        if (delivery.appendBuiltInReports(batch).acceptedCount() != batch.size())
            throw new IllegalStateException("Built-in Worker evidence rejected");
    }

    private void availability(Iterable<Binding> bindings, WorkerConnectionState status) {
        var batch = new ArrayList<DeliveryReport>(BATCH);
        for (var route : bindings) {
            var id = route.id;
            batch.add(AdapterServiceability.connectionChanged(BUILT_IN, id, status, System.currentTimeMillis()));
            if (batch.size() == BATCH) {
                publish(batch);
                batch = new ArrayList<>(BATCH);
            }
        }
        if (!batch.isEmpty()) publish(batch);
    }

    private void consume() {
        // Reader-local. A missing fixed route cannot reconnect. Keep only correlation until the real deadline.
        var pending = new PriorityQueue<>(Comparator.comparingLong(UndeliveredTask::deadline));
        long backoff = 1;
        boolean unavailable = false;
        while (state == WorkerDeliveryAdapterState.RUNNING) {
            try {
                reportExpired(pending);
                var commands = delivery.consumeBuiltInCommands();
                unavailable = false;
                for (var entry : commands.entrySet()) {
                    if (state != WorkerDeliveryAdapterState.RUNNING) return;
                    try {
                        deliver(entry.getKey(), entry.getValue(), pending);
                    } catch (RuntimeException failed) {
                        log("deliver", failed);
                    }
                }
                if (!commands.isEmpty()) {
                    backoff = 1;
                    continue;
                }
            } catch (RuntimeException failed) {
                if (!unavailable) log("consume", failed);
                unavailable = true;
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException stopped) {
                return;
            }
            backoff = Math.min(unavailable ? 1000 : 20, backoff * 2);
        }
    }

    private void reportExpired(PriorityQueue<UndeliveredTask> pending) {
        if (pending.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (pending.peek().deadline() > now) return;
        var failures = new ArrayList<DeliveryReport>();
        var evidence = new ArrayList<DeliveryReport>();
        while (!pending.isEmpty() && pending.peek().deadline() <= now && failures.size() < BATCH) {
            var expired = pending.remove();
            failures.add(expired.failure(BUILT_IN));
            evidence.add(expired.evidence(BUILT_IN, now));
        }
        // Admission is independent. A lost TASK report must not suppress route evidence.
        for (var batch : List.of(failures, evidence)) {
            try {
                publish(batch);
            } catch (RuntimeException failed) {
                log("expiry." + batch.getFirst().dst(), failed);
            }
        }
    }

    private void deliver(String id, DeliveryCommand command, PriorityQueue<UndeliveredTask> pending) {
        boolean expired = command.executeBeforeMillis() <= System.currentTimeMillis();
        if (!expired && command.dst() == ADAPTER && command.src() == KERNEL
                && AdapterServiceability.CONNECTION_SNAPSHOT_EVENT.equals(command.messageType())) {
            publish(List.of(probe(command)));
            return;
        }
        if (command.src() != TASK || command.dst() != WORKER || command.forward().isEmpty()) return;
        Binding route = routes.get(id);
        if (expired || route == null || !route.current() || route.owner != null && !route.owner.enter(route)) {
            // At most one deferred batch plus already expired entries from the current read.
            if (pending.size() < (expired ? 2 * BATCH : BATCH)) {
                pending.add(new UndeliveredTask(id, command));
            } else {
                LOG.log(System.Logger.Level.WARNING, "adapterId={0} operation=builtIn.expiry pending limit reached, evidence dropped",
                        BUILT_IN);
            }
            return;
        }
        try {
            dispatch(route, command);
        } finally {
            if (route.owner != null) route.owner.exit(route);
        }
    }

    private void dispatch(Binding route, DeliveryCommand command) {
        if (route.streams != null) {
            // A private route never falls through to ordinary delivery.
            if (extension.deliver(route, command) != VerifiedRouteExtension.Dispatch.PASS || privateDelivery) return;
        }
        if (route.busy.compareAndSet(false, true)) {
            try {
                route.submit(() -> route.execute(command));
            } catch (RuntimeException rejected) {
                route.busy.set(false);
                throw rejected;
            }
        }
    }

    private DeliveryReport probe(DeliveryCommand command) {
        try {
            var states = new LinkedHashMap<String, WorkerConnectionState>();
            for (String id : AdapterServiceability.parseWorkerIds(command.payload())) {
                Binding route = routes.get(id);
                states.put(id, route != null && route.current() && (route.owner == null || route.owner.accepting)
                        ? WorkerConnectionState.CONNECTED : WorkerConnectionState.UNKNOWN);
            }
            return DeliveryReport.fromCommand(command, ADAPTER, BUILT_IN, ADAPTER_COMMAND_SUCCEEDED,
                    "", AdapterServiceability.snapshotPayload(states));
        } catch (RuntimeException failure) {
            var code = failure instanceof AdapterServiceability.InvalidPayload
                    ? WorkerDeliveryAdapterErrorCode.ADAPTER_COMMAND_INVALID
                    : WorkerDeliveryAdapterErrorCode.ADAPTER_EVENT_EXECUTION_FAILED;
            LOG.log(System.Logger.Level.WARNING, "errorCode={0} operation=builtIn.probe failureType={1}",
                    code.code(), failure.getClass().getName());
            return DeliveryReport.fromCommand(command, ADAPTER, BUILT_IN, ADAPTER_COMMAND_FAILED,
                    Integer.toString(code.code()), "null");
        }
    }

    private static void log(String operation, RuntimeException error) {
        LOG.log(System.Logger.Level.WARNING, "errorCode={0} operation=builtIn.{1} failureType={2}",
                ServerErrorCode.WORKER_DELIVERY_UNAVAILABLE.code(), operation, error.getClass().getName());
    }

    private final WorkerStreams.Output<Binding> output = new WorkerStreams.Output<>() {
        @Override public boolean current(Binding route) { return route.current(); }
        @Override public boolean send(Binding route, DeliveryReport report) {
            if (!route.current()) return false;
            if (extension.receive(route, report)) return true;
            return report.dst() == TASK && route.report(report);
        }
    };

    private final class Binding extends VerifiedRouteExtension.Route {
        final String id;
        final BuiltInWorkers workers;
        final WorkerStreams<Binding> streams;
        final AtomicBoolean busy = new AtomicBoolean();
        volatile boolean closed;

        final Installation owner;
        volatile int refs;

        Binding(String id, BuiltInWorkers workers, Installation owner) {
            this.owner = owner;
            this.id = id;
            this.workers = workers;
            this.streams = workers.stream == null ? null : new WorkerStreams<>(workers.stream,
                    owner == null ? handlers : this::submit, timer, output);
        }

        private void submit(Runnable work) {
            if (owner == null) {
                handlers.execute(work);
                return;
            }
            owner.retain(this);
            try {
                handlers.execute(() -> {
                    try { work.run(); }
                    finally { owner.exit(this); }
                });
            } catch (RuntimeException failure) {
                owner.exit(this);
                throw failure;
            }
        }

        @Override public long admissionStartNanos() {
            return owner != null && owner.reused ? owner.opened : 0L;
        }
        @Override public String workerId() { return id; }
        @Override public String verifiedGroupId() { return workers.group; }
        @Override public boolean current() { return !closed && state != WorkerDeliveryAdapterState.CLOSED; }
        @Override protected boolean write(DeliveryCommand command) {
            if (command.src() == TASK && state != WorkerDeliveryAdapterState.RUNNING) return false;
            return streams.accept(this, id, command);
        }
        @Override public void close() {
            closed = true;
            if (streams != null) {
                streams.disconnected(this);
                extension.disconnected(this);
            }
        }

        void execute(DeliveryCommand command) {
            DeliveryReport terminal;
            try {
                if (state != WorkerDeliveryAdapterState.RUNNING) return;
                String forward = command.forward();
                var result = workers.dispatcher.execute(command, (tag, time, payload) -> {
                    try {
                        if (!current()) return false;
                        var observation = WorkerOutcomeReports.local(id, forward, tag, time, payload);
                        return observation != null && report(observation);
                    } catch (RuntimeException rejected) {
                        return false;
                    }
                });
                if (result.isEmpty()) return;
                terminal = result.get().toReport(id, command);
            } catch (RuntimeException failed) {
                log("execute", failed);
                return;
            } finally {
                busy.set(false);
            }
            report(terminal);
        }

        boolean report(DeliveryReport report) {
            if (!current()) return false;
            try {
                return delivery.appendBuiltInReports(List.of(report)).acceptedCount() == 1;
            } catch (RuntimeException failed) {
                log("report", failed);
                return false;
            }
        }
    }

    @Override public synchronized void close() {
        if (state == WorkerDeliveryAdapterState.CLOSED) return;
        boolean running = state == WorkerDeliveryAdapterState.RUNNING;
        state = WorkerDeliveryAdapterState.STOPPING;
        boolean interrupted = false;
        try {
            while (changes != 0) {
                try { wait(); } catch (InterruptedException e) { interrupted = true; }
            }
            if (running) {
                try {
                    reader.join(1000);
                } finally {
                    // Dispatch abort actions before closing their executor, even on an interrupted stop.
                    for (var route : routes.values()) if (route.streams != null) route.streams.disconnected(route);
                }
                handlers.shutdown();
                if (!handlers.awaitTermination(5, TimeUnit.SECONDS))
                    LOG.log(System.Logger.Level.WARNING, "errorCode={0} operation=builtIn.close Handler shutdown timed out",
                            ServerErrorCode.WORKER_DELIVERY_UNAVAILABLE.code());
            }
        } catch (InterruptedException stop) {
            interrupted = true;
        } finally {
            state = WorkerDeliveryAdapterState.CLOSED;
            handlers.shutdownNow();
            if (running && !handlers.isTerminated()) {
                for (var route : routes.values()) {
                    if (route.refs != 0 || route.busy.get() || route.streams != null && route.streams.hasActiveExecution())
                        DRAINING.put(route.id, handlers);
                }
            }
            timer.shutdownNow();
            try {
                routes.values().forEach(Binding::close);
                for (var owner : List.copyOf(managed.values())) {
                    if (owner.stop(false)) owner.retire();
                }
                if (running) availability(routes.values().stream().filter(r -> r.owner == null).toList(),
                        WorkerConnectionState.DISCONNECTED);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
