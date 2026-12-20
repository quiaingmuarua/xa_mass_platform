package com.xa.mass.server.task.call;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.SERVER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.WORKER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_FAILED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_SUCCEEDED;

import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import com.xa.mass.kernel.delivery.ResultContextCodec;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** Short-lived execution routes for the local call consumer. */
final class StreamRoutes implements VerifiedRouteExtension {
    private static final String TRACE_EVENT = "platform.worker.stream.trace";
    private final StreamIngress ingress;
    private final TaskRpcStreamService.Definition definition;
    private final ResultContextCodec contexts = new ResultContextCodec();
    // Only live consumers. The verified Route independently owns terminal correlation.
    private final Map<String, Attempt> consumers = new ConcurrentHashMap<>();

    private final Map<Route, TaskRpcStreamService.Grant> grants = new ConcurrentHashMap<>();

    @Override
    public Map<String, String> observe(Route route, boolean local, String providerUser,
                                        boolean replaced, Map<String, String> properties) {
        var policy = definition.policy();
        if (policy == null || !definition.group().equals(route.verifiedGroupId())) return properties;
        var facts = new LinkedHashMap<>(properties);
        facts.remove(policy.property());
        synchronized (route) {
            grants.remove(route);
            if (replaced && route.current()) {
                var grant = policy.qualify(local, providerUser, facts);
                if (grant != null) {
                    grants.put(route, grant);
                    facts.put(policy.property(), grant.value());
                }
            }
        }
        return facts;
    }

    StreamRoutes(StreamIngress ingress, TaskRpcStreamService.Definition definition) {
        this.ingress = ingress;
        this.definition = definition;
    }

    @Override
    public Dispatch deliver(Route route, DeliveryCommand command) {
        if (command.src() != TASK || command.dst() != WORKER
                || !command.messageType().equals(definition.event())) return Dispatch.PASS;
        if (!route.current() || command.forward().isEmpty() || !definition.group().equals(route.verifiedGroupId())) return Dispatch.REJECTED;
        Object reference;
        try {
            reference = Jsons.parseObject(command.payload()).get("streamId");
        } catch (IllegalArgumentException invalid) {
            return Dispatch.REJECTED;
        }
        if (!(reference instanceof String streamId) || streamId.isBlank()) {
            return Dispatch.REJECTED;
        }
        var attempt = new Attempt(streamId, command.forward(), route, command.executeBeforeMillis());
        var binding = ingress.bind(streamId, route.workerId(), command.forward(), command.executeBeforeMillis(), attempt);
        if (binding == null) return Dispatch.REJECTED;
        try {
            if (attempt.start(binding, command)) return Dispatch.SENT;
        } catch (RuntimeException invalid) {
            // A malformed private input must not escape into the ordinary delivery path.
        }
        binding.failed("command-not-delivered");
        attempt.detach();
        return Dispatch.REJECTED;
    }

    @Override
    public boolean receive(Route route, DeliveryReport report) {
        Attempt attempt = consumers.get(report.forward());
        if (attempt != null && (attempt.route != route || !route.current())) return true;
        // The same data-free failure is valid with or without a local consumer.
        if (WORKER_COMMAND_FAILED.equals(report.messageType()) && report.payload().equals("null")
                && report.diagnosticCode().equals("3303") && route.acceptTerminal(report)) {
            if (attempt != null) {
                attempt.detach();
                attempt.binding.failed("upstream_failed");
            }
            return false;
        }
        // Optional SDK diagnostics never enter the application body or TASK result.
        if (report.messageType().equals(TRACE_EVENT)) return true;
        boolean streamData = report.dst() == SERVER && report.messageType().equals("platform.worker.stream.data");
        if (attempt == null) {
            // A detached consumer cannot verify any more text or success receipts.
            if (streamData) return true;
            // An unbound reply from a private source must fail closed even if its forward is
            // missing, damaged, or replaced. Group identity came from the authenticated Binding.
            if (definition.privateDelivery() && definition.group().equals(route.verifiedGroupId())) return true;
            return report.dst() == TASK && contexts.isExecutionEvent(report.forward(), definition.event());
        }
        // The ordinary Result still follows the TASK path, fenced to this execution's route.
        if (!streamData) {
            // For ordinary inputs a Result can precede local delivery of the tail. Verify at consumption.
            if (report.dst() == TASK && WORKER_COMMAND_SUCCEEDED.equals(report.messageType())
                    && attempt.acceptSuccess(report)) return false;
            attempt.binding.failed("invalid-worker-receipt");
            return true;
        }
        try {
            Map<String, Object> payload = Jsons.parseObject(report.payload());
            if (!attempt.streamId.equals(payload.get("streamId")) || !(payload.get("seq") instanceof Long seq)
                    || seq < 1 || !(payload.get("data") instanceof String data) || payload.size() != 3) {
                attempt.binding.failed("invalid-stream-frame");
            } else {
                attempt.binding.data(seq, data);
            }
        } catch (IllegalArgumentException malformed) {
            attempt.binding.failed("invalid-stream-frame");
        }
        return true;
    }

    /** Only this exact data-free terminal representation may enter ordinary TASK evidence. */
    private boolean safeReceipt(DeliveryReport report, Attempt attempt) {
        if (!report.diagnosticCode().isEmpty()) return false;
        var receipt = StreamSessions.Receipt.parse(report.payload());
        return receipt != null && attempt.streamId.equals(receipt.streamId())
                && (!definition.privateDelivery()
                    || attempt.binding.sealReceipt(receipt.lastSeq(), receipt.bytes(), receipt.sha256()));
    }

    @Override
    public void disconnected(Route route) {
        if (definition.policy() != null) synchronized (route) { grants.remove(route); }
        // Active entries are bounded by Server admission. A reconnect always gets a distinct Route.
        for (Attempt attempt : consumers.values()) {
            if (attempt.route == route) attempt.disconnected();
        }
    }

    private final class Attempt implements StreamIngress.Control {
        private final String streamId;
        private final String forward;
        private final Route route;
        private final long deadline;
        // Private input transfer and receipt verification can wait for Server ingress.
        // Keep the lifecycle serialized without pinning the calling virtual thread.
        private final ReentrantLock lifecycle = new ReentrantLock();
        private StreamIngress.Binding binding;
        private boolean closed;
        private boolean sent;

        Attempt(String streamId, String forward, Route route, long deadline) {
            this.streamId = streamId;
            this.forward = forward;
            this.route = route;
            this.deadline = deadline;
        }

        @Override public long admissionStartNanos() {
            return route.admissionStartNanos();
        }

        boolean start(StreamIngress.Binding receiver, DeliveryCommand command) {
            lifecycle.lock();
            try {
                binding = receiver;
                if (closed || System.currentTimeMillis() >= deadline || !route.current()
                        || consumers.putIfAbsent(forward, this) != null) return false;
                if (definition.privateDelivery()) return sendPrivate(receiver, command);
                sent = route.send(command);
                return sent;
            } finally {
                lifecycle.unlock();
            }
        }

        private boolean sendPrivate(StreamIngress.Binding receiver, DeliveryCommand command) {
            try (var input = receiver.takePrivateInput()) {
                if (input == null) return false;
                var guard = input.guard();
                if ((definition.policy() == null) != (guard == null)) return false;
                var grant = guard == null ? null : grants.get(route);
                if (guard != null && (grant == null || !guard.accepts(grant))) return false;
                var wireInput = new LinkedHashMap<>(input.fields());
                wireInput.put("streamId", streamId);
                // Only this ephemeral delivery contains plaintext. Release even on write failure.
                var outbound = DeliveryCommand.create(command.src(), command.dst(), definition.event(), deadline,
                        Jsons.toJson(wireInput), forward);
                synchronized (route) {
                    if (guard != null && (grant != grants.get(route) || !guard.accepts(grant))) return false;
                    sent = route.send(outbound);
                    if (sent && guard != null) guard.delivered(grant);
                }
                return sent;
            }
        }

        boolean acceptSuccess(DeliveryReport report) {
            lifecycle.lock();
            try {
                if (closed || !safeReceipt(report, this) || !route.acceptTerminal(report)) return false;
                detachLocked();
                return true;
            } finally {
                lifecycle.unlock();
            }
        }

        private void disconnected() {
            if (detachIfOpen()) binding.failed("worker-disconnected");
        }

        @Override
        public void run() {
            if (!detachIfOpen() || !sent || !route.current()) return;
            var cancel = DeliveryCommand.create(ADAPTER, WORKER, "worker.stream.cancel",
                    deadline, Jsons.toJson(Map.of("streamId", streamId)), forward);
            if (!route.send(cancel)) route.close();
        }

        @Override public void detach() { detachIfOpen(); }

        private boolean detachIfOpen() {
            lifecycle.lock();
            try {
                if (closed) return false;
                detachLocked();
                return true;
            } finally {
                lifecycle.unlock();
            }
        }

        private void detachLocked() {
            closed = true;
            consumers.remove(forward, this);
        }
    }
}
