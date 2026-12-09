package com.xa.mass.shortsse;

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

class ChatTurnContractTest {
    @Test void limitsAreUtf8BytesAndOnlyWholeAlternatingPairsCanPrecedeTheQuestion() {
        var user = new ChatTurnRequest.Message("user", "月".repeat(1365));
        var answer = new ChatTurnRequest.Message("assistant", "reply");
        assertThat(new ChatTurnRequest(List.of(user, answer, user)).checkedMessages()).hasSize(3);
        var excess = new ChatTurnRequest.Message("user", "月".repeat(1366));
        for (var invalid : List.of(List.of(excess), List.of(answer), List.of(user, user, user),
                List.of(user, answer), List.of(user, new ChatTurnRequest.Message("assistant", "a".repeat(32_768)), user))) {
            assertThatThrownBy(() -> new ChatTurnRequest(invalid).checkedMessages()).isInstanceOf(ServerException.class);
        }
        var turns = new ArrayList<ChatTurnRequest.Message>();
        for (int i = 0; i < 9; i++) {
            turns.add(new ChatTurnRequest.Message("user", "问")); turns.add(answer);
        }
        turns.add(user);
        assertThatThrownBy(() -> new ChatTurnRequest(turns).checkedMessages()).isInstanceOf(ServerException.class);
    }

    @Test void requiresExactJsonTextFieldsForEveryMessage() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        for (String body : List.of("{\"messages\":[{\"role\":\"user\",\"content\":123}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":{}}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"x\",\"images\":[]}] }",
                "{\"messages\":[],\"attachments\":[]}")) {
            assertThatThrownBy(() -> ChatTurnRequest.parse(mapper.readTree(body)).checkedMessages())
                    .isInstanceOf(ServerException.class);
        }
    }

    @Test void accessRequiresBothPermissionAndProjectAndCancelRequiresTheSameHttpOwner() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        try (var sessions = new ShortSseSessions()) {
            var controller = new ChatController(null, null, sessions, mapper);
            var owner = caller("alice", List.of("chat.use"), List.of("chat"));
            var peer = caller("bob", List.of("chat.use"), List.of("chat"));
            assertThat(controller.catalog(owner).enabled()).isTrue();
            assertThatThrownBy(() -> controller.catalog(caller("nopermission", List.of(), List.of("chat"))))
                    .isInstanceOf(ServerException.class);
            assertThatThrownBy(() -> controller.catalog(caller("wrongproject", List.of("chat.use"), List.of("demo"))))
                    .isInstanceOf(ServerException.class);
            var session = sessions.prepare(UUID.randomUUID(), owner.identityKey(), "task");
            sessions.register(session);
            assertThatThrownBy(() -> controller.cancel(peer, session.callId)).isInstanceOf(ServerException.class);
            assertThat(session.active()).isTrue();
            assertThat(controller.cancel(owner, session.callId).getStatusCode().value()).isEqualTo(204);
            assertThat(controller.cancel(owner, session.callId).getStatusCode().value()).isEqualTo(204);
        }
    }

    private static com.xa.mass.server.task.access.TaskCaller caller(String id, List<String> permissions, List<String> projects) {
        return com.xa.mass.server.task.access.TaskCaller.fromDirectory(
                new com.xa.mass.server.user.UserDirectory.User(id, id, "operator", projects),
                new com.xa.mass.server.user.UserDirectory.Role("operator", "Operator", permissions, "own", "assigned", "/chat"));
    }

    @Test void aChatConnectionCannotPassUncorrelatedTaskBodiesToTheStandardEvidenceSink() {
        try (var sessions = new ShortSseSessions()) {
            var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task");
            sessions.register(session, Map.of("messages", List.of(Map.of("role", "user", "content", "secret"))));
            var routes = new ShortSseRoutes(sessions, ChatChannel.EVENT);
            var route = new Route();
            var command = command(session);
            assertThat(routes.deliver(route, command)).isEqualTo(SENT);
            var error = DeliveryReport.fromCommand(command, WORKER, "worker", "platform.worker.command.failed", "3303", "null");
            assertThat(routes.receive(route, error)).isFalse();
            assertThat(session.failure()).isEqualTo("upstream_failed");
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

    @Test void onlyTheBoundPhysicalWriteContainsMessagesAndOnlyItsDataDerivedReceiptEntersTaskEvidence() throws Exception {
        try (var sessions = new ShortSseSessions()) {
            var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task");
            sessions.register(session, Map.of("messages", List.of(Map.of("role", "user", "content", "input-canary"))));
            var routes = new ShortSseRoutes(sessions, ChatChannel.EVENT);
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
            try (var sessions = new ShortSseSessions()) {
                var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task");
                sessions.register(session, Map.of("messages", List.of(Map.of("role", "user", "content", "canary"))));
                var routes = new ShortSseRoutes(sessions, ChatChannel.EVENT);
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

    private static DeliveryCommand command(ShortSseSessions.Session s) {
        return DeliveryCommand.create(TASK, WORKER, ChatChannel.EVENT, System.currentTimeMillis() + 5000,
                Jsons.toJson(Map.of("streamId", s.token)), new ResultContextCodec().encode(
                        new ResultContextCodec.ResultContext("task", s.messageId, "worker", ChatChannel.GROUP, 3L, ChatChannel.EVENT)));
    }

    private static final class Route implements VerifiedRouteExtension.Route {
        final List<DeliveryCommand> writes = new ArrayList<>();
        private final String group;
        Route() { this(ChatChannel.GROUP); }
        Route(String group) { this.group = group; }
        @Override public String verifiedGroupId() { return group; }
        @Override public String workerId() { return "worker"; }
        @Override public boolean current() { return true; }
        @Override public boolean send(DeliveryCommand cmd) { return writes.add(cmd); }
        @Override public void close() { }
    }
}
