package com.xa.mass.workerdelivery.adapter.netty.internal.connection;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_CLOSE_EVENT_CODE;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_IDENTIFY_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.KERNEL;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.SERVER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.SYSTEM;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.WORKER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.github.benmanes.caffeine.cache.Ticker;
import com.xa.mass.workerdelivery.adapter.application.WorkerConnectionState;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.adapter.application.WorkerRouteVerifier;
import com.xa.mass.workerdelivery.adapter.application.WorkerRouteVerifier.Decision;
import com.xa.mass.workerdelivery.adapter.support.ScriptedHttpServer;
import com.xa.mass.workerdelivery.adapter.support.ScriptedHttpServer.Response;
import com.xa.mass.workerdelivery.adapter.netty.internal.network.AdapterConnectionCloseReason;
import com.xa.mass.workerdelivery.adapter.netty.internal.network.NettyWorkerServer;
import com.xa.mass.workerdelivery.adapter.netty.internal.network.TextWriteAttempt;
import com.xa.mass.workerdelivery.adapter.netty.internal.connection.WorkerConnectionMechanism.DeliveryAttempt;
import com.xa.mass.workerdelivery.adapter.netty.internal.connection.WorkerConnectionMechanism.CloseCurrentOutcome;
import com.xa.mass.workerdelivery.adapter.netty.internal.process.DeliveryReportDispatcher;
import com.xa.mass.workerdelivery.adapter.netty.internal.remote.WorkerDeliveryRemoteApi;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class WorkerConnectionMechanismTest {

    private final List<ScriptedHttpServer> httpServers = new ArrayList<>();

    @AfterEach
    void closeHttpServers() {
        httpServers.forEach(ScriptedHttpServer::close);
    }

    @Test
    void successfulVerificationMakesClaimedRouteDeliverable() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            assertThat(fixture.routes.claimedWorkerId(channel))
                    .isEqualTo("worker-1");
            assertThat(fixture.routes.hasVerificationEvidence("worker-1"))
                    .isFalse();

            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);

            assertThat(fixture.routes.hasVerificationEvidence("worker-1"))
                    .isTrue();
            assertThat(fixture.routes.activeChannel("worker-1"))
                    .isSameAs(channel);

            fixture.flushReports();
            assertThat(fixture.evidenceReports).hasSize(1);
            fixture.assertConnectionEvidence(
                    fixture.evidenceReports.get(0),
                    "worker-1",
                    "CONNECTED"
            );
        } finally {
            channel.finishAndReleaseAll();
        }
        assertThat(fixture.routes.activeChannel("worker-1")).isNull();
    }

    @Test
    void requestsExactlyOneBaselineOnlyAfterEachVerifiedActivation() {
        Fixture fixture = new Fixture();
        EmbeddedChannel first = fixture.channel();
        EmbeddedChannel replacement = fixture.channel();
        try {
            first.writeInbound(fixture.identity("worker-1"));
            assertThat(fixture.network.writtenMessages).isEmpty();
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, first);
            assertThat(fixture.network.writtenMessages).hasSize(1);
            DeliveryCommand request = fixture.codec.decodeDeliveryCommand(fixture.network.writtenMessages.get(0));
            assertThat(request.src()).isEqualTo(ADAPTER);
            assertThat(request.dst()).isEqualTo(WORKER);
            assertThat(request.messageType()).isEqualTo("platform.worker.properties.snapshot");
            assertThat(request.payload()).isEqualTo("null");
            assertThat(request.forward()).isEmpty();
            first.writeInbound(fixture.identity("worker-1"));
            assertThat(fixture.network.writtenMessages).hasSize(1);
            fixture.network.nextWriteAttempt = TextWriteAttempt.UNKNOWN;
            replacement.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, replacement);
            assertThat(fixture.network.writeCalls).isEqualTo(2);
            assertThat(fixture.routeVerifier.verificationCalls).isEqualTo(2);
            assertThat(replacement.isActive()).isTrue();
            assertThat(fixture.routes.activeChannel("worker-1")).isSameAs(replacement);
            replacement.runPendingTasks();
            assertThat(fixture.network.writeCalls).isEqualTo(2); // No compensation/retry.
        } finally {
            first.finishAndReleaseAll();
            replacement.finishAndReleaseAll();
        }
    }

    @Test
    void lateVerificationCannotRequestBaselineOnClosedChannel() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        channel.writeInbound(fixture.identity("worker-1"));
        channel.close();
        fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
        channel.runPendingTasks();
        assertThat(fixture.network.writtenMessages).isEmpty();
        assertThat(fixture.routes.activeChannel("worker-1")).isNull();
        channel.finishAndReleaseAll();
    }

    @Test
    void installsAndPublishesCompletePropertiesOnlyAfterVerifiedBaseline() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            String patch = fixture.propertiesUpdate("worker-1", "200",
                    "{\"network.type\":\"cellular\",\"empty\":\"\"}");
            channel.writeInbound(patch); // Before identity: no close or verification.
            channel.writeInbound(fixture.propertiesFull("worker-1", "200", "{}"));
            assertThat(channel.isActive()).isTrue();
            assertThat(fixture.routeVerifier.verificationCalls).isZero();
            channel.writeInbound(fixture.identity("worker-1"));
            channel.writeInbound(patch); // Pending verification: not buffered.
            channel.writeInbound(fixture.propertiesFull("worker-1", "200", "{}"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            channel.writeInbound(patch); // Verified but no complete baseline.
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1"))
                    .get("worker-1").properties()).isNull();
            assertThat(fixture.reportQueues.get(SYSTEM)).isEmpty();
            String baseline = fixture.propertiesFull("worker-1", "200",
                    "{\"battery\":\"87\",\"old\":\"true\",\"network.type\":\"wifi\"}");
            channel.writeInbound(baseline);
            channel.writeInbound(patch);
            var published = List.copyOf(fixture.reportQueues.get(SYSTEM));
            assertThat(published).hasSize(2);
            assertThat(published.get(1).src()).isEqualTo(ADAPTER);
            assertThat(published.get(1).sourceId()).isEqualTo("adapter-1");
            assertThat(published.get(1).messageType()).isEqualTo("platform.adapter.worker-properties.observed");
            assertThat(published.get(1).diagnosticCode()).isEqualTo("");
            assertThat(published.get(1).forward()).isEmpty();
            assertThat(Jsons.parseObject(published.get(1).payload())).isEqualTo(Map.of(
                    "workerId", "worker-1", "properties", Map.of(
                            "battery", "87", "old", "true", "network.type", "cellular", "empty", "")));
            var observation = fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1");
            assertThat(observation.properties()).containsOnlyKeys("battery", "old", "network.type", "empty")
                    .containsEntry("battery", "87")
                    .containsEntry("old", "true")
                    .containsEntry("network.type", "cellular")
                    .containsEntry("empty", "");
            channel.writeInbound(fixture.propertiesUpdate("worker-1", "200", "{}"));
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1"))
                    .get("worker-1").updatedAtMillis()).isGreaterThan(observation.updatedAtMillis());
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1"))
                    .get("worker-1").properties()).isEqualTo(observation.properties());
            channel.writeInbound(fixture.propertiesFull("worker-1", "200", "{}"));
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1"))
                    .get("worker-1").properties()).isEmpty();
            assertThat(Jsons.parseObject(fixture.reportQueues.get(SYSTEM).getLast().payload()))
                    .containsEntry("properties", Map.of());
            String ordinaryKeys = "{\"set\":\"x\",\"remove\":\"\",\"properties\":\"y\"}";
            channel.writeInbound(fixture.propertiesUpdate("worker-1", "200", ordinaryKeys));
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1"))
                    .get("worker-1").properties()).isEqualTo(Map.of("set", "x", "remove", "", "properties", "y"));
            channel.writeInbound(fixture.propertiesFull("worker-1", "200", "{\"properties\":\"z\"}"));
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1"))
                    .get("worker-1").properties()).isEqualTo(Map.of("properties", "z"));
            fixture.flushReports();
            fixture.flushReports(); // SYSTEM observation and KERNEL connection evidence are separate batches.
            assertThat(fixture.serverReports).isEmpty();
            assertThat(fixture.reportQueues.get(TASK)).isEmpty();
            assertThat(fixture.reportQueues.get(SERVER)).isEmpty();
            assertThat(fixture.evidenceReports).hasSize(1); // Only CONNECTED evidence.
            assertThat(fixture.network.closedChannels).isEmpty();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void staleOrInvalidPropertyReportsCannotMutateBaselineOrCloseChannel() {
        Fixture fixture = new Fixture();
        EmbeddedChannel old = fixture.channel();
        EmbeddedChannel current = fixture.channel();
        try {
            old.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, old);
            old.writeInbound(fixture.propertiesFull("worker-1", "200", "{\"battery\":\"87\"}"));
            current.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, current);
            var baseline = fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1");
            String validPatch = "{\"battery\":\"1\"}";
            old.writeInbound(fixture.propertiesUpdate("worker-1", "200", validPatch));
            old.writeInbound(fixture.propertiesFull("worker-1", "200", validPatch));
            current.writeInbound(fixture.propertiesUpdate("other-worker", "200", validPatch));
            current.writeInbound(fixture.codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER, "worker-1", ADAPTER, "platform.worker.command.failed", "200", validPatch, "")));
            current.writeInbound(fixture.codec.encodeDeliveryReport(DeliveryReport.create(
                    ADAPTER,
                    "worker-1",
                    ADAPTER,
                    "platform.worker.properties.updated",
                    "",
                    validPatch,
                    ""
            )));
            current.writeInbound(fixture.codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER,
                    "worker-1",
                    ADAPTER,
                    "platform.worker.properties.replaced",
                    "",
                    validPatch,
                    "not-empty"
            )));
            // The removed event is not a second cache write path, with either payload shape.
            for (String payload : List.of(validPatch, "{\"properties\":{\"battery\":\"1\"}}")) {
                current.writeInbound(fixture.codec.encodeDeliveryReport(DeliveryReport.create(
                        WORKER,
                        "worker-1",
                        ADAPTER,
                        "platform.worker.properties.reported",
                        "",
                        payload,
                        ""
                )));
            }
            for (String invalid : List.of(
                    "{\"battery\":87}", "{\"battery\":true}", "{\"battery\":null}",
                    "{\"battery\":\"1\",\" \":\"x\"}", "{\"battery\":{}}", "{\"battery\":[]}",
                    "not-json", "[]", "null",
                    "{\"properties\":{\"battery\":\"1\"}}",
                    "{\"set\":{\"battery\":\"1\"},\"remove\":[]}")) {
                current.writeInbound(fixture.propertiesUpdate("worker-1", "200", invalid));
                current.writeInbound(fixture.propertiesFull("worker-1", "200", invalid));
            }
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1"))
                    .isEqualTo(baseline);
            assertThat(current.isActive()).isTrue();
            assertThat(fixture.network.closeReasons).containsExactly(AdapterConnectionCloseReason.REPLACED);
            assertThat(fixture.reportQueues.get(SERVER)).isEmpty();
            assertThat(fixture.reportQueues.get(KERNEL)).hasSize(1);
            assertThat(fixture.reportQueues.get(SYSTEM)).hasSize(1); // Only the original full baseline.
            assertThat(fixture.reportQueues.get(TASK)).isEmpty();
        } finally {
            old.finishAndReleaseAll();
            current.finishAndReleaseAll();
        }
    }

    @Test
    void publicationPressureFailureAndOversizeKeepLocalObservationAndConnection() {
        Fixture fixture = new Fixture(1);
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            String full = fixture.propertiesFull("worker-1", "200", "{\"network.type\":\"wifi\"}");
            channel.writeInbound(full);
            channel.writeInbound(full); // FULL publication is lossy, not a cache rollback.
            assertThat(fixture.reportQueues.get(SYSTEM)).hasSize(1);
            fixture.reportQueues.get(SYSTEM).clear();
            channel.writeInbound(full); // Fingerprint equality does not prevent an explicit resubmission.
            assertThat(fixture.reportQueues.get(SYSTEM)).hasSize(1);
            fixture.reportQueues.get(SYSTEM).clear();
            // Individually valid updates can make the complete upstream snapshot exceed a frame.
            String large = "界".repeat(175_000);
            channel.writeInbound(fixture.propertiesUpdate("worker-1", "200", Jsons.toJson(Map.of("a", large))));
            fixture.reportQueues.get(SYSTEM).clear();
            channel.writeInbound(fixture.propertiesUpdate("worker-1", "200", Jsons.toJson(Map.of("b", large))));
            assertThat(fixture.reportQueues.get(SYSTEM)).isEmpty();
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1")
                    .properties()).containsKeys("a", "b");
            org.mockito.Mockito.doThrow(new IllegalStateException("publication unavailable"))
                    .when(fixture.reportDispatcher).tryDispatch(any(DeliveryReport.class));
            channel.writeInbound(full);
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1")
                    .properties()).isEqualTo(Map.of("network.type", "wifi"));
            org.mockito.Mockito.doReturn(DeliveryReportDispatcher.DispatchStatus.CLOSED)
                    .when(fixture.reportDispatcher).tryDispatch(any(DeliveryReport.class));
            channel.writeInbound(fixture.propertiesFull("worker-1", "200", "{}"));
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1")
                    .properties()).isEmpty();
            assertThat(channel.isActive()).isTrue();
            assertThat(fixture.network.closedChannels).isEmpty();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void laterUpdatePublishesTheWholeCacheAfterAFullPublicationWasDropped() {
        Fixture fixture = new Fixture(1);
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            channel.writeInbound(fixture.propertiesFull("worker-1", "200",
                    "{\"network.type\":\"wifi\",\"battery\":\"80\",\"ssid\":\"lab\"}"));
            // The previous publication fills SYSTEM admission; this full observation stays local.
            channel.writeInbound(fixture.propertiesFull("worker-1", "200",
                    "{\"network.type\":\"cellular\",\"battery\":\"88\"}"));
            assertThat(fixture.reportQueues.get(SYSTEM)).hasSize(1);
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1").properties())
                    .isEqualTo(Map.of("network.type", "cellular", "battery", "88"));
            fixture.reportQueues.get(SYSTEM).clear();

            channel.writeInbound(fixture.propertiesUpdate("worker-1", "200", "{\"battery\":\"89\"}"));
            assertThat(fixture.reportQueues.get(SYSTEM)).hasSize(1);
            assertThat(Jsons.parseObject(fixture.reportQueues.get(SYSTEM).getFirst().payload()))
                    .isEqualTo(Map.of("workerId", "worker-1", "properties",
                            Map.of("network.type", "cellular", "battery", "89")));
            assertThat(channel.isActive()).isTrue();
            assertThat(fixture.network.closedChannels).isEmpty();
            assertThat(fixture.reportQueues.get(KERNEL)).hasSize(1); // Initial connection evidence only.
            assertThat(fixture.reportQueues.get(TASK)).isEmpty();
            assertThat(fixture.reportQueues.get(SERVER)).isEmpty();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void lostCurrentChannelAfterInstallationRollsBackWithoutPublishing() {
        WorkerRouteRegistry routes = org.mockito.Mockito.spy(new WorkerRouteRegistry(Duration.ofMinutes(10), 100));
        Fixture fixture = new Fixture(10, routes);
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            channel.writeInbound(fixture.propertiesFull("worker-1", "200", "{\"v\":\"old\"}"));
            fixture.reportQueues.get(SYSTEM).clear();
            var before = fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1");
            org.mockito.Mockito.doReturn(true, false).when(routes).isCurrentConnected("worker-1", channel);
            channel.writeInbound(fixture.propertiesUpdate("worker-1", "200", "{\"v\":\"new\"}"));
            assertThat(fixture.reportQueues.get(SYSTEM)).isEmpty();
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1")).isEqualTo(before);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void rejectedVerificationSendsTerminalCloseBeforeClosingChannel() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(
                    Decision.REJECTED
            );
            channel.runPendingTasks();

            assertThat(channel.isActive()).isFalse();
            assertThat(fixture.routes.activeChannel("worker-1")).isNull();
            assertThat(fixture.network.writtenMessages).hasSize(1);
            DeliveryCommand close = fixture.codec.decodeDeliveryCommand(
                    fixture.network.writtenMessages.get(0)
            );
            assertThat(close.messageType()).isEqualTo(
                    "worker.connection.close"
            );
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void unavailableVerificationOnlyClosesThePhysicalConnection() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification()
                    .completeExceptionally(new IllegalStateException(
                            "binding unavailable"
                    ));
            channel.runPendingTasks();

            assertThat(fixture.routes.activeChannel("worker-1")).isNull();
            assertThat(fixture.network.writtenMessages).isEmpty();
            assertThat(fixture.network.closedChannels).containsExactly(
                    channel
            );
            assertThat(fixture.network.closeReasons).containsExactly(
                    AdapterConnectionCloseReason.VERIFICATION_FAILED
            );
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void disconnectedReconnectReportsOnlyExactAvailabilityTransitions() {
        Fixture fixture = new Fixture();
        EmbeddedChannel first = fixture.channel();
        EmbeddedChannel replacement = fixture.channel();
        EmbeddedChannel reconnect = fixture.channel();
        try {
            first.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, first);

            replacement.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, replacement);
            first.finishAndReleaseAll();
            fixture.flushReports();
            assertThat(fixture.evidenceReports).hasSize(1);

            replacement.finishAndReleaseAll();
            reconnect.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, reconnect);
            fixture.flushReports();

            assertThat(fixture.evidenceReports).hasSize(3);
            fixture.assertConnectionEvidence(
                    fixture.evidenceReports.get(0),
                    "worker-1",
                    "CONNECTED"
            );
            fixture.assertConnectionEvidence(
                    fixture.evidenceReports.get(1),
                    "worker-1",
                    "DISCONNECTED"
            );
            fixture.assertConnectionEvidence(
                    fixture.evidenceReports.get(2),
                    "worker-1",
                    "CONNECTED"
            );
            assertThat(fixture.routeVerifier.verificationCalls).isEqualTo(3);
        } finally {
            if (first.isOpen()) {
                first.finishAndReleaseAll();
            }
            if (replacement.isOpen()) {
                replacement.finishAndReleaseAll();
            }
            reconnect.finishAndReleaseAll();
        }
    }

    @Test
    void evidenceQueuePressureNeverClosesVerifiedWorkerChannel() {
        Fixture fixture = new Fixture(2);
        assertThat(fixture.ingressReports(fixture.report(
                KERNEL,
                "occupied-1"
        ))).isEqualTo(DeliveryReportDispatcher.DispatchStatus.ACCEPTED);
        assertThat(fixture.ingressReports(fixture.report(
                KERNEL,
                "occupied-2"
        ))).isEqualTo(DeliveryReportDispatcher.DispatchStatus.ACCEPTED);
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);

            assertThat(channel.isActive()).isTrue();
            assertThat(fixture.network.closedChannels).isEmpty();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void identityRejectsLegacyWorkerGroupPayloadBeforeVerification() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity(
                    "worker-1",
                    Jsons.toJson(Map.of("workerGroupId", "group-1"))
            ));

            assertThat(channel.isActive()).isFalse();
            assertThat(fixture.routeVerifier.verificationCalls).isZero();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void overlappingReconnectUsesWorkerIdAsTheOnlyRouteIdentity() {
        Fixture fixture = new Fixture();
        EmbeddedChannel current = fixture.channel();
        EmbeddedChannel replacement = fixture.channel();
        try {
            current.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, current);
            fixture.flushReports();
            fixture.serverReports.clear();

            replacement.writeInbound(fixture.identity("worker-1"));
            assertThat(fixture.routes.activeChannel("worker-1")).isSameAs(current);
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, replacement);
            assertThat(replacement.isActive()).isTrue();
            assertThat(fixture.routes.activeChannel("worker-1"))
                    .isSameAs(replacement);
            assertThat(fixture.routeVerifier.verificationCalls).isEqualTo(2);
            assertThat(fixture.serverReports).isEmpty();

            replacement.finishAndReleaseAll();
            assertThat(fixture.mechanism.connectionStates(List.of(
                    "worker-1"
            ))).containsEntry(
                    "worker-1",
                    WorkerConnectionState.DISCONNECTED
            );
        } finally {
            current.finishAndReleaseAll();
            if (replacement.isOpen()) {
                replacement.finishAndReleaseAll();
            }
        }
    }

    @Test
    void messagesDuringVerificationAreDroppedInsteadOfBuffered() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            channel.writeInbound(fixture.taskResult("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            fixture.flushReports();
            assertThat(fixture.reports).isEmpty();
            assertThat(fixture.routes.activeChannel("worker-1"))
                    .isSameAs(channel);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void firstPendingConnectionWinsAndDisconnectAllowsRetry() {
        Fixture fixture = new Fixture();
        EmbeddedChannel first = fixture.channel();
        EmbeddedChannel second = fixture.channel();
        first.writeInbound(fixture.identity("worker-1"));
        second.writeInbound(fixture.identity("worker-1"));

        awaitVerificationCalls(fixture.routeVerifier, 1);
        assertThat(second.isActive()).isFalse();
        second.finishAndReleaseAll();
        first.finishAndReleaseAll();

        EmbeddedChannel retry = fixture.channel();
        try {
            retry.writeInbound(fixture.identity("worker-1"));
            awaitVerificationCalls(fixture.routeVerifier, 2);
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, retry);
            assertThat(fixture.routes.activeChannel("worker-1"))
                    .isSameAs(retry);
        } finally {
            retry.finishAndReleaseAll();
        }
    }

    @Test
    void lateVerificationSuccessCannotReactivateClosedChannel() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        channel.writeInbound(fixture.identity("worker-1"));
        channel.finishAndReleaseAll();

        fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
        channel.runPendingTasks();

        assertThat(fixture.routes.activeChannel("worker-1")).isNull();
        EmbeddedChannel retry = fixture.channel();
        try {
            retry.writeInbound(fixture.identity("worker-1"));
            awaitVerificationCalls(fixture.routeVerifier, 2);
        } finally {
            retry.finishAndReleaseAll();
        }
    }

    @Test
    void oldVerifiedChannelMaySubmitInFlightResultAfterReplacement() {
        Fixture fixture = new Fixture();
        EmbeddedChannel oldChannel = fixture.channel();
        oldChannel.writeInbound(fixture.identity("worker-1"));
        fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
        awaitBound(fixture, oldChannel);

        EmbeddedChannel replacement = fixture.channel();
        String result = fixture.taskResult("worker-1");
        try {
            replacement.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, replacement);
            oldChannel.writeInbound(result);
            fixture.flushReports();

            assertThat(fixture.reports).containsExactly(result);
            assertThat(fixture.routes.activeChannel("worker-1"))
                    .isSameAs(replacement);
        } finally {
            oldChannel.finishAndReleaseAll();
            replacement.finishAndReleaseAll();
        }
    }

    @Test
    void commandDeliveryUsesOnlyThePhysicalServerPort() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);

            DeliveryCommand command = DeliveryCommand.create(
                    TASK,
                    WORKER,
                    "test.observe",
                    2_000,
                    "{}",
                    "context"
            );
            assertThat(fixture.mechanism.deliver("worker-1", command))
                    .isEqualTo(DeliveryAttempt.STARTED);
            assertThat(fixture.network.writtenMessages)
                    .hasSize(2)
                    .endsWith(fixture.codec.encodeDeliveryCommand(command));
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void definiteWriteFailureDetachesOnlyCurrentRouteAndReportsUnavailable() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            fixture.flushReports();

            fixture.network.nextWriteAttempt = TextWriteAttempt.UNKNOWN;
            DeliveryCommand command = DeliveryCommand.create(
                    TASK,
                    WORKER,
                    "test.observe",
                    2_000,
                    "{}",
                    "context"
            );
            assertThat(fixture.mechanism.deliver("worker-1", command))
                    .isEqualTo(DeliveryAttempt.UNKNOWN);
            fixture.flushReports();

            assertThat(fixture.routes.activeChannel("worker-1")).isNull();
            assertThat(fixture.evidenceReports).hasSize(2);
            fixture.assertConnectionEvidence(
                    fixture.evidenceReports.get(1),
                    "worker-1",
                    "DISCONNECTED"
            );
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void closeCurrentDetachesOnlyCurrentRouteAndPreservesVerification() {
        Fixture fixture = new Fixture();
        EmbeddedChannel active = new EmbeddedChannel();
        EmbeddedChannel reconnect = new EmbeddedChannel();
        try {
            fixture.routes.admitIdentity("worker-1", active);
            fixture.routes.completeVerification(
                    "worker-1",
                    active
            );

            assertThat(fixture.mechanism.closeCurrentConnections(List.of(
                    "worker-1",
                    "unknown"
            ))).containsExactly(
                    Map.entry("worker-1", CloseCurrentOutcome.CLOSE_STARTED),
                    Map.entry("unknown", CloseCurrentOutcome.NOT_CONNECTED)
            );
            assertThat(fixture.network.closedChannels)
                    .containsExactly(active);
            assertThat(fixture.network.closeReasons).containsExactly(
                    AdapterConnectionCloseReason.MANAGEMENT_REQUEST
            );
            assertThat(fixture.routes.activeChannel("worker-1")).isNull();
            assertThat(fixture.mechanism.connectionStates(List.of(
                    "worker-1"
            ))).containsExactly(Map.entry(
                    "worker-1",
                    WorkerConnectionState.DISCONNECTED
            ));
            fixture.flushReports();
            assertThat(fixture.evidenceReports).hasSize(1);
            fixture.assertConnectionEvidence(
                    fixture.evidenceReports.get(0),
                    "worker-1",
                    "DISCONNECTED"
            );

            assertThat(fixture.routes.admitIdentity(
                    "worker-1",
                    reconnect
            ).kind()).isEqualTo(
                    WorkerRouteRegistry.IdentityAdmissionKind
                            .VERIFICATION_CLAIMED
            );
            fixture.routes.completeVerification("worker-1", reconnect);
            fixture.routes.onChannelClosed(active);
            assertThat(fixture.routes.activeChannel("worker-1"))
                    .isSameAs(reconnect);
        } finally {
            active.finishAndReleaseAll();
            reconnect.finishAndReleaseAll();
        }
    }

    @Test
    void inactiveCallbackCleansRouteAndPropagatesThroughPipeline() {
        Fixture fixture = new Fixture();
        AtomicInteger inactiveEvents = new AtomicInteger();
        EmbeddedChannel channel = fixture.channel(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelInactive(ChannelHandlerContext context) {
                inactiveEvents.incrementAndGet();
                context.fireChannelInactive();
            }
        });
        channel.writeInbound(fixture.identity("worker-1"));
        fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
        awaitBound(fixture, channel);

        channel.finishAndReleaseAll();

        assertThat(fixture.routes.activeChannel("worker-1")).isNull();
        assertThat(inactiveEvents).hasValue(1);
    }

    @Test
    void failureCallbackCleansRouteAndUsesPhysicalServerClose() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        channel.writeInbound(fixture.identity("worker-1"));
        fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
        awaitBound(fixture, channel);

        IllegalStateException failure = new IllegalStateException("boom");
        channel.pipeline().fireExceptionCaught(failure);

        assertThat(fixture.routes.activeChannel("worker-1")).isNull();
        assertThat(fixture.network.closedChannels).containsExactly(channel);
        assertThat(fixture.network.closeReasons).containsExactly(
                AdapterConnectionCloseReason.TRANSPORT_ERROR
        );
        channel.finishAndReleaseAll();
    }

    @Test
    void serverResultBackpressureDoesNotCloseTheWorker() {
        Fixture fixture = new Fixture(2);
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            fixture.flushReports();
            fixture.serverReports.clear();

            channel.writeInbound(fixture.serverResult("worker-1"));
            fixture.flushReports();
            assertThat(fixture.serverReports)
                    .containsExactly(fixture.serverResult("worker-1"));

            assertThat(fixture.ingressReports(fixture.report(
                    SERVER,
                    "occupied-1"
            ))).isEqualTo(
                    DeliveryReportDispatcher.DispatchStatus.ACCEPTED
            );
            assertThat(fixture.ingressReports(fixture.report(
                    SERVER,
                    "occupied-2"
            ))).isEqualTo(
                    DeliveryReportDispatcher.DispatchStatus.ACCEPTED
            );
            channel.writeInbound(fixture.serverResult("worker-1"));

            assertThat(channel.isActive()).isTrue();
            assertThat(fixture.network.closedChannels).isEmpty();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void systemIngressIsSeparateFromServerRepliesAndDoesNotCloseOnFull() {
        Fixture fixture = new Fixture(1);
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            DeliveryReport event = fixture.report(SYSTEM, "observation");
            channel.writeInbound(fixture.codec.encodeDeliveryReport(event));
            assertThat(fixture.reportQueues.get(SYSTEM)).containsExactly(event);
            channel.writeInbound(fixture.codec.encodeDeliveryReport(event));
            assertThat(fixture.reportQueues.get(SYSTEM)).hasSize(1);
            channel.writeInbound(fixture.serverResult("worker-1"));
            assertThat(fixture.reportQueues.get(SERVER)).hasSize(1);
            assertThat(channel.isActive()).isTrue();
            assertThat(fixture.network.closedChannels).isEmpty();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void taskResultStillClosesCurrentChannelWhenTaskLaneIsFull() {
        Fixture fixture = new Fixture(2);
        EmbeddedChannel channel = fixture.channel();
        channel.writeInbound(fixture.identity("worker-1"));
        fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
        awaitBound(fixture, channel);
        fixture.flushReports();
        fixture.serverReports.clear();
        assertThat(fixture.ingressReports(fixture.report(
                TASK,
                "occupied-1"
        ))).isEqualTo(DeliveryReportDispatcher.DispatchStatus.ACCEPTED);
        assertThat(fixture.ingressReports(fixture.report(
                TASK,
                "occupied-2"
        ))).isEqualTo(DeliveryReportDispatcher.DispatchStatus.ACCEPTED);

        channel.writeInbound(fixture.taskResult("worker-1"));

        assertThat(channel.isActive()).isFalse();
        assertThat(fixture.network.closeReasons).containsExactly(
                AdapterConnectionCloseReason.RESULT_BUFFER_FULL
        );
        channel.finishAndReleaseAll();
    }

    @Test
    void fullReportUpdatesCacheWhileOrdinarySnapshotResultOnlyForwards() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            fixture.flushReports();
            fixture.serverReports.clear();

            String encoded = fixture.propertiesFull(
                    "worker-1",
                    "200",
                    "{\"battery\":\"87\"}"
            );
            channel.writeInbound(encoded);

            var snapshot = fixture.mechanism.workerProperties(
                    List.of("worker-1")
            ).get("worker-1");
            assertThat(snapshot.updatedAtMillis()).isNotNull();
            assertThat(snapshot.properties()).containsEntry("battery", "87");
            assertThat(fixture.mechanism.connectionStates(
                    List.of("worker-1")
            )).containsEntry("worker-1", WorkerConnectionState.CONNECTED);

            String ordinary = fixture.codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER,
                    "worker-1",
                    SERVER,
                    "platform.worker.command.succeeded",
                    "",
                    "{\"properties\":{\"battery\":\"99\"}}",
                    "direct-call:v1:properties"
            ));
            channel.writeInbound(ordinary);
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1")).get("worker-1"))
                    .isEqualTo(snapshot);
            fixture.flushReports();
            assertThat(fixture.serverReports).containsExactly(ordinary);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void staleChannelMalformedPayloadAndWorkerFailureDoNotUpdateProperties() {
        Fixture fixture = new Fixture();
        EmbeddedChannel first = fixture.channel();
        EmbeddedChannel replacement = fixture.channel();
        try {
            first.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, first);
            fixture.flushReports();
            fixture.serverReports.clear();
            first.writeInbound(fixture.propertiesFull(
                    "worker-1",
                    "200",
                    "{\"battery\":\"87\"}"
            ));

            replacement.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, replacement);

            String stale = fixture.propertiesFull(
                    "worker-1",
                    "200",
                    "{\"battery\":\"1\"}"
            );
            first.writeInbound(stale);
            replacement.writeInbound(fixture.propertiesFull(
                    "worker-1",
                    "200",
                    "{\"unexpected\":true}"
            ));
            replacement.writeInbound(fixture.codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER, "worker-1", ADAPTER, "platform.worker.command.failed",
                    "200", "{\"battery\":\"2\"}", "")));

            var snapshot = fixture.mechanism.workerProperties(
                    List.of("worker-1")
            ).get("worker-1");
            assertThat(snapshot.updatedAtMillis()).isNotNull();
            assertThat(snapshot.properties()).containsEntry("battery", "87");

            assertThat(fixture.reportQueues.get(SERVER)).isEmpty();
        } finally {
            first.finishAndReleaseAll();
            replacement.finishAndReleaseAll();
        }
    }

    @Test
    void disconnectRetainsPropertiesAndClearDropsIndependentProjections() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        channel.writeInbound(fixture.identity("worker-1"));
        fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
        awaitBound(fixture, channel);
        channel.writeInbound(fixture.propertiesFull(
                "worker-1",
                "200",
                "{\"battery\":\"87\"}"
        ));
        Long updatedAtMillis = fixture.mechanism.workerProperties(
                List.of("worker-1")
        ).get("worker-1").updatedAtMillis();

        channel.finishAndReleaseAll();
        var disconnected = fixture.mechanism.workerProperties(
                List.of("worker-1")
        ).get("worker-1");
        assertThat(disconnected.properties()).containsEntry("battery", "87");
        assertThat(disconnected.updatedAtMillis()).isEqualTo(updatedAtMillis);
        assertThat(fixture.mechanism.connectionStates(
                List.of("worker-1")
        )).containsEntry("worker-1", WorkerConnectionState.DISCONNECTED);

        EmbeddedChannel reconnect = fixture.channel();
        reconnect.writeInbound(fixture.identity("worker-1"));
        fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
        awaitBound(fixture, reconnect);
        var reconnected = fixture.mechanism.workerProperties(
                List.of("worker-1")
        ).get("worker-1");
        assertThat(reconnected.updatedAtMillis()).isEqualTo(updatedAtMillis);
        assertThat(reconnected.properties()).containsEntry("battery", "87");
        assertThat(fixture.routeVerifier.verificationCalls).isEqualTo(2);

        fixture.mechanism.clear();
        var cleared = fixture.mechanism.workerProperties(
                List.of("worker-1")
        ).get("worker-1");
        assertThat(cleared.updatedAtMillis()).isNull();
        assertThat(cleared.properties()).isNull();
        assertThat(fixture.mechanism.connectionStates(
                List.of("worker-1")
        )).containsEntry("worker-1", WorkerConnectionState.UNKNOWN);
        reconnect.finishAndReleaseAll();
    }

    @Test
    void activePropertiesSurviveRetentionButDisappearWithRouteIdentity() {
        MutableTicker ticker = new MutableTicker();
        Duration retention = Duration.ofMinutes(10);
        WorkerRouteRegistry routes = new WorkerRouteRegistry(
                retention,
                100_000L,
                ticker
        );
        Fixture fixture = new Fixture(10, routes);
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            channel.writeInbound(fixture.propertiesFull(
                    "worker-1",
                    "200",
                    "{\"battery\":\"87\"}"
            ));

            ticker.advance(retention.plusNanos(1L));
            assertThat(fixture.mechanism.workerProperties(
                    List.of("worker-1")
            ).get("worker-1").properties()).containsEntry("battery", "87");

            channel.finishAndReleaseAll();
            WorkerPropertiesObservation unknown =
                    fixture.mechanism.workerProperties(
                            List.of("worker-1")
                    ).get("worker-1");
            assertThat(unknown.updatedAtMillis()).isNull();
            assertThat(unknown.properties()).isNull();
            assertThat(fixture.mechanism.connectionStates(
                    List.of("worker-1")
            )).containsEntry("worker-1", WorkerConnectionState.UNKNOWN);
        } finally {
            if (channel.isOpen()) {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void newFirstVerificationClaimDropsPreviousRouteProperties() {
        Fixture fixture = new Fixture();
        EmbeddedChannel first = fixture.channel();
        EmbeddedChannel reconnect = null;
        try {
            first.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, first);
            first.writeInbound(fixture.propertiesFull(
                    "worker-1",
                    "200",
                    "{\"battery\":\"87\"}"
            ));
            first.finishAndReleaseAll();
            fixture.routes.clear();

            reconnect = fixture.channel();
            reconnect.writeInbound(fixture.identity("worker-1"));
            awaitVerificationCalls(fixture.routeVerifier, 2);
            WorkerPropertiesObservation unknown =
                    fixture.mechanism.workerProperties(
                            List.of("worker-1")
                    ).get("worker-1");
            assertThat(unknown.updatedAtMillis()).isNull();
            assertThat(unknown.properties()).isNull();
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, reconnect);
        } finally {
            if (first.isOpen()) {
                first.finishAndReleaseAll();
            }
            if (reconnect != null) {
                reconnect.finishAndReleaseAll();
            }
        }
    }

    @Test
    void exactCommandEventsAdmitResultsWithoutNumericClassification() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            for (var destination : List.of(TASK, SERVER)) {
                for (String event : List.of("test.event", "extension.worker.probe.failed",
                        "platform.adapter.command.succeeded", "platform.worker.properties.replaced")) {
                    channel.writeInbound(fixture.codec.encodeDeliveryReport(DeliveryReport.create(
                            WORKER, "worker-1", destination, event, "200", "{}", "context")));
                }
                assertThat(fixture.reportQueues.get(destination)).isEmpty();
                DeliveryReport succeeded = DeliveryReport.create(WORKER, "worker-1", destination,
                        "platform.worker.command.succeeded", "3303", "{}", "context");
                DeliveryReport failed = DeliveryReport.create(WORKER, "worker-1", destination,
                        "platform.worker.command.failed", "200", "{}", "context");
                channel.writeInbound(fixture.codec.encodeDeliveryReport(succeeded));
                channel.writeInbound(fixture.codec.encodeDeliveryReport(failed));
                assertThat(fixture.reportQueues.get(destination)).containsExactly(succeeded, failed);
            }
            channel.writeInbound(fixture.propertiesFull("worker-1", "3303", "{\"battery\":\"87\"}"));
            channel.writeInbound(fixture.propertiesUpdate("worker-1", "", "{\"battery\":\"88\"}"));
            assertThat(fixture.mechanism.workerProperties(List.of("worker-1"))
                    .get("worker-1").properties()).isEqualTo(Map.of("battery", "88"));
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void observationsRequireTheVerifiedWorkerAndOnlyUseTheTaskLane() {
        Fixture fixture = new Fixture();
        EmbeddedChannel channel = fixture.channel();
        try {
            channel.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, channel);
            String payload = "{\"tag\":9,\"observedAtMillis\":1000,\"opaqueResultPayload\":\"reply\"}";
            String event = "platform.worker.task-outcome.observed";
            var accepted = DeliveryReport.create(WORKER, "worker-1", TASK, event, "3303", payload, "context");
            channel.writeInbound(fixture.codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER, "other-worker", TASK, event, "", payload, "context")));
            channel.writeInbound(fixture.codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER, "worker-1", SERVER, event, "", payload, "context")));
            assertThat(fixture.reportQueues.get(TASK)).isEmpty();
            assertThat(fixture.reportQueues.get(SERVER)).isEmpty();
            channel.writeInbound(fixture.codec.encodeDeliveryReport(accepted));
            assertThat(fixture.reportQueues.get(TASK)).containsExactly(accepted);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void outcomeObservationsFollowTheCurrentVerifiedChannelAfterReconnect() {
        Fixture fixture = new Fixture();
        EmbeddedChannel previous = fixture.channel();
        EmbeddedChannel replacement = fixture.channel();
        var report = DeliveryReport.create(WORKER, "worker-1", TASK,
                "platform.worker.task-outcome.observed", "", "{\"tag\":9,\"observedAtMillis\":1000}", "context");
        String encoded = fixture.codec.encodeDeliveryReport(report);
        try {
            previous.writeInbound(fixture.identity("worker-1"));
            previous.writeInbound(encoded);
            assertThat(fixture.reportQueues.get(TASK)).isEmpty();
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, previous);
            replacement.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, replacement);
            previous.writeInbound(encoded);
            assertThat(fixture.reportQueues.get(TASK)).isEmpty();
            replacement.writeInbound(encoded);
            assertThat(fixture.reportQueues.get(TASK)).containsExactly(report);
        } finally {
            previous.finishAndReleaseAll();
            replacement.finishAndReleaseAll();
        }
    }

    @Test
    void unverifiedReplacementCannotReportAndDenialKeepsHealthyCurrent() {
        Fixture fixture = new Fixture();
        EmbeddedChannel current = fixture.channel();
        EmbeddedChannel replacement = fixture.channel();
        try {
            current.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, current);
            replacement.writeInbound(fixture.identity("worker-1"));
            replacement.writeInbound(fixture.taskResult("worker-1"));
            assertThat(fixture.reportQueues.get(TASK)).isEmpty();
            assertThat(fixture.routes.activeChannel("worker-1")).isSameAs(current);
            fixture.routeVerifier.currentVerification().complete(Decision.REJECTED);
            replacement.runPendingTasks();
            assertThat(replacement.isActive()).isFalse();
            assertThat(current.isActive()).isTrue();
            assertThat(fixture.routes.activeChannel("worker-1")).isSameAs(current);
        } finally {
            current.finishAndReleaseAll();
            replacement.finishAndReleaseAll();
        }
    }

    @Test
    void cooldownRevokesActiveAndPendingAndLateAllowCannotRestoreRoute() {
        Fixture fixture = new Fixture();
        EmbeddedChannel current = fixture.channel();
        EmbeddedChannel pending = fixture.channel();
        EmbeddedChannel denied = fixture.channel();
        EmbeddedChannel resumed = fixture.channel();
        long until = System.currentTimeMillis() + 60_000;
        try {
            current.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, current);
            pending.writeInbound(fixture.identity("worker-1"));
            var lateAllow = fixture.routeVerifier.currentVerification();
            fixture.network.writtenMessages.clear();

            fixture.mechanism.revokeWorkerConnection("worker-1", until);
            assertThat(fixture.routes.hasVerificationEvidence("worker-1")).isFalse();
            assertThat(current.isActive()).isFalse();
            assertThat(pending.isActive()).isFalse();
            assertThat(fixture.network.writtenMessages).hasSize(2).allSatisfy(encoded -> {
                DeliveryCommand close = fixture.codec.decodeDeliveryCommand(encoded);
                assertThat(close.messageType()).isEqualTo(WORKER_CONNECTION_CLOSE_EVENT_CODE);
                assertThat(Jsons.parseObject(close.payload()))
                        .containsEntry("reason", "cooldown")
                        .containsEntry("cooldownUntilMillis", until);
            });
            lateAllow.complete(Decision.VERIFIED);
            pending.runPendingTasks();
            assertThat(fixture.routes.activeChannel("worker-1")).isNull();

            denied.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.cooldown(until));
            denied.runPendingTasks();
            assertThat(denied.isActive()).isFalse();
            assertThat(fixture.routes.activeChannel("worker-1")).isNull();

            resumed.writeInbound(fixture.identity("worker-1"));
            fixture.routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(fixture, resumed);
            fixture.mechanism.channelInactive(current);
            fixture.mechanism.channelInactive(pending);
            assertThat(fixture.routes.activeChannel("worker-1")).isSameAs(resumed);
        } finally {
            current.finishAndReleaseAll();
            pending.finishAndReleaseAll();
            denied.finishAndReleaseAll();
            resumed.finishAndReleaseAll();
        }
    }

    private static void awaitBound(
            Fixture fixture,
            EmbeddedChannel channel
    ) {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (System.nanoTime() < deadline) {
            channel.runPendingTasks();
            if (fixture.routes.activeChannel(
                    fixture.routes.claimedWorkerId(channel)
            ) == channel) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("Worker route did not become verified");
    }

    @Test
    void trackedDeliveryAdmitsOneOriginalTerminalAndNeverConsumesTheNextHold() {
        var extension = new VerifiedRouteExtension() {
            @Override public Dispatch deliver(Route route, DeliveryCommand command) {
                return route.send(command) ? Dispatch.SENT : Dispatch.REJECTED;
            }
            @Override public boolean receive(Route route, DeliveryReport report) {
                return !route.acceptTerminal(report);
            }
            @Override public void disconnected(Route route) {}
        };
        Fixture fixture = new Fixture(10, new WorkerRouteRegistry(Duration.ofMinutes(10), 100), extension);
        EmbeddedChannel original = fixture.verified("worker-1");
        long until = System.currentTimeMillis() + 5000;
        var first = DeliveryCommand.create(TASK, WORKER, "example", until, "{}", "one");
        var second = DeliveryCommand.create(TASK, WORKER, "example", until, "{}", "two");
        var failure = DeliveryReport.fromCommand(first, WORKER, "worker-1", "platform.worker.command.failed", "3303", "null");
        String encoded = fixture.codec.encodeDeliveryReport(failure);
        try {
            fixture.network.nextWriteAttempt = TextWriteAttempt.RETRY_LATER;
            assertThat(fixture.mechanism.deliver("worker-1", first)).isEqualTo(DeliveryAttempt.UNKNOWN);
            original.writeInbound(encoded);
            assertThat(fixture.reportQueues.get(TASK)).isEmpty();
            assertThat(fixture.mechanism.deliver("worker-1", first)).isEqualTo(DeliveryAttempt.STARTED);
            assertThat(fixture.mechanism.deliver("worker-1", second)).isEqualTo(DeliveryAttempt.UNKNOWN);
            original.writeInbound(fixture.taskResult("worker-1")); // Unrelated Forward.
            original.writeInbound(encoded);
            assertThat(fixture.mechanism.deliver("worker-1", second)).isEqualTo(DeliveryAttempt.STARTED);
            original.writeInbound(encoded);
            var success = DeliveryReport.fromCommand(second, WORKER, "worker-1", "platform.worker.command.succeeded", "", "{}");
            original.writeInbound(fixture.codec.encodeDeliveryReport(success));
            original.writeInbound(fixture.codec.encodeDeliveryReport(success));
            assertThat(fixture.reportQueues.get(TASK)).containsExactly(failure, success);
        } finally {
            original.finishAndReleaseAll();
        }
    }

    @Test
    void optionalExtensionUsesTheSameVerifiedPhysicalRouteForCommandAndReport() {
        var seen = new ArrayList<VerifiedRouteExtension.Route>();
        var received = new ArrayList<VerifiedRouteExtension.Route>();
        var disconnected = new ArrayList<VerifiedRouteExtension.Route>();
        VerifiedRouteExtension extension = new VerifiedRouteExtension() {
            @Override public Dispatch deliver(Route route, DeliveryCommand command) {
                seen.add(route);
                return route.send(command) ? Dispatch.SENT : Dispatch.REJECTED;
            }
            @Override public boolean receive(Route route, DeliveryReport report) {
                received.add(route);
                return true;
            }
            @Override public void disconnected(Route route) { disconnected.add(route); }
        };
        Fixture fixture = new Fixture(10, new WorkerRouteRegistry(Duration.ofMinutes(10), 100), extension);
        EmbeddedChannel original = fixture.verified("worker-1");
        EmbeddedChannel replacement = null;
        try {
            var command = DeliveryCommand.create(TASK, WORKER, "example", System.currentTimeMillis() + 5000,
                    "{}", "opaque");
            assertThat(fixture.mechanism.deliver("worker-1", command)).isEqualTo(DeliveryAttempt.STARTED);
            var first = seen.getFirst();
            original.writeInbound(fixture.taskResult("other-worker")); // Source/route mismatch.
            assertThat(received).isEmpty();
            original.writeInbound(fixture.taskResult("worker-1"));
            assertThat(received).containsExactly(first);
            assertThat(fixture.reportQueues.get(TASK)).isEmpty();
            assertThat(first.workerId()).isEqualTo("worker-1");
            replacement = fixture.verified("worker-1");
            assertThat(first.current()).isFalse();
            assertThat(first.send(command)).isFalse();
            assertThat(fixture.mechanism.deliver("worker-1", command)).isEqualTo(DeliveryAttempt.STARTED);
            assertThat(seen.getLast()).isNotSameAs(first);
            original.close();
            assertThat(disconnected).containsExactly(first);
        } finally {
            original.finishAndReleaseAll();
            if (replacement != null) replacement.finishAndReleaseAll();
        }
    }

    private static void awaitVerificationCalls(
            PendingRouteVerifier routeVerifier,
            int expected
    ) {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (routeVerifier.verificationCalls >= expected) {
                assertThat(routeVerifier.verificationCalls)
                        .isEqualTo(expected);
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("Route verification request did not start");
    }

    private final class Fixture {

        private final WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
        private final PendingRouteVerifier routeVerifier =
                new PendingRouteVerifier();
        private final List<String> reports = new CopyOnWriteArrayList<>();
        private final List<String> serverReports =
                new CopyOnWriteArrayList<>();
        private final List<String> evidenceReports =
                new CopyOnWriteArrayList<>();
        private final AtomicInteger completedReportRequests =
                new AtomicInteger();
        private final ScriptedHttpServer reportServer;
        private final Map<DeliveryEndpoint, ArrayDeque<DeliveryReport>>
                reportQueues = new EnumMap<>(DeliveryEndpoint.class);
        private final DeliveryReportDispatcher reportDispatcher;
        private final int reportCapacity;
        private final WorkerRouteRegistry routes;
        private final FakeNetworkServer network = new FakeNetworkServer();
        private final WorkerConnectionMechanism mechanism;
        private final WorkerConnectionInboundHandler inboundHandler;

        private Fixture() {
            this(10);
        }

        private Fixture(int reportCapacity) {
            this(
                    reportCapacity,
                    new WorkerRouteRegistry(
                            Duration.ofMinutes(10),
                            100_000L
                    )
            );
        }

        private Fixture(
                int reportCapacity,
                WorkerRouteRegistry routes
        ) {
            this(reportCapacity, routes, null);
        }

        private Fixture(int reportCapacity, WorkerRouteRegistry routes, VerifiedRouteExtension extension) {
            this.routes = routes;
            this.reportCapacity = reportCapacity;
            reportQueues.put(TASK, new ArrayDeque<>());
            reportQueues.put(SERVER, new ArrayDeque<>());
            reportQueues.put(SYSTEM, new ArrayDeque<>());
            reportQueues.put(KERNEL, new ArrayDeque<>());
            reportServer = reportServer();
            reportDispatcher = reportDispatcher();
            doAnswer(invocation -> ingressReports(
                    invocation.getArgument(0)
            )).when(reportDispatcher).tryDispatch(any(DeliveryReport.class));
            mechanism = new WorkerConnectionMechanism(
                        routes,
                        network,
                        routeVerifier,
                        codec,
                        reportDispatcher,
                        "adapter-1",
                        Duration.ofSeconds(1),
                        64L * 1024L * 1024L, extension
                );
            inboundHandler = new WorkerConnectionInboundHandler(mechanism);
        }

        private EmbeddedChannel channel() {
            return new EmbeddedChannel(inboundHandler);
        }

        private EmbeddedChannel verified(String workerId) {
            EmbeddedChannel channel = channel();
            channel.writeInbound(identity(workerId));
            routeVerifier.currentVerification().complete(Decision.VERIFIED);
            awaitBound(this, channel);
            return channel;
        }

        private EmbeddedChannel channel(ChannelHandler nextHandler) {
            return new EmbeddedChannel(inboundHandler, nextHandler);
        }

        private void flushReports() {
            int previousRequests = completedReportRequests.get();
            remoteApi(reportServer).appendReports(
                    "adapter-1",
                    takeReports()
            );
            if (completedReportRequests.get() <= previousRequests) {
                throw new AssertionError("No queued report was submitted");
            }
        }

        private synchronized DeliveryReportDispatcher.DispatchStatus
        ingressReports(
                DeliveryReport report
        ) {
            ArrayDeque<DeliveryReport> queue = reportQueues.get(report.dst());
            if (queue == null) {
                throw new IllegalArgumentException("unsupported destination");
            }
            if (queue.size() >= reportCapacity) {
                return DeliveryReportDispatcher.DispatchStatus.FULL;
            }
            queue.addLast(report);
            return DeliveryReportDispatcher.DispatchStatus.ACCEPTED;
        }

        private synchronized List<DeliveryReport> takeReports() {
            ArrayDeque<DeliveryReport> queue = null;
            for (DeliveryEndpoint destination
                    : List.of(TASK, SERVER, SYSTEM, KERNEL)) {
                ArrayDeque<DeliveryReport> candidate =
                        reportQueues.get(destination);
                if (!candidate.isEmpty()) {
                    queue = candidate;
                    break;
                }
            }
            ArrayList<DeliveryReport> batch = new ArrayList<>(100);
            while (queue != null
                    && batch.size() < 100
                    && !queue.isEmpty()) {
                batch.add(queue.removeFirst());
            }
            if (batch.isEmpty()) {
                throw new AssertionError("No queued report was available");
            }
            return List.copyOf(batch);
        }

        private DeliveryReportDispatcher reportDispatcher() {
            return mock(DeliveryReportDispatcher.class);
        }

        private ScriptedHttpServer reportServer() {
            ScriptedHttpServer server = new ScriptedHttpServer(request -> {
                List<DeliveryReport> batch = Jsons.parseArray(request.body())
                        .stream()
                        .map(value -> decodeReportObject(codec, value))
                        .toList();
                for (DeliveryReport report : batch) {
                    String encoded = codec.encodeDeliveryReport(report);
                    if (report.dst() == SERVER) {
                        serverReports.add(encoded);
                    } else if (report.dst() == KERNEL) {
                        evidenceReports.add(encoded);
                    } else {
                        reports.add(encoded);
                    }
                }
                completedReportRequests.incrementAndGet();
                return new Response(202, Jsons.toJson(Map.of(
                        "acceptedCount", batch.size(),
                        "rejectedCount", 0
                )));
            });
            httpServers.add(server);
            return server;
        }

        private static DeliveryReport decodeReportObject(
                WorkerDeliveryCodec codec,
                Object value
        ) {
            if (!(value instanceof Map<?, ?> raw)) {
                throw new IllegalArgumentException(
                        "Expected DeliveryReport JSON object"
                );
            }
            java.util.LinkedHashMap<String, Object> fields =
                    new java.util.LinkedHashMap<>();
            raw.forEach((key, fieldValue) -> {
                if (!(key instanceof String name)) {
                    throw new IllegalArgumentException(
                            "Expected DeliveryReport field name"
                    );
                }
                fields.put(name, fieldValue);
            });
            return codec.decodeDeliveryReport(fields);
        }

        private void assertConnectionEvidence(
                String encodedReport,
                String workerId,
                String state
        ) {
            DeliveryReport report = codec.decodeDeliveryReport(encodedReport);
            assertThat(report.src()).isEqualTo(ADAPTER);
            assertThat(report.sourceId()).isEqualTo("adapter-1");
            assertThat(report.dst()).isEqualTo(KERNEL);
            assertThat(report.messageType()).isEqualTo(
                    "platform.adapter.worker-connection.changed"
            );
            assertThat(report.diagnosticCode()).isEqualTo("");
            assertThat(report.forward()).isEqualTo(
                    "worker-serviceability-evidence:v1"
            );
            Map<String, Object> payload = Jsons.parseObject(report.payload());
            assertThat(payload).containsOnlyKeys(
                    "workerId",
                    "state",
                    "observedAtMillis"
            );
            assertThat(payload).containsEntry("workerId", workerId);
            assertThat(payload).containsEntry("state", state);
            assertThat(payload.get("observedAtMillis"))
                    .isInstanceOf(Number.class);
        }

        private DeliveryReport report(
                DeliveryEndpoint destination,
                String payload
        ) {
            DeliveryEndpoint source = destination == KERNEL
                    ? ADAPTER
                    : WORKER;
            return DeliveryReport.create(
                    source,
                    source == ADAPTER ? "adapter-1" : "worker-1",
                    destination,
                    "test.report",
                    "",
                    payload,
                    destination == TASK ? "context" : "direct-call:v1:test"
            );
        }

        private String taskResult(String workerId) {
            return codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER,
                    workerId,
                    TASK,
                    "platform.worker.command.succeeded",
                    "",
                    "null",
                    "context"
            ));
        }

        private String serverResult(String workerId) {
            return codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER,
                    workerId,
                    SERVER,
                    "platform.worker.command.succeeded",
                    "",
                    "{}",
                    "direct-call:v1:test"
            ));
        }

        private String propertiesFull(
                String workerId,
                String diagnosticCode,
                String payload
        ) {
            return codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER,
                    workerId,
                    ADAPTER,
                    "platform.worker.properties.replaced",
                    diagnosticCode,
                    payload,
                    ""
            ));
        }

        private String propertiesUpdate(String workerId, String diagnosticCode, String payload) {
            return codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER, workerId, ADAPTER, "platform.worker.properties.updated",
                    diagnosticCode, payload, ""
            ));
        }

        private String identity(String workerId) {
            return identity(workerId, "null");
        }

        private String identity(String workerId, String payload) {
            return codec.encodeDeliveryReport(DeliveryReport.create(
                    WORKER,
                    workerId,
                    ADAPTER,
                    WORKER_CONNECTION_IDENTIFY_EVENT_CODE,
                    "",
                    payload,
                    ""
            ));
        }
    }

    private static WorkerDeliveryRemoteApi remoteApi(
            ScriptedHttpServer server
    ) {
        return new WorkerDeliveryRemoteApi(
                server.baseUri(),
                Duration.ofSeconds(2),
                new WorkerDeliveryCodec()
        );
    }

    private static final class PendingRouteVerifier
            implements WorkerRouteVerifier {

        private volatile CompletableFuture<Decision> verification;
        private volatile int verificationCalls;

        @Override
        public CompletableFuture<Decision> verify(
                String adapterId,
                String workerId
        ) {
            CompletableFuture<Decision> current = new CompletableFuture<>();
            verification = current;
            verificationCalls++;
            return current;
        }

        private CompletableFuture<Decision> currentVerification() {
            long deadline = System.nanoTime()
                    + Duration.ofSeconds(2).toNanos();
            while (System.nanoTime() < deadline) {
                CompletableFuture<Decision> current = verification;
                if (current != null && !current.isDone()) {
                    return current;
                }
                Thread.onSpinWait();
            }
            throw new AssertionError("Route verification request did not start");
        }
    }

    private static final class FakeNetworkServer
            implements NettyWorkerServer {

        private final List<String> writtenMessages = new ArrayList<>();
        private int writeCalls;
        private final List<Channel> closedChannels = new ArrayList<>();
        private final List<AdapterConnectionCloseReason> closeReasons =
                new ArrayList<>();
        private TextWriteAttempt nextWriteAttempt = TextWriteAttempt.STARTED;

        @Override
        public void start(ChannelHandler sharedConnectionHandler) {
        }

        @Override
        public TextWriteAttempt writeText(Channel channel, String message) {
            writeCalls++;
            if (!channel.isActive() || !channel.isWritable()) {
                return TextWriteAttempt.RETRY_LATER;
            }
            TextWriteAttempt attempt = nextWriteAttempt;
            nextWriteAttempt = TextWriteAttempt.STARTED;
            if (attempt != TextWriteAttempt.STARTED) {
                return attempt;
            }
            writtenMessages.add(message);
            return TextWriteAttempt.STARTED;
        }

        @Override
        public void writeTextAndClose(
                Channel channel,
                String message,
                AdapterConnectionCloseReason reason
        ) {
            writtenMessages.add(message);
            channel.close();
        }

        @Override
        public void closeConnection(
                Channel channel,
                AdapterConnectionCloseReason reason
        ) {
            closedChannels.add(channel);
            closeReasons.add(reason);
            if (reason != AdapterConnectionCloseReason.REPLACED) {
                channel.close();
            }
        }

        @Override
        public void close() {
        }
    }

    private static final class MutableTicker implements Ticker {

        private final AtomicLong nanos = new AtomicLong();

        @Override
        public long read() {
            return nanos.get();
        }

        private void advance(Duration duration) {
            nanos.addAndGet(duration.toNanos());
        }
    }
}
