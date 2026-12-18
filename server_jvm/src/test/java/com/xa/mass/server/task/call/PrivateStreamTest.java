package com.xa.mass.server.task.call;

import com.xa.mass.kernel.delivery.ResultContextCodec;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.junit.jupiter.api.Test;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension.Dispatch.*;
import static org.assertj.core.api.Assertions.*;

class PrivateStreamTest {
    private static final String GROUP = "dedicated";
    private static final String EVENT = "extension.worker.private";

    private static StreamSessions sessions(int capacity) {
        return new StreamSessions(new TaskRpcStreamService.Definition(EVENT, GROUP, true, capacity,
                java.time.Duration.ofSeconds(5), null));
    }

    private static void register(StreamSessions sessions, StreamSessions.Session session, Map<String, Object> fields) {
        sessions.register(session, () -> new TaskRpcStreamService.PrivateInput(fields, () -> {}), null);
    }

    @Test void aClaimAndAWorkerSuppliedPropertyCannotAuthorizePrivateDelivery() {
        var policy = new TaskRpcStreamService.RoutePolicy() {
            public String property() { return "qualified"; }
            public TaskRpcStreamService.Grant qualify(boolean local, String user, Map<String, String> facts) {
                assertThat(facts).doesNotContainKey("qualified");
                return "trusted".equals(user) ? () -> "selected" : null;
            }
        };
        var definition = new TaskRpcStreamService.Definition(EVENT, GROUP, true, 8,
                java.time.Duration.ofSeconds(5), null, policy);
        try (var sessions = new StreamSessions(definition)) {
            var routes = new StreamRoutes(sessions, definition);
            var forged = Map.of("qualified", "selected");
            for (var scenario : List.of("wrong-owner", "other-route", "patch", "revoked", "current")) {
                var route = new Route();
                var projected = routes.observe(route, false, scenario.equals("wrong-owner") ? null : "trusted", true, forged);
                assertThat(projected.containsKey("qualified")).isEqualTo(!scenario.equals("wrong-owner"));
                if (scenario.equals("patch")) routes.observe(route, false, "trusted", false, forged);
                var target = scenario.equals("other-route") ? new Route() : route;
                var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task", UUID.randomUUID().toString());
                var released = new java.util.concurrent.atomic.AtomicInteger();
                var guard = new TaskRpcStreamService.Guard() {
                    int checks;
                    public boolean accepts(TaskRpcStreamService.Grant grant) {
                        return "selected".equals(grant.value()) && (!scenario.equals("revoked") || ++checks == 1);
                    }
                    public void delivered(TaskRpcStreamService.Grant grant) { assertThat(scenario).isEqualTo("current"); }
                };
                sessions.register(session, () -> new TaskRpcStreamService.PrivateInput(
                        Map.of("messages", "private"), released::incrementAndGet, guard), null);
                boolean current = scenario.equals("current");
                assertThat(routes.deliver(target, command(session))).isEqualTo(current ? SENT : REJECTED);
                assertThat(target.writes).hasSize(current ? 1 : 0);
                assertThat(released.get()).isEqualTo(1);
                routes.disconnected(route);
            }
        }
    }

    @Test void admissionUsesOneReservationUntilTheWriterExits() throws Exception {
        try (var sessions = sessions(4);
             var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var accepted = new java.util.concurrent.ConcurrentLinkedQueue<StreamSessions.Session>();
            var go = new java.util.concurrent.CountDownLatch(1);
            var jobs = java.util.stream.IntStream.range(0, 32).mapToObj(n -> pool.submit(() -> {
                go.await();
                var session = sessions.prepare(UUID.randomUUID(), "owner", "task", UUID.randomUUID().toString());
                try {
                    register(sessions, session, Map.of("stream", n % 2 == 0));
                    accepted.add(session);
                } catch (ServerException ex) {
                    assertThat(ex.errorCode()).isEqualTo(com.xa.mass.server.error.ServerErrorCode.STREAM_CAPACITY_EXCEEDED);
                }
                return null;
            })).toList();
            go.countDown();
            for (var job : jobs) job.get();
            assertThat(accepted).hasSize(4);
            accepted.forEach(session -> session.failed("upstream_failed"));
            assertThat(sessions.snapshot()).containsEntry("active", 0L).containsEntry("reservedSlots", 4L)
                    .containsEntry("peakReservedSlots", 4L).containsEntry("rejectedSessions", 28L);
            accepted.forEach(StreamSessions.Session::close);
            var next = sessions.prepare(UUID.randomUUID(), "owner", "task", UUID.randomUUID().toString());
            register(sessions, next, Map.of("stream", true));
            next.failed("submission");
            next.close();
            assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L);
        }
        try (var defaults = sessions(64)) {
            assertThat(defaults.snapshot()).containsEntry("maxActiveSessions", 64L);
        }
    }

    @Test void aDedicatedConnectionCannotPassUncorrelatedTaskBodiesToTheStandardEvidenceSink() {
        try (var sessions = sessions(64)) {
            var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task", UUID.randomUUID().toString());
            register(sessions, session, Map.of("messages", List.of(Map.of("role", "user", "content", "secret"))));
            var routes = new StreamRoutes(sessions, sessions.definition);
            var route = new Route();
            var command = command(session);
            assertThat(routes.deliver(route, command)).isEqualTo(SENT);
            var error = DeliveryReport.fromCommand(command, WORKER, "worker", "platform.worker.command.failed", "3303", "null");
            assertThat(routes.receive(route, error)).isFalse();
            assertThat(session.failure()).isEqualTo("upstream_failed");
            assertThat(route.writes).hasSize(1); // Terminal receipt does not send a redundant Cancel.
            assertThat(routes.receive(route, error)).isTrue();
            var ordinary = new Route("other-workers");
            for (String forward : List.of("", "damaged", "other-context")) {
                for (var destination : List.of(TASK, SERVER)) {
                    if (destination == TASK && forward.isEmpty()) {
                        assertThatThrownBy(() -> DeliveryReport.create(WORKER, "worker", TASK,
                                "platform.worker.command.succeeded", "", "secret", ""))
                                .isInstanceOf(IllegalArgumentException.class);
                        continue;
                    }
                    var stray = DeliveryReport.create(WORKER, "worker", destination,
                            "platform.worker.command.succeeded", "", "secret", forward);
                    assertThat(routes.receive(route, stray)).isTrue();
                    assertThat(routes.receive(new Route(), stray)).isTrue();
                    assertThat(routes.receive(ordinary, stray)).isFalse();
                }
            }
        }
    }

    @Test void afterStopOnlyTheOriginalDataFreeFailureCanContinueToTaskEvidenceOnce() {
        try (var sessions = sessions(64)) {
            var routes = new StreamRoutes(sessions, sessions.definition);
            var route = new Route();
            var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task", UUID.randomUUID().toString());
            register(sessions, session, Map.of("messages", List.of("private")));
            var command = command(session);
            assertThat(routes.deliver(route, command)).isEqualTo(SENT);
            sessions.cancel(session.callId, "user:alice");
            sessions.cancel(session.callId, "user:alice");
            assertThat(route.writes).hasSize(2);
            assertThat(session.failure()).isEqualTo("cancelled");
            assertThat(sessions.snapshot().get("active")).isZero();
            var failed = "platform.worker.command.failed";
            var terminal = DeliveryReport.fromCommand(command, WORKER, "worker", failed, "3303", "null");
            assertThat(routes.receive(new Route(), terminal)).isTrue();
            for (var forged : List.of(
                    DeliveryReport.create(WORKER, "worker", TASK, failed, "3303", "null", command.forward() + " "),
                    DeliveryReport.fromCommand(command, WORKER, "other", failed, "3303", "null"),
                    DeliveryReport.fromCommand(command, WORKER, "worker", failed, "3303", "private"),
                    DeliveryReport.fromCommand(command, WORKER, "worker", failed, "private", "null"),
                    DeliveryReport.fromCommand(command, WORKER, "worker", "platform.worker.command.succeeded", "", "private"))) {
                assertThat(routes.receive(route, forged)).isTrue();
            }
            assertThat(routes.receive(route, terminal)).isFalse();
            assertThat(routes.receive(route, terminal)).isTrue();
            assertThat(session.failure()).isEqualTo("cancelled");
            var next = sessions.prepare(UUID.randomUUID(), "user:alice", "task", UUID.randomUUID().toString());
            register(sessions, next, Map.of("messages", List.of("next")));
            var fresh = command(next);
            assertThat(routes.deliver(route, fresh)).isEqualTo(SENT);
            assertThat(routes.receive(route, terminal)).isTrue();
            assertThat(next.active()).isTrue();
            assertThat(routes.receive(route, DeliveryReport.fromCommand(fresh, WORKER, "worker", failed, "3303", "null"))).isFalse();
        }
    }

    @Test void onlyTheBoundPhysicalWriteContainsMessagesAndOnlyItsDataDerivedReceiptEntersTaskEvidence() throws Exception {
        try (var sessions = sessions(64)) {
            var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task", UUID.randomUUID().toString());
            register(sessions, session, Map.of("messages", List.of(Map.of("role", "user", "content", "input-canary"))));
            var routes = new StreamRoutes(sessions, sessions.definition);
            var route = new Route();
            var command = command(session);
            assertThat(routes.deliver(route, command)).isEqualTo(SENT);
            assertThat(command.payload()).doesNotContain("input-canary", "messages");
            assertThat(route.writes.getFirst().payload()).contains("input-canary");
            assertThat(routes.deliver(route, command)).isEqualTo(REJECTED);
            var frame = DeliveryReport.create(WORKER, "worker", SERVER, "platform.worker.stream.data", "",
                    Jsons.toJson(Map.of("seq", 1, "streamId", session.token, "data", "answer")), command.forward());
            assertThat(routes.receive(route, frame)).isTrue();
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("answer".getBytes(StandardCharsets.UTF_8)));
            var result = DeliveryReport.fromCommand(command, WORKER, "worker", "platform.worker.command.succeeded", "",
                    Jsons.toJson(Map.of("streamId", session.token, "bytes", 6, "lastSeq", 1, "sha256", sha)));
            assertThat(routes.receive(route, result)).isFalse();
            sessions.cancel(session.callId, "user:alice");
            assertThat(routes.receive(route, result)).isTrue();
            assertThat(routes.receive(new Route(), result)).isTrue();
        }
    }

    @Test void malformedAndEchoedUpstreamEvidenceAreDroppedBeforeRedisIncludingAfterDetach() {
        for (String kind : List.of("wrong-digest", "echo", "diagnostic", "late", "unknown-field", "duplicate-field")) {
            try (var sessions = sessions(64)) {
                var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task", UUID.randomUUID().toString());
                register(sessions, session, Map.of("messages", List.of(Map.of("role", "user", "content", "canary"))));
                var routes = new StreamRoutes(sessions, sessions.definition);
                var route = new Route();
                var command = command(session);
                assertThat(routes.deliver(route, command)).isEqualTo(SENT);
                var receipt = new java.util.LinkedHashMap<String, Object>();
                receipt.put("streamId", session.token); receipt.put("bytes", 0); receipt.put("lastSeq", 0);
                receipt.put("sha256", "a".repeat(64));
                if (kind.equals("unknown-field")) receipt.put("echo", "canary");
                String body = Jsons.toJson(receipt);
                String diagnostic = "";
                String event = "platform.worker.command.succeeded";
                if (kind.equals("duplicate-field")) body = "{\"streamId\":\"canary\"," + body.substring(1);
                if (List.of("echo", "diagnostic", "late").contains(kind)) {
                    event = "platform.worker.command.failed";
                    diagnostic = kind.equals("diagnostic") ? "canary" : "3303";
                    body = kind.equals("diagnostic") ? "null" : "canary";
                }
                if (kind.equals("late")) sessions.cancel(session.callId, "user:alice");
                assertThat(routes.receive(route, DeliveryReport.fromCommand(command, WORKER, "worker", event, diagnostic, body)))
                        .as(kind).isTrue();
            }
        }
    }

    @Test void wrongGroupCannotTakeInputAndFailedSendReleasesExactlyOnce() {
        try (var sessions = sessions(1)) {
            var session = sessions.prepare(UUID.randomUUID(), "owner", "task", "message");
            var releases = new java.util.concurrent.atomic.AtomicInteger();
            sessions.register(session, () -> new TaskRpcStreamService.PrivateInput(
                    Map.of("field", "content"), releases::incrementAndGet), null);
            var routes = new StreamRoutes(sessions, sessions.definition);
            var command = command(session);
            assertThat(routes.deliver(new Route("other"), command)).isEqualTo(REJECTED);
            assertThat(releases).hasValue(0);
            var unavailable = new Route();
            unavailable.writable = false;
            assertThat(routes.deliver(unavailable, command)).isEqualTo(REJECTED);
            assertThat(session.failure()).isEqualTo("command-not-delivered");
            session.close();
            assertThat(routes.deliver(new Route(), command)).isEqualTo(REJECTED);
            assertThat(releases).hasValue(1);
            assertThat(sessions.snapshot()).containsEntry("active", 0L).containsEntry("reservedSlots", 0L);
        }
    }

    @Test void privateResultRequiresTheVerifiedReportEvenForAnEmptyStream() throws Exception {
        try (var sessions = sessions(1)) {
            var session = sessions.prepare(UUID.randomUUID(), "owner", "task", "message");
            register(sessions, session, Map.of("private", true));
            var routes = new StreamRoutes(sessions, sessions.definition);
            assertThat(routes.deliver(new Route(), command(session))).isEqualTo(SENT);
            String empty = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest());
            session.receive(new StreamSessions.Receipt(session.token, 0, 0, empty));
            assertThatThrownBy(() -> session.consume((n, v) -> fail("unexpected data")))
                    .isInstanceOf(TaskRpcStreamService.Failure.class).hasMessage("receipt");
        }
    }

    private static DeliveryCommand command(StreamSessions.Session s) {
        return DeliveryCommand.create(TASK, WORKER, EVENT, System.currentTimeMillis() + 5000,
                Jsons.toJson(Map.of("streamId", s.token)), new ResultContextCodec().encode(
                        new ResultContextCodec.ResultContext("task", s.messageId, "worker", GROUP, 3L, EVENT)));
    }

    private static final class Route extends VerifiedRouteExtension.Route {
        final List<DeliveryCommand> writes = new ArrayList<>();
        private final String group;
        boolean writable = true;
        Route() { this(GROUP); }
        Route(String group) { this.group = group; }
        @Override public String verifiedGroupId() { return group; }
        @Override public String workerId() { return "worker"; }
        @Override public boolean current() { return true; }
        @Override protected boolean write(DeliveryCommand cmd) { return writable && writes.add(cmd); }
        @Override public void close() { }
    }
}
