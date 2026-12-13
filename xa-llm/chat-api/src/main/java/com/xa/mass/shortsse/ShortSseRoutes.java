package com.xa.mass.shortsse;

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
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Short-lived execution routes for the optional in-process Scenario receiver. */
final class ShortSseRoutes implements VerifiedRouteExtension {
    private static final String TRACE_EVENT = "platform.worker.stream.trace";
    private static final Set<String> PROVIDERS = Set.of("preview-fixture", "preview-local", "provider-a", "provider-b");
    private static final Set<String> UPSTREAM_CAUSES = Set.of("connect_failed", "http_status", "invalid_sse",
            "upstream_eof", "upstream_timeout", "upstream_io", "worker_cancelled", "execution_deadline", "worker_delivery", "worker_execution");
    private final ExecutionStreamIngress ingress;
    private final String event;
    private final ResultContextCodec contexts = new ResultContextCodec();
    // Only live consumers. The physical Route independently owns terminal correlation.
    private final Map<String, Attempt> consumers = new ConcurrentHashMap<>();

    ShortSseRoutes(ExecutionStreamIngress ingress) {
        this(ingress, ShortSseService.EVENT);
    }

    ShortSseRoutes(ExecutionStreamIngress ingress, String event) {
        this.ingress = ingress;
        this.event = event;
    }

    @Override
    public Dispatch deliver(Route route, DeliveryCommand command) {
        if (command.src() != TASK || command.dst() != WORKER
                || !command.messageType().equals(event)) return Dispatch.PASS;
        if (command.forward().isEmpty() || (event.equals(ChatChannel.EVENT)
                && !ChatChannel.GROUP.equals(route.verifiedGroupId()))) return Dispatch.REJECTED;
        Object reference = Jsons.parseObject(command.payload()).get("streamId");
        if (!(reference instanceof String streamId) || streamId.isBlank()) {
            return Dispatch.REJECTED;
        }
        var attempt = new Attempt(streamId, command.forward(), route, command.executeBeforeMillis());
        var binding = ingress.bind(streamId, route.workerId(), command.forward(), command.executeBeforeMillis(), attempt);
        if (binding == null) return Dispatch.REJECTED;
        if (attempt.start(binding, command)) return Dispatch.SENT;
        binding.failed("command-not-delivered");
        attempt.detach();
        return Dispatch.REJECTED;
    }

    @Override
    public boolean receive(Route route, DeliveryReport report) {
        Attempt attempt = consumers.get(report.forward());
        if (attempt != null && (attempt.route != route || !route.current())) return true;
        // The same data-free failure is valid with or without an HTTP reader.
        if (WORKER_COMMAND_FAILED.equals(report.messageType()) && report.payload().equals("null")
                && report.diagnosticCode().equals("3303") && route.acceptTerminal(report)) {
            if (attempt != null) {
                attempt.detach();
                attempt.binding.failed("upstream_failed");
            }
            return false;
        }
        if (report.messageType().equals(TRACE_EVENT)) {
            if (!event.equals(ChatChannel.EVENT)) return false;
            if (report.dst() == SERVER && attempt != null
                    && route.workerId().equals(report.sourceId())) {
                observeUpstream(report, attempt);
            }
            return true;
        }
        boolean streamData = report.dst() == SERVER && report.messageType().equals("platform.worker.stream.data");
        if (attempt == null) {
            // A detached consumer cannot verify any more text or success receipts.
            if (streamData) return true;
            // An unbound reply from a dedicated Chat Host must fail closed even if its forward is
            // missing, damaged, or replaced. Group identity came from the authenticated Binding.
            if (event.equals(ChatChannel.EVENT) && ChatChannel.GROUP.equals(route.verifiedGroupId())) return true;
            return report.dst() == TASK && contexts.isExecutionEvent(report.forward(), event);
        }
        // The ordinary Result still follows the TASK path, fenced to this execution's connection.
        if (!streamData) {
            // The raw Short SSE proof verifies its receipt in the result reader.
            if (report.dst() == TASK && WORKER_COMMAND_SUCCEEDED.equals(report.messageType())
                    && (!event.equals(ChatChannel.EVENT) || safeReceipt(report, attempt))
                    && route.acceptTerminal(report)) {
                attempt.detach();
                return false;
            }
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

    private static void observeUpstream(DeliveryReport report, Attempt attempt) {
        if (!report.diagnosticCode().isEmpty() || report.payload().length() > 512) return;
        try {
            var payload = Jsons.parseObject(report.payload());
            if (!attempt.streamId.equals(payload.get("streamId")) || !(payload.get("stage") instanceof String stage)
                    || !report.payload().equals(Jsons.toJson(payload))) return;
            String provider = null;
            if (payload.containsKey("provider")) {
                if (!(payload.get("provider") instanceof String alias) || !PROVIDERS.contains(alias)) return;
                provider = alias;
            }
            int baseFields = provider == null ? 2 : 3;
            switch (stage) {
                case "upstream_started" -> {
                    if (payload.size() == baseFields) attempt.binding.workerTrace(stage, provider, null, null);
                }
                case "upstream_response" -> {
                    if (payload.size() == baseFields + 1 && payload.get("status") instanceof Long status
                            && status >= 100 && status <= 599) {
                        attempt.binding.workerTrace(stage, provider, status.intValue(), null);
                    }
                }
                case "worker_failure" -> {
                    if (payload.size() == baseFields + 1 && payload.get("cause") instanceof String cause
                            && UPSTREAM_CAUSES.contains(cause)) {
                        attempt.binding.workerTrace(stage, provider, null, cause);
                    }
                }
                default -> { }
            }
        } catch (IllegalArgumentException malformed) {
            // Diagnostics do not change the valid data and terminal paths.
        }
    }

    /** Only this exact data-free terminal representation may enter ordinary TASK evidence. */
    private static boolean safeReceipt(DeliveryReport report, Attempt attempt) {
        if (!report.diagnosticCode().isEmpty() || report.payload().length() > 512) return false;
        try {
            var receipt = Jsons.parseObject(report.payload());
            return receipt.keySet().equals(Set.of("streamId", "lastSeq", "bytes", "sha256"))
                    && attempt.streamId.equals(receipt.get("streamId"))
                    && receipt.get("lastSeq") instanceof Long seq && seq >= 0
                    && receipt.get("bytes") instanceof Long bytes && bytes >= 0
                    && receipt.get("sha256") instanceof String digest && digest.matches("[0-9a-f]{64}")
                    // Reject duplicate/overwritten fields, escapes, and trailing content in the raw evidence.
                    && report.payload().equals(Jsons.toJson(receipt))
                    && attempt.binding.sealReceipt(seq, bytes, digest);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    @Override
    public void disconnected(Route route) {
        // Active entries are bounded by Server admission. A reconnect always gets a distinct Route.
        for (Attempt attempt : consumers.values()) {
            if (attempt.route == route) attempt.disconnected();
        }
    }

    private final class Attempt implements ExecutionStreamIngress.Control {
        private final String streamId;
        private final String forward;
        private final Route route;
        private final long deadline;
        private ExecutionStreamIngress.Binding binding;
        private boolean closed;
        private boolean sent;

        Attempt(String streamId, String forward, Route route, long deadline) {
            this.streamId = streamId;
            this.forward = forward;
            this.route = route;
            this.deadline = deadline;
        }

        synchronized boolean start(ExecutionStreamIngress.Binding receiver, DeliveryCommand command) {
            binding = receiver;
            if (closed || System.currentTimeMillis() >= deadline || !route.current()
                    || consumers.putIfAbsent(forward, this) != null) return false;
            if (event.equals(ChatChannel.EVENT)) {
                var privateInput = receiver.takePrivateInput();
                if (privateInput == null) return false;
                var wireInput = new LinkedHashMap<>(privateInput);
                wireInput.put("streamId", streamId);
                // Only this ephemeral WS copy contains plaintext. The mailbox Command is immutable.
                command = DeliveryCommand.create(command.src(), command.dst(), event, deadline,
                        Jsons.toJson(wireInput), forward);
            }
            sent = route.send(command);
            return sent;
        }

        private void disconnected() {
            synchronized (this) {
                if (closed) return;
                detach();
            }
            binding.failed("worker-disconnected");
        }

        @Override
        public synchronized void run() {
            if (closed) return;
            detach();
            if (!sent || !route.current()) return;
            var cancel = DeliveryCommand.create(ADAPTER, WORKER, "worker.stream.cancel",
                    deadline, Jsons.toJson(Map.of("streamId", streamId)), forward);
            if (!route.send(cancel)) route.close();
        }

        @Override
        public synchronized void detach() {
            closed = true;
            consumers.remove(forward, this);
        }
    }
}
