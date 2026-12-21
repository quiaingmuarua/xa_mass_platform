package com.xa.mass.workerdelivery.adapter.netty.internal.connection;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_SUCCEEDED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_COMMAND_FAILED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_TASK_OUTCOME_OBSERVED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.ADAPTER_WORKER_PROPERTIES_OBSERVED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_PROPERTIES_REPLACED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_PROPERTIES_UPDATED;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_CLOSE_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_IDENTIFY_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.SERVER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.SYSTEM;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.WORKER;

import com.xa.mass.workerdelivery.adapter.application.AdapterServiceability;
import com.xa.mass.workerdelivery.adapter.application.WorkerConnectionState;
import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapterErrorCode;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.adapter.application.WorkerRouteVerifier;
import com.xa.mass.workerdelivery.adapter.application.WorkerRouteVerifier.Decision;
import com.xa.mass.workerdelivery.adapter.netty.internal.network.AdapterConnectionCloseReason;
import com.xa.mass.workerdelivery.adapter.netty.internal.network.NettyWorkerServer;
import com.xa.mass.workerdelivery.adapter.netty.internal.network.TextWriteAttempt;
import com.xa.mass.workerdelivery.adapter.netty.internal.process.DeliveryReportDispatcher;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerConnectionClose;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Shared Netty connection mechanism for one Adapter instance.
 *
 * <p>It owns identity interpretation, route verification, Command routing,
 * and Result ingress. Physical framing, writes, and closes always return to
 * the selected {@link NettyWorkerServer} owner.
 */
public final class WorkerConnectionMechanism {

    private static final String WORKER_PROPERTIES_SNAPSHOT_EVENT =
            "platform.worker.properties.snapshot";
    private static final int MAX_PROPERTIES_REPORT_BYTES = 1_000_000;
    // Cache eviction or connection replacement must also invalidate reverse lookup evidence.
    private static final AttributeKey<java.lang.ref.WeakReference<WorkerPropertiesCache.CachedProperties>> BASELINE =
            AttributeKey.valueOf(WorkerConnectionMechanism.class, "propertiesBaseline");
    private static final AttributeKey<String> VERIFIED_GROUP =
            AttributeKey.valueOf(WorkerConnectionMechanism.class, "verifiedGroup");
    private static final AttributeKey<VerifiedRouteExtension.Route> EXTENSION_ROUTE =
            AttributeKey.valueOf(WorkerConnectionMechanism.class, "extensionRoute");

    private static final System.Logger LOGGER = System.getLogger(
            WorkerConnectionMechanism.class.getName()
    );

    private final WorkerRouteRegistry routes;
    private final WorkerPropertiesCache propertiesCache;
    private final NettyWorkerServer networkServer;
    private final WorkerRouteVerifier routeVerifier;
    private final WorkerDeliveryCodec codec;
    private final DeliveryReportDispatcher reportDispatcher;
    private final String adapterId;
    private final Duration sendTimeLimit;
    private final VerifiedRouteExtension extension;

    public WorkerConnectionMechanism(
            WorkerRouteRegistry routes,
            NettyWorkerServer networkServer,
            WorkerRouteVerifier routeVerifier,
            WorkerDeliveryCodec codec,
            DeliveryReportDispatcher reportDispatcher,
            String adapterId,
            Duration sendTimeLimit,
            long maximumEncodedPropertiesBytes
    ) {
        this(routes, networkServer, routeVerifier, codec, reportDispatcher, adapterId,
                sendTimeLimit, maximumEncodedPropertiesBytes, null);
    }

    public WorkerConnectionMechanism(
            WorkerRouteRegistry routes, NettyWorkerServer networkServer, WorkerRouteVerifier routeVerifier,
            WorkerDeliveryCodec codec, DeliveryReportDispatcher reportDispatcher, String adapterId,
            Duration sendTimeLimit, long maximumEncodedPropertiesBytes, VerifiedRouteExtension routeExtension
    ) {
        extension = routeExtension;
        this.routes = Objects.requireNonNull(routes, "routes");
        propertiesCache = new WorkerPropertiesCache(
                maximumEncodedPropertiesBytes
        );
        this.networkServer = Objects.requireNonNull(
                networkServer,
                "networkServer"
        );
        this.routeVerifier = Objects.requireNonNull(
                routeVerifier,
                "routeVerifier"
        );
        this.codec = Objects.requireNonNull(codec, "codec");
        this.reportDispatcher = Objects.requireNonNull(
                reportDispatcher,
                "reportDispatcher"
        );
        if (adapterId == null || adapterId.isBlank()) {
            throw new IllegalArgumentException("adapterId must be non-blank");
        }
        this.adapterId = adapterId;
        this.sendTimeLimit = Objects.requireNonNull(
                sendTimeLimit,
                "sendTimeLimit"
        );
    }

    void receive(
            ChannelHandlerContext context,
            String encodedReport
    ) {
        String workerId = routes.claimedWorkerId(context.channel());
        if (workerId == null) {
            receiveIdentity(context, encodedReport);
        } else if (routes.wasVerified(context.channel())
                && routes.hasVerificationEvidence(workerId)) {
            receiveBoundReport(context, workerId, encodedReport);
        } else {
            // First-verification input is deliberately not buffered.
        }
    }

    void channelInactive(Channel channel) {
        String workerId = routes.claimedWorkerId(channel);
        String disconnectedWorkerId = routes.onChannelClosed(channel);
        invalidatePropertiesIfRouteForgotten(workerId);
        reportDisconnected(disconnectedWorkerId);
        if (extension != null) {
            var route = channel.attr(EXTENSION_ROUTE).getAndSet(null);
            if (route != null) extension.disconnected(route);
        }
    }

    void channelFailed(Channel channel, Throwable failure) {
        Objects.requireNonNull(failure, "failure");
        String workerId = routes.claimedWorkerId(channel);
        String disconnectedWorkerId = routes.onChannelClosed(channel);
        invalidatePropertiesIfRouteForgotten(workerId);
        reportDisconnected(disconnectedWorkerId);
        networkServer.closeConnection(
                channel,
                AdapterConnectionCloseReason.TRANSPORT_ERROR
        );
    }

    public DeliveryAttempt deliver(
            String workerId,
            DeliveryCommand command
    ) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must be non-blank");
        }
        Objects.requireNonNull(command, "command");
        Channel channel = routes.activeChannel(workerId);
        if (channel == null) {
            return DeliveryAttempt.RETRY_LATER;
        }

        String encodedCommand;
        try {
            if (extension != null && command.src() == TASK && command.dst() == WORKER) {
                switch (extension.deliver(extensionRoute(workerId, channel), command)) {
                    case SENT -> { return DeliveryAttempt.STARTED; }
                    case REJECTED -> { return DeliveryAttempt.UNKNOWN; }
                    case PASS -> { }
                }
            }
            encodedCommand = codec.encodeDeliveryCommand(command);
        } catch (RuntimeException error) {
            closeCurrent(
                    workerId,
                    channel,
                    AdapterConnectionCloseReason.TRANSPORT_ERROR
            );
            return DeliveryAttempt.UNKNOWN;
        }

        TextWriteAttempt attempt = networkServer.writeText(
                channel,
                encodedCommand
        );
        return switch (attempt) {
            case STARTED -> DeliveryAttempt.STARTED;
            case RETRY_LATER -> DeliveryAttempt.RETRY_LATER;
            case UNKNOWN -> {
                closeCurrent(
                        workerId,
                        channel,
                        AdapterConnectionCloseReason.TRANSPORT_ERROR
                );
                yield DeliveryAttempt.UNKNOWN;
            }
        };
    }

    public Map<String, WorkerConnectionState> connectionStates(
            List<String> workerIds
    ) {
        return routes.connectionStates(workerIds);
    }

    /** Only a fresh full baseline of this exact verified connection can identify a match. */
    public Map<String, Object> queryProperties(String group, Map<String, String> equals) {
        var ids = new ArrayList<String>();
        var unknown = new java.util.concurrent.atomic.AtomicInteger();
        routes.visitConnected((id, channel) -> {
            if (!group.equals(channel.attr(VERIFIED_GROUP).get())) return;
            var baseline = channel.attr(BASELINE).get();
            var current = propertiesCache.current(id);
            if (baseline == null || current == null || baseline.get() != current
                    || !channel.isActive() || !routes.isCurrentConnected(id, channel)) {
                unknown.incrementAndGet();
                return;
            }
            if (current.properties().entrySet().containsAll(equals.entrySet())) {
                if (ids.size() >= 15_000 || id.length() > 48) throw new IllegalStateException("Adapter result limit");
                ids.add(id);
            }
        });
        return Map.of("workerIds", ids, "unknown", unknown.get());
    }

    public Map<String, WorkerPropertiesObservation> workerProperties(
            List<String> workerIds
    ) {
        List<String> requiredWorkerIds = List.copyOf(
                Objects.requireNonNull(workerIds, "workerIds")
        );
        Map<String, WorkerPropertiesObservation> observations =
                new LinkedHashMap<>();
        for (String workerId : requiredWorkerIds) {
            if (!routes.hasVerificationEvidence(workerId)) {
                propertiesCache.invalidate(workerId);
                observations.put(
                        workerId,
                        WorkerPropertiesObservation.unknown()
                );
            } else {
                observations.put(
                        workerId,
                        propertiesCache.observation(workerId)
                );
            }
        }
        return Collections.unmodifiableMap(observations);
    }

    public Map<String, CloseCurrentOutcome> closeCurrentConnections(
            List<String> workerIds
    ) {
        Map<String, Channel> detached = routes.detachActiveChannels(workerIds);
        List<String> requiredWorkerIds = List.copyOf(workerIds);
        Map<String, CloseCurrentOutcome> outcomes = new LinkedHashMap<>();
        for (String workerId : requiredWorkerIds) {
            Channel channel = detached.get(workerId);
            if (channel == null) {
                outcomes.put(workerId, CloseCurrentOutcome.NOT_CONNECTED);
                continue;
            }
            invalidatePropertiesIfRouteForgotten(workerId);
            reportConnectionChanged(workerId, WorkerConnectionState.DISCONNECTED);
            boolean active = channel.isActive();
            networkServer.closeConnection(
                    channel,
                    AdapterConnectionCloseReason.MANAGEMENT_REQUEST
            );
            outcomes.put(
                    workerId,
                    active
                            ? CloseCurrentOutcome.CLOSE_STARTED
                            : CloseCurrentOutcome.NOT_CONNECTED
            );
        }
        return Collections.unmodifiableMap(outcomes);
    }

    public void clear() {
        routes.clear();
        propertiesCache.clear();
    }

    /** Clears every local admission state before performing physical I/O. */
    public void revokeWorkerConnection(String workerId, long cooldownUntilMillis) {
        String payload = WorkerConnectionClose.cooldown(cooldownUntilMillis).encode();
        WorkerRouteRegistry.Revocation revoked = routes.revoke(workerId);
        propertiesCache.invalidate(workerId);
        if (revoked.activeChannel() != null) {
            reportConnectionChanged(workerId, WorkerConnectionState.DISCONNECTED);
        }
        RuntimeException failure = null;
        for (Channel channel : new Channel[] {revoked.activeChannel(), revoked.pendingChannel()}) {
            if (channel == null) {
                continue;
            }
            try {
                writeTerminalClose(channel, payload);
            } catch (RuntimeException error) {
                if (failure == null) {
                    failure = error;
                } else {
                    failure.addSuppressed(error);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void receiveIdentity(
            ChannelHandlerContext context,
            String encodedReport
    ) {
        DeliveryReport report = decode(encodedReport);
        if (report == null) {
            close(
                    context.channel(),
                    AdapterConnectionCloseReason.INVALID_REPORT
            );
            return;
        }
        if (report.dst() == ADAPTER
                && isPropertiesEvent(report.messageType())) {
            // Observation cannot establish identity or force a connection close.
            return;
        }
        if (report.dst() != ADAPTER
                || !WORKER_CONNECTION_IDENTIFY_EVENT_CODE.equals(
                report.messageType()
        )) {
            close(
                    context.channel(),
                    AdapterConnectionCloseReason.IDENTITY_REQUIRED
            );
            return;
        }
        if (!isValidIdentity(report)) {
            close(
                    context.channel(),
                    AdapterConnectionCloseReason.VERIFICATION_FAILED
            );
            return;
        }

        Channel channel = context.channel();
        String workerId = report.sourceId();
        WorkerRouteRegistry.IdentityAdmission admission =
                routes.admitIdentity(workerId, channel);
        switch (admission.kind()) {
            case VERIFICATION_BUSY -> close(
                    channel,
                    AdapterConnectionCloseReason.VERIFICATION_IN_PROGRESS
            );
            case VERIFICATION_CLAIMED -> {
                invalidatePropertiesIfRouteForgotten(workerId);
                verifyRoute(context, workerId);
            }
        }
    }

    private void verifyRoute(
            ChannelHandlerContext context,
            String workerId
    ) {
        try {
            String providerUser = context.channel().attr(NettyWorkerServer.PROVIDER_USER).get();
            routeVerifier.verify(adapterId, workerId, providerUser)
                    .whenComplete((decision, failure) ->
                            context.executor().execute(() ->
                                    finishVerification(
                                            context,
                                            workerId,
                                            decision,
                                            failure
                                    )
                            )
                    );
        } catch (RuntimeException error) {
            finishVerification(context, workerId, null, error);
        }
    }

    private void finishVerification(
            ChannelHandlerContext context,
            String workerId,
            Decision decision,
            Throwable failure
    ) {
        Channel channel = context.channel();
        if (failure != null || decision == null) {
            if (!routes.cancelVerification(workerId, channel)) {
                return;
            }
            networkServer.closeConnection(
                    channel,
                    AdapterConnectionCloseReason.VERIFICATION_FAILED
            );
            return;
        }
        if (decision.status() != WorkerRouteVerifier.Status.VERIFIED) {
            if (routes.cancelVerification(workerId, channel)) {
                writeTerminalClose(channel,
                        decision.status() == WorkerRouteVerifier.Status.COOLDOWN
                                ? WorkerConnectionClose.cooldown(decision.cooldownUntilMillis()).encode()
                                : "null");
            }
            return;
        }

        if (!channel.isActive()) {
            routes.cancelVerification(workerId, channel);
            return;
        }

        channel.attr(VERIFIED_GROUP).set(decision.verifiedGroupId());
        WorkerRouteRegistry.Activation activation = routes.completeVerification(workerId, channel);
        if (activation == null) {
            routes.onChannelClosed(channel);
            networkServer.closeConnection(
                    channel,
                    AdapterConnectionCloseReason.VERIFICATION_FAILED
            );
            return;
        }
        if (activation.becameAvailable()) {
            reportConnectionChanged(workerId, WorkerConnectionState.CONNECTED);
        }
        closeReplaced(activation.replacedChannel());
        requestPropertiesSnapshot(workerId, channel);
    }

    private void receiveBoundReport(
            ChannelHandlerContext context,
            String workerId,
            String encodedReport
    ) {
        DeliveryReport report = decode(encodedReport);
        if (report == null) {
            logDrop("dropMalformedWorkerResult", null);
            return;
        }
        if (report.src() != WORKER
                || !workerId.equals(report.sourceId())) {
            logDrop("dropWorkerSourceMismatch", report);
            return;
        }
        if (report.dst() == ADAPTER) {
            if (isPropertiesEvent(report.messageType())) {
                observeProperties(context.channel(), report);
            } else if (WORKER_CONNECTION_IDENTIFY_EVENT_CODE.equals(
                    report.messageType()
            )) {
                logDrop("dropRepeatedIdentity", report);
            } else {
                logDrop("dropUnknownWorkerEvent", report);
            }
            return;
        }
        if (report.dst() != TASK && report.dst() != SERVER && report.dst() != SYSTEM) {
            logDrop("dropUnsupportedDestination", report);
            return;
        }
        if (extension != null && (report.dst() == TASK || report.dst() == SERVER)
                && extension.receive(extensionRoute(workerId, context.channel()), report)) {
            return;
        }

        if ((report.dst() == TASK || report.dst() == SERVER)
                && !WORKER_COMMAND_SUCCEEDED.equals(report.messageType())
                && !WORKER_COMMAND_FAILED.equals(report.messageType())
                && !(report.dst() == TASK && WORKER_TASK_OUTCOME_OBSERVED.equals(report.messageType()))) {
            logDrop("dropWorkerCommandResult", report);
            return;
        }
        if (WORKER_TASK_OUTCOME_OBSERVED.equals(report.messageType())
                && !routes.isCurrentConnected(workerId, context.channel())) {
            logDrop("dropOutcomeFromPreviousChannel", report);
            return;
        }
        boolean taskReport = report.dst() == TASK;
        switch (reportDispatcher.tryDispatch(report)) {
            case ACCEPTED -> {
            }
            case FULL -> {
                if (taskReport) {
                    closeCurrent(
                            workerId,
                            context.channel(),
                            AdapterConnectionCloseReason.RESULT_BUFFER_FULL
                    );
                }
            }
            case CLOSED -> {
                if (taskReport) {
                    closeCurrent(
                            workerId,
                            context.channel(),
                            AdapterConnectionCloseReason.ADAPTER_STOPPING
                    );
                }
            }
        }
    }

    private static boolean isPropertiesEvent(String eventName) {
        return WORKER_PROPERTIES_UPDATED.equals(eventName)
                || WORKER_PROPERTIES_REPLACED.equals(eventName);
    }

    private VerifiedRouteExtension.Route extensionRoute(String workerId, Channel channel) {
        var attribute = channel.attr(EXTENSION_ROUTE);
        var existing = attribute.get();
        if (existing != null) return existing;
        var route = new VerifiedRouteExtension.Route() {
            @Override public String workerId() { return workerId; }
            @Override public String verifiedGroupId() { return channel.attr(VERIFIED_GROUP).get(); }
            @Override public boolean current() {
                return channel.isActive() && routes.isCurrentConnected(workerId, channel);
            }
            @Override protected boolean write(DeliveryCommand command) {
                return current() && networkServer.writeText(channel, codec.encodeDeliveryCommand(command))
                        == TextWriteAttempt.STARTED;
            }
            @Override public void close() {
                networkServer.closeConnection(channel, AdapterConnectionCloseReason.TRANSPORT_ERROR);
            }
        };
        var prior = attribute.setIfAbsent(route);
        return prior == null ? route : prior;
    }

    private void observeProperties(Channel channel, DeliveryReport report) {
        String workerId = report.sourceId();
        if (!report.forward().isEmpty()
                || !routes.isCurrentConnected(workerId, channel)) {
            return;
        }
        try {
            Map<String, String> properties = WorkerDeliveryCodec.copyWorkerProperties(
                    Jsons.parseObject(report.payload())
            );
            WorkerPropertiesCache.ObservationWrite write =
                    WORKER_PROPERTIES_REPLACED.equals(report.messageType())
                            ? propertiesCache.observe(workerId, properties)
                            : propertiesCache.patch(workerId, properties);
            if (write == null) {
                return;
            }
            if (!routes.isCurrentConnected(workerId, channel)) {
                propertiesCache.rollback(write);
                return;
            }
            var previous = channel.attr(BASELINE).get();
            if (WORKER_PROPERTIES_REPLACED.equals(report.messageType())
                    || previous != null && previous.get() == write.previous()) {
                channel.attr(BASELINE).set(new java.lang.ref.WeakReference<>(write.written()));
            }
            var observed = write.written().properties();
            if (extension != null) observed = extension.observe(extensionRoute(workerId, channel), false,
                    channel.attr(NettyWorkerServer.PROVIDER_USER).get(),
                    WORKER_PROPERTIES_REPLACED.equals(report.messageType()), observed);
            reportPropertiesObserved(workerId, observed);
        } catch (RuntimeException ignored) {
            // Invalid or baseline-less observations are local best-effort drops.
        }
    }

    private void reportPropertiesObserved(String workerId, Map<String, String> properties) {
        try {
            DeliveryReport observation = DeliveryReport.create(
                    ADAPTER, adapterId, SYSTEM, ADAPTER_WORKER_PROPERTIES_OBSERVED, "",
                    Jsons.toJson(Map.of("workerId", workerId, "properties", properties)), ""
            );
            if (codec.encodeDeliveryReport(observation).getBytes(StandardCharsets.UTF_8).length
                    > MAX_PROPERTIES_REPORT_BYTES) {
                return;
            }
            reportDispatcher.tryDispatch(observation);
        } catch (RuntimeException ignored) {
            // Publication is one-shot best-effort; the installed local observation survives.
        }
    }

    private void requestPropertiesSnapshot(String workerId, Channel channel) {
        if (!routes.isCurrentConnected(workerId, channel)) {
            return;
        }
        try {
            DeliveryCommand command = DeliveryCommand.create(
                    ADAPTER, WORKER, WORKER_PROPERTIES_SNAPSHOT_EVENT,
                    Math.addExact(System.currentTimeMillis(), sendTimeLimit.toMillis()),
                    "null", ""
            );
            // This one-shot baseline request never enters the Command retry Queue.
            networkServer.writeText(channel, codec.encodeDeliveryCommand(command));
        } catch (RuntimeException ignored) {
            // A later explicit full report or connection may calibrate the baseline.
        }
    }

    private DeliveryReport decode(String encodedReport) {
        try {
            return codec.decodeDeliveryReport(encodedReport);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private void writeTerminalClose(Channel channel, String payload) {
        try {
            DeliveryCommand command = DeliveryCommand.create(
                    ADAPTER,
                    WORKER,
                    WORKER_CONNECTION_CLOSE_EVENT_CODE,
                    Math.addExact(
                            System.currentTimeMillis(),
                            sendTimeLimit.toMillis()
                    ),
                    payload,
                    ""
            );
            networkServer.writeTextAndClose(
                    channel,
                    codec.encodeDeliveryCommand(command),
                    AdapterConnectionCloseReason.VERIFICATION_FAILED
            );
        } catch (RuntimeException error) {
            networkServer.closeConnection(
                    channel,
                    AdapterConnectionCloseReason.VERIFICATION_FAILED
            );
        }
    }

    private void closeCurrent(
            String workerId,
            Channel channel,
            AdapterConnectionCloseReason reason
    ) {
        boolean disconnected = routes.deactivate(workerId, channel);
        invalidatePropertiesIfRouteForgotten(workerId);
        if (disconnected) {
            reportConnectionChanged(workerId, WorkerConnectionState.DISCONNECTED);
        }
        networkServer.closeConnection(channel, reason);
    }

    private void close(
            Channel channel,
            AdapterConnectionCloseReason reason
    ) {
        String workerId = routes.claimedWorkerId(channel);
        String disconnectedWorkerId = routes.onChannelClosed(channel);
        invalidatePropertiesIfRouteForgotten(workerId);
        reportDisconnected(disconnectedWorkerId);
        networkServer.closeConnection(channel, reason);
    }

    private void reportDisconnected(String workerId) {
        if (workerId != null) {
            reportConnectionChanged(workerId, WorkerConnectionState.DISCONNECTED);
        }
    }

    private void reportConnectionChanged(String workerId, WorkerConnectionState state) {
        try {
            reportDispatcher.tryDispatch(AdapterServiceability.connectionChanged(
                    adapterId, workerId, state, System.currentTimeMillis()));
        } catch (RuntimeException error) {
            LOGGER.log(
                    System.Logger.Level.WARNING,
                    "errorCode={0} operation={1} adapterId={2} "
                            + "workerId={3} state={4} message={5}",
                    WorkerDeliveryAdapterErrorCode
                            .WORKER_MESSAGE_INVALID.code(),
                    "workerConnection.reportRouteEvidence",
                    adapterId,
                    workerId,
                    state,
                    error.getMessage()
            );
        }
    }

    private void invalidatePropertiesIfRouteForgotten(String workerId) {
        if (workerId != null && !routes.hasVerificationEvidence(workerId)) {
            propertiesCache.invalidate(workerId);
        }
    }

    private void closeReplaced(Channel replacedChannel) {
        if (replacedChannel != null) {
            networkServer.closeConnection(
                    replacedChannel,
                    AdapterConnectionCloseReason.REPLACED
            );
        }
    }

    private void logDrop(String action, DeliveryReport report) {
        LOGGER.log(
                System.Logger.Level.WARNING,
                "errorCode={0} operation={1} phase=BOUND messageType={2}",
                WorkerDeliveryAdapterErrorCode.WORKER_MESSAGE_INVALID.code(),
                "netty." + action,
                report == null ? "<malformed>" : report.messageType()
        );
    }

    private static boolean isValidIdentity(DeliveryReport report) {
        return report.src() == WORKER
                && report.dst() == ADAPTER
                && WORKER_CONNECTION_IDENTIFY_EVENT_CODE.equals(
                report.messageType()
        )
                && "null".equals(report.payload())
                && report.forward().isEmpty();
    }

    public enum DeliveryAttempt {
        STARTED,
        RETRY_LATER,
        UNKNOWN
    }

    public enum CloseCurrentOutcome {
        CLOSE_STARTED("close-started"),
        NOT_CONNECTED("not-connected");

        private final String wireValue;

        CloseCurrentOutcome(String wireValue) {
            this.wireValue = wireValue;
        }

        public String wireValue() {
            return wireValue;
        }
    }
}
