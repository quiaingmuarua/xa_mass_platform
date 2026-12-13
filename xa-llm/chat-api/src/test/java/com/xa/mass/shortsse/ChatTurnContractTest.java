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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.*;
import static com.xa.mass.workerdelivery.adapter.application.VerifiedRouteExtension.Dispatch.*;
import static org.assertj.core.api.Assertions.*;

class ChatTurnContractTest {
    @Test void limitsAreUtf8BytesAndOnlyWholeAlternatingPairsCanPrecedeTheQuestion() {
        var user = new ChatTurnRequest.Message("user", "月".repeat(1365));
        var answer = new ChatTurnRequest.Message("assistant", "reply");
        assertThat(new ChatTurnRequest(null, List.of(user, answer, user)).checkedMessages()).hasSize(3);
        var excess = new ChatTurnRequest.Message("user", "月".repeat(1366));
        for (var invalid : List.of(List.of(excess), List.of(answer), List.of(user, user, user),
                List.of(user, answer), List.of(user, new ChatTurnRequest.Message("assistant", "a".repeat(32_768)), user))) {
            assertThatThrownBy(() -> new ChatTurnRequest(null, invalid).checkedMessages()).isInstanceOf(ServerException.class);
        }
        var turns = new ArrayList<ChatTurnRequest.Message>();
        for (int i = 0; i < 9; i++) {
            turns.add(new ChatTurnRequest.Message("user", "问")); turns.add(answer);
        }
        turns.add(user);
        assertThatThrownBy(() -> new ChatTurnRequest(null, turns).checkedMessages()).isInstanceOf(ServerException.class);
    }

    @Test void selectsOnlyTheRequestedReferenceModelAndDefaultsToTheSmallModel() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        var input = ChatTurnRequest.parse(mapper.readTree("""
                {"model":"qwen3-1.7b","messages":[{"role":"user","content":"问"}]}
                """));
        var reference = new ChatChannel(null, new ChatScenarioConfiguration(true).chatProject(), ChatResources.forMode(true));
        assertThat(input.checkedMessages()).containsExactly(Map.of("role", "user", "content", "问"));
        assertThat(reference.selector(input.model()).executorName()).isEqualTo("worker.chat.model");
        assertThat(reference.selector(input.model()).input()).isEqualTo(Map.of("model", List.of("qwen3-1.7b")));
        assertThat(reference.selector(null).input()).isEqualTo(Map.of("model", List.of("qwen3-0.6b")));
        assertThatThrownBy(() -> reference.selector("unknown")).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> ChatTurnRequest.parse(mapper.readTree("""
                {"model":null,"messages":[{"role":"user","content":"问"}]}
                """))).isInstanceOf(ServerException.class);
    }

    @Test void configurationIsTheActualSelectorAndRefillDeclarationWithoutOpeningARpcTask() {
        for (boolean reference : List.of(true, false)) {
            var resources = ChatResources.forMode(reference);
            var channel = new ChatChannel(null, new ChatScenarioConfiguration(reference).chatProject(), resources);
            var api = new ChatController(channel, null, null, tools.jackson.databind.json.JsonMapper.builder().build());
            var observer = caller("observer", List.of("chat.use", "runtime.view"), List.of("chat"));
            assertThat(api.configuration(observer)).isSameAs(resources);
            assertThat(api.catalog(observer).models()).isEqualTo(resources.models().stream().map(ChatResources.Model::modelId).toList());
            assertThat(resources.poolName()).isEqualTo(reference ? "chat-model-target" : "any");
            assertThat(resources.channelId()).isEqualTo(reference ? "project-rpc-chat-workers-model" : "project-rpc-chat-workers");
            assertThat(resources.refill().stream().map(r -> r.count()).toList())
                    .isEqualTo(reference ? List.of(2, 1) : List.of(16));
            for (var model : resources.models()) {
                var query = channel.selector(model.modelId());
                assertThat(query.input()).isEqualTo(model.target());
                assertThat(query.executorName()).isEqualTo(model.queryFunction());
            }
            for (var denied : List.of(caller("operator", List.of("chat.use"), List.of("chat")),
                    caller("missing", List.of("runtime.view"), List.of("chat")),
                    caller("other", List.of("runtime.view", "chat.use"), List.of("demo")))) {
                assertThatThrownBy(() -> api.configuration(denied)).isInstanceOf(ServerException.class);
            }
        }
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
            var channel = new ChatChannel(null, new ChatScenarioConfiguration(false).chatProject(), ChatResources.forMode(false));
            var controller = new ChatController(channel, null, sessions, mapper);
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
        try (var sessions = new ShortSseSessions()) {
            var routes = new ShortSseRoutes(sessions, ChatChannel.EVENT);
            var route = new Route();
            var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task");
            sessions.register(session, Map.of("messages", List.of("private")));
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
            var next = sessions.prepare(UUID.randomUUID(), "user:alice", "task");
            sessions.register(next, Map.of("messages", List.of("next")));
            var fresh = command(next);
            assertThat(routes.deliver(route, fresh)).isEqualTo(SENT);
            assertThat(routes.receive(route, terminal)).isTrue();
            assertThat(next.active()).isTrue();
            assertThat(routes.receive(route, DeliveryReport.fromCommand(fresh, WORKER, "worker", failed, "3303", "null"))).isFalse();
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

    @Test void onlyBoundAllowlistedTraceReachesAnErroredHttpStream() throws Exception {
        try (var sessions = new ShortSseSessions()) {
            var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task");
            sessions.register(session, Map.of("messages", List.of(Map.of("role", "user", "content", "input-canary"))));
            var routes = new ShortSseRoutes(sessions, ChatChannel.EVENT);
            var route = new Route();
            var command = command(session);
            assertThat(routes.deliver(route, command)).isEqualTo(SENT);

            var payload = Map.<String, Object>of("stage", "upstream_response", "streamId", session.token,
                    "provider", "provider-a", "status", 503);
            var response = trace(SERVER, command, payload);
            assertThat(routes.receive(new Route(), trace(SERVER, command, Map.of("stage", "upstream_started",
                    "streamId", session.token, "provider", "provider-b")))).isTrue();
            assertThat(routes.receive(route, trace(TASK, command, payload))).isTrue();
            assertThat(routes.receive(route, trace(SERVER, command, Map.of("stage", "worker_failure",
                    "streamId", session.token, "provider", "provider-a", "cause", "input-canary")))).isTrue();
            assertThat(routes.receive(route, trace(SERVER, command, Map.of("stage", "upstream_response",
                    "streamId", "other-turn", "provider", "provider-b", "status", 200)))).isTrue();
            assertThat(routes.receive(route, response)).isTrue();
            assertThat(routes.receive(route, response)).isTrue();
            assertThat(routes.receive(route, trace(SERVER, command, Map.of("stage", "worker_failure",
                    "streamId", session.token, "provider", "provider-a", "cause", "http_status")))).isTrue();
            assertThat(session.active()).isTrue();

            var failure = DeliveryReport.fromCommand(command, WORKER, "worker", "platform.worker.command.failed", "3303", "null");
            assertThat(routes.receive(route, failure)).isFalse();
            assertThat(routes.receive(route, response)).isTrue();
            var http = new MockHttpServletResponse();
            var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
            new ShortSseResponse((id, seq) -> {}, mapper).write(session, http);
            String output = new String(http.getContentAsByteArray(), StandardCharsets.UTF_8);
            var frames = output.lines().filter(line -> line.startsWith("data: "))
                    .map(line -> Jsons.parseObject(line.substring(6))).toList();
            assertThat(frames.stream().map(frame -> frame.get("stage")))
                    .containsExactly("admitted", "worker_bound", "upstream_response", "worker_failure", null);
            assertThat(frames.get(2)).containsEntry("status", 503L).containsEntry("workerId", "worker")
                    .containsEntry("provider", "provider-a");
            assertThat(frames.get(3)).containsEntry("cause", "http_status");
            assertThat(frames.getLast()).containsExactlyEntriesOf(Map.of("reason", "upstream_failed"));
            assertThat(output).doesNotContain("input-canary", session.token, "provider-b", "event: complete");
        }
    }

    @Test void failureDuringATraceWriteStillFlushesItsTerminal() throws Exception {
        try (var sessions = new ShortSseSessions()) {
            var session = sessions.prepare(UUID.randomUUID(), "user:alice", "task");
            sessions.register(session, Map.of());
            var writingTrace = new CountDownLatch(1);
            var releaseTrace = new CountDownLatch(1);
            var response = new MockHttpServletResponse() {
                private int flushes;

                @Override public void flushBuffer() {
                    if (++flushes == 2) {
                        writingTrace.countDown();
                        try { releaseTrace.await(); }
                        catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
                    }
                    super.flushBuffer();
                }
            };
            var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
            var write = new FutureTask<Void>(() -> {
                new ShortSseResponse((id, seq) -> {}, mapper).write(session, response);
                return null;
            });
            Thread.startVirtualThread(write);
            try {
                assertThat(writingTrace.await(3, TimeUnit.SECONDS)).isTrue();
                session.failed("upstream_failed");
            } finally {
                releaseTrace.countDown();
            }
            write.get(3, TimeUnit.SECONDS);
            assertThat(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8))
                    .contains("event: trace", "event: error\ndata: {\"reason\":\"upstream_failed\"}");
        }
    }

    private static DeliveryReport trace(com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint target,
            DeliveryCommand command, Map<String, Object> payload) {
        return DeliveryReport.create(WORKER, "worker", target, "platform.worker.stream.trace", "",
                Jsons.toJson(payload), command.forward());
    }

    private static DeliveryCommand command(ShortSseSessions.Session s) {
        return DeliveryCommand.create(TASK, WORKER, ChatChannel.EVENT, System.currentTimeMillis() + 5000,
                Jsons.toJson(Map.of("streamId", s.token)), new ResultContextCodec().encode(
                        new ResultContextCodec.ResultContext("task", s.messageId, "worker", ChatChannel.GROUP, 3L, ChatChannel.EVENT)));
    }

    private static final class Route extends VerifiedRouteExtension.Route {
        final List<DeliveryCommand> writes = new ArrayList<>();
        private final String group;
        Route() { this(ChatChannel.GROUP); }
        Route(String group) { this.group = group; }
        @Override public String verifiedGroupId() { return group; }
        @Override public String workerId() { return "worker"; }
        @Override public boolean current() { return true; }
        @Override protected boolean write(DeliveryCommand cmd) { return writes.add(cmd); }
        @Override public void close() { }
    }
}
