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
    @Test void admissionUsesOneReservationUntilTheWriterExits() throws Exception {
        try (var sessions = new ShortSseSessions(4);
             var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var accepted = new java.util.concurrent.ConcurrentLinkedQueue<ShortSseSessions.Session>();
            var go = new java.util.concurrent.CountDownLatch(1);
            var jobs = java.util.stream.IntStream.range(0, 32).mapToObj(n -> pool.submit(() -> {
                go.await();
                var session = sessions.prepare(UUID.randomUUID(), "owner", "task");
                try {
                    sessions.register(session, Map.of("stream", n % 2 == 0));
                    accepted.add(session);
                } catch (org.springframework.web.server.ResponseStatusException ex) {
                    assertThat(ex.getStatusCode().value()).isEqualTo(429);
                }
                return null;
            })).toList();
            go.countDown();
            for (var job : jobs) job.get();
            assertThat(accepted).hasSize(4);
            accepted.forEach(session -> session.failed("upstream_failed"));
            assertThat(sessions.snapshot()).containsEntry("active", 0L).containsEntry("reservedSlots", 4L)
                    .containsEntry("peakReservedSlots", 4L).containsEntry("rejectedSessions", 28L);
            accepted.forEach(ShortSseSessions.Session::writerExited);
            var next = sessions.prepare(UUID.randomUUID(), "owner", "task");
            sessions.register(next, Map.of("stream", true));
            next.failed("submission");
            next.writerExited();
            assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L);
        }
        try (var defaults = new ShortSseSessions()) {
            assertThat(defaults.snapshot()).containsEntry("maxActiveSessions", 64L);
        }
    }

    @Test void receiptAloneCannotEstablishProviderAffinity() throws Exception {
        var cache = new ProviderAffinity(true, System::nanoTime);
        var model = ChatResources.declare("x", List.of(new ChatResources.Declaration("x", null, false, null)), 32, 64, 60000).models().getFirst();
        var mapper = new tools.jackson.databind.ObjectMapper();
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.addHeader("X-XA-Session-Id", "session");
        for (String cause : List.of("missing", "invalidHost", "badReceipt", "noStop", "noReason", "noFlush", "valid")) {
            var choice = cache.select(model, "caller", request);
            assertThat(choice.preferred()).as(cause).isNull();
            try (var sessions = new ShortSseSessions()) {
                var session = sessions.prepare(UUID.randomUUID(), "owner", "task");
                sessions.register(session, Map.of("messagesBody", "{}"));
                var routes = new ShortSseRoutes(sessions, ChatChannel.EVENT);
                assertThat(routes.deliver(new Route(), command(session))).isEqualTo(SENT);
                String meta = cause.equals("missing") ? "{\"status\":200}" :
                        Jsons.toJson(Map.of("status", 200, "hostKey", cause.equals("invalidHost") ? "/" : "机 A", "providerId", "p"));
                String events = "data: {\"type\":\"message_start\",\"message\":{\"type\":\"message\",\"content\":[]}}\n\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":" +
                        (cause.equals("noReason") ? "{}" : "{\"stop_reason\":\"end_turn\"}") + "}\n\n"
                        + (cause.equals("noStop") ? "" : "data: {\"type\":\"message_stop\"}\n\n");
                session.data(1, meta);
                session.data(2, events);
                byte[] bytes = (meta + events).getBytes(StandardCharsets.UTF_8);
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                session.receive(new ShortSseSessions.Receipt(session.token, 2, bytes.length,
                        cause.equals("badReceipt") ? "0".repeat(64) : digest));
                var response = new org.springframework.mock.web.MockHttpServletResponse() {
                    private int flushes;
                    @Override public void flushBuffer() {
                        if (cause.equals("noFlush") && ++flushes == 3)
                            throw new java.io.UncheckedIOException(new java.io.IOException("client left"));
                        super.flushBuffer();
                    }
                };
                var writer = new MessagesResponse(response, mapper);
                if (cause.equals("noFlush"))
                    assertThatThrownBy(() -> writer.write(session, true, choice, true)).isInstanceOf(java.io.UncheckedIOException.class);
                else writer.write(session, true, choice, true);
                assertThat(cache.select(model, "caller", request).preferred()).as(cause)
                        .isEqualTo(cause.equals("valid") ? new ProviderAffinity.Provider("机 A", "p") : null);
                if (cause.equals("valid"))
                    assertThat(response.getHeader("X-XA-Provider")).isEqualTo("%E6%9C%BA%20A/p");
                assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L);
            }
        }
    }

    @Test void qualifiedNamesAreOpaqueModelIds() {
        String id = "google/models/gemini-flash-latest";
        var resources = ChatResources.declare(id, List.of(new ChatResources.Declaration(id, null, false, null)), 32, 64, 60000);
        assertThat(resources.models().getFirst().target()).isEqualTo(Map.of("model", List.of(id)));
        for (String bad : List.of("/x", "x/", "x//y", "x/.", "../x", ".", "a/../b", "x?y",
                "x#y", "x\ny", "x\\y", "a".repeat(129))) {
            assertThatThrownBy(() -> ChatResources.declare(bad, List.of(new ChatResources.Declaration(bad, null, false, null)), 32, 64, 60000))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void catalogAndSelectionComeFromOneDeclaration() {
        var models = List.of(new ChatResources.Declaration("remote", null, false, null),
                new ChatResources.Declaration("local", null, false, null));
        var resources = ChatResources.declare("local", models, 32, 64, 60000);
        var channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, false);
        var controller = new ModelController(channel, org.mockito.Mockito.mock(com.xa.mass.server.user.UserDirectory.class));
        var owner = caller("owner", List.of("chat.use"), List.of("chat"));
        assertThat(controller.catalog(owner).models()).containsExactly("remote", "local");
        assertThat(controller.catalog(owner).defaultModel()).isEqualTo("local");
        assertThat(channel.model("remote").selector(null).input()).isEqualTo(
                Map.of("model", List.of("remote"), "$order", Map.of("random", true)));
        assertThat(resources.refill()).extracting("count").containsExactly(32);
        assertThat(resources.refill().getFirst().target().query()).isEmpty();
        assertThatThrownBy(() -> controller.configuration(owner)).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> controller.catalog(caller("other", List.of(), List.of("chat")))).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> controller.catalog(caller("other", List.of("chat.use"), List.of()))).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> ChatResources.declare("unknown", models, 32, 64, 60000)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChatResources.declare("local", List.of(models.getLast(), models.getLast()), 32, 64, 60000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChatResources.declare("local", List.of(new ChatResources.Declaration("local", List.of("!"), false, null)), 32, 64, 60000))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void discoveryAndAliasShareAdmissionWithoutPreparingATask() {
        var declarations = List.of(new ChatResources.Declaration("real", null, false, List.of("desktop", "alt")),
                new ChatResources.Declaration("secret", List.of(), false, List.of("hidden")),
                new ChatResources.Declaration("coding", null, true, List.of("coding-client")));
        var resources = ChatResources.declare("real", declarations, 32, 64, 60000);
        var channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, false);
        var catalog = new ModelController(channel, org.mockito.Mockito.mock(com.xa.mass.server.user.UserDirectory.class));
        var user = caller("1000", List.of("chat.use"), List.of("chat"));
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        assertThat(channel.model("desktop")).isSameAs(channel.model("real"));
        assertThat(channel.model("Desktop")).isNull();
        assertThat(catalog.catalog(user).aliases()).doesNotContainKey("secret");
        var page = catalog.models(user, request, response, 2, null, null);
        assertThat(page.data()).extracting(ModelController.ModelInfo::id).containsExactly("real", "desktop");
        assertThat(page.hasMore()).isTrue();
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(catalog.models(user, request, response, 1000, page.lastId(), null).lastId()).isEqualTo("alt");
        assertThat(catalog.models(user, request, response, 1, null, "alt").firstId()).isEqualTo("desktop");
        assertThatThrownBy(() -> catalog.models(user, request, response, 10, "hidden", null))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        request.addHeader("User-Agent", "claude-cli/1");
        request.addHeader("x-claude-code-session-id", "demo");
        assertThat(catalog.models(user, request, response, 1000, null, null).lastId()).isEqualTo("coding-client");
        for (String bad : List.of("real", "desktop", "secret", "bad name", "prefix/*", "x/../y"))
            assertThatThrownBy(() -> ChatResources.declare("real", List.of(declarations.getFirst(),
                    new ChatResources.Declaration("secret", null, false, List.of(bad))), 32, 64, 60000))
                    .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void aliasRewritesOnlyTheTopLevelTokenAndAccountsForActualUtf8Bytes() throws Exception {
        var resources = ChatResources.declare("real", List.of(new ChatResources.Declaration("real", null, false,
                List.of("a"))), 32, 64, 60000);
        var channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, false);
        var endpoint = new MessagesController(channel, null, new tools.jackson.databind.ObjectMapper(), CallObserver.NOOP);
        String prefix = "{ \"messages\": [ {\"model\":\"a\", \"text\":\"😀中文\"} ], \"mo\\u0064el\" : ";
        String suffix = " , \"max_tokens\":4 }";
        for (String token : List.of("\"a\"", "\"\\u0061\"")) {
            String json = prefix + token + suffix;
            byte[] bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var req = new org.springframework.mock.web.MockHttpServletRequest();
            req.setContent(bytes);
            var inputs = new MessageInputs(bytes.length + 3, bytes.length + 3);
            try (var a = inputs.new Admission()) {
                a.read(req);
                assertThat(endpoint.resolveBody(json, bytes.length, "real", a)).isEqualTo(prefix + "\"real\"" + suffix);
            }
            var next = new org.springframework.mock.web.MockHttpServletRequest();
            next.setContent(new byte[bytes.length + 3]);
            try (var a = inputs.new Admission()) { assertThat(a.read(next)).hasSize(bytes.length + 3); }
        }
    }

    @Test void aliasGrowthMustFitBothLimitsBeforeHandoff() throws Exception {
        for (int total : List.of(8, 10)) {
            var inputs = new MessageInputs(8, total);
            var request = new org.springframework.mock.web.MockHttpServletRequest();
            request.setContent(new byte[6]);
            var other = new org.springframework.mock.web.MockHttpServletRequest();
            other.setContent(new byte[2]);
            try (var a = inputs.new Admission(); var b = inputs.new Admission()) {
                a.read(request);
                b.read(other);
                int expanded = total == 8 ? 7 : 9;
                assertThatThrownBy(() -> a.resize(expanded))
                        .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                                e -> assertThat(e.getStatusCode().value()).isEqualTo(total == 8 ? 429 : 413));
            }
            var whole = new org.springframework.mock.web.MockHttpServletRequest();
            whole.setContent(new byte[8]);
            try (var a = inputs.new Admission()) { assertThat(a.read(whole)).hasSize(8); }
        }
    }

    @Test void restrictedModelsAreEnforcedBeforeChannelPreparationIncludingForAdmins() throws Exception {
        var declarations = List.of(new ChatResources.Declaration("public", null, false, null),
                new ChatResources.Declaration("closed", List.of(), false, List.of("hidden")),
                new ChatResources.Declaration("personal", List.of("1000"), false, null),
                new ChatResources.Declaration("coding", List.of("1000"), true, List.of("code-alias")));
        var resources = ChatResources.declare("public", declarations, 32, 64, 60000);
        var channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, false);
        var catalog = new ModelController(channel, org.mockito.Mockito.mock(com.xa.mass.server.user.UserDirectory.class));
        var owner = caller("1000", List.of("chat.use", "runtime.view"), List.of("chat"));
        var other = com.xa.mass.server.task.access.TaskCaller.fromDirectory(
                new com.xa.mass.server.user.UserDirectory.User("accept4", "Test", "admin", List.of()),
                new com.xa.mass.server.user.UserDirectory.Role("admin", "Admin", List.of("chat.use", "runtime.view"),
                        "all", "all", "/chat"));
        assertThat(catalog.catalog(owner).models()).containsExactly("public", "personal", "coding");
        assertThat(catalog.catalog(owner).playgroundModels()).containsExactly("public", "personal");
        assertThat(catalog.catalog(other).models()).containsExactly("public");
        var mapper = new tools.jackson.databind.ObjectMapper();
        assertThat(mapper.writeValueAsString(catalog.configuration(other))).doesNotContain("1000", "allowedUserIds");
        assertThat(resources.refill()).isEqualTo(ChatResources.declare("public", declarations.subList(0, 1),
                32, 64, 60000).refill());
        var endpoint = new MessagesController(channel, null, mapper, CallObserver.NOOP);
        for (String id : List.of("unknown", "closed", "hidden", "personal", "coding", "code-alias")) {
            var request = new org.springframework.mock.web.MockHttpServletRequest();
            request.setContent(mapper.writeValueAsBytes(Map.of("model", id, "messages", List.of(), "max_tokens", 4)));
            var response = new org.springframework.mock.web.MockHttpServletResponse();
            if (id.equals("personal")) {
                request.addHeader("User-Agent", "claude-cli/2");
                request.addHeader("x-claude-code-session-id", "test");
            }
            endpoint.messages(id.equals("personal") ? other : owner, request, response);
            assertThat(response.getStatus()).isEqualTo(id.equals("unknown") ? 400 : 403);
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

    @Test void observationDoesNotControlExecutionOrWriterCleanup() throws Exception {
        var mapper = new tools.jackson.databind.ObjectMapper();
        var declaration = List.of(new ChatResources.Declaration("actual", null, false, List.of("alias")),
                new ChatResources.Declaration("secret", List.of(), false, null));
        var resources = ChatResources.declare("actual", declaration, 32, 64, 60000);
        var user = caller("1001", List.of("chat.use"), List.of("chat"));
        var faulty = new CallObserver() {
            public void onStarted(String id, long at) { throw new IllegalStateException(); }
            public void onFinished(Finished call) { throw new IllegalStateException(); }
        };
        var real = new InMemoryCallObserver();
        var expected = new java.util.HashMap<String, String>();
        for (var observer : List.of(CallObserver.NOOP, real, faulty)) {
            var actual = new java.util.HashMap<String, String>();
            var live = org.mockito.Mockito.spy(new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, true));
            org.mockito.Mockito.doReturn("task").when(live).taskId();
            var executions = org.mockito.Mockito.mock(ShortSseService.class);
            var endpoint = new MessagesController(live, executions, mapper, observer);
            try (var sessions = new ShortSseSessions(1)) {
                for (String cause : List.of("deny", "input", "oversize", "quota", "deadline", "cancelled",
                        "upstream", "sseError", "receipt", "write", "json", "sse")) {
                    var request = new org.springframework.mock.web.MockHttpServletRequest();
                    boolean stream = !cause.equals("json");
                    request.setContent(switch (cause) {
                        case "input" -> new byte[]{'{'};
                        case "oversize" -> new byte[262145];
                        default -> mapper.writeValueAsBytes(Map.of("model", cause.equals("deny") ? "secret" : "alias",
                                "stream", stream, "messages", List.of(), "max_tokens", 10));
                    });
                    var response = new org.springframework.mock.web.MockHttpServletResponse() {
                        @Override public void flushBuffer() {
                            if (cause.equals("write") && getContentAsStringSafe().contains("message_stop"))
                                throw new java.io.UncheckedIOException(new java.io.IOException());
                            super.flushBuffer();
                        }
                        private String getContentAsStringSafe() {
                            return new String(getContentAsByteArray(), StandardCharsets.UTF_8);
                        }
                    };
                    org.mockito.Mockito.reset(executions);
                    org.mockito.Mockito.doAnswer(inv -> {
                        if (cause.equals("quota")) throw new org.springframework.web.server.ResponseStatusException(
                                org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
                        var session = sessions.prepare(UUID.randomUUID(), "owner", "task");
                        sessions.register(session, inv.getArgument(8), null);
                        inv.<java.util.function.Consumer<String>>getArgument(9).accept(session.messageId);
                        if (cause.equals("deadline") || cause.equals("cancelled")) {
                            session.failed(cause);
                            return session;
                        }
                        var routes = new ShortSseRoutes(sessions, ChatChannel.EVENT);
                        assertThat(routes.deliver(new Route(), command(session))).isEqualTo(SENT);
                        String meta = Jsons.toJson(Map.of("status", cause.equals("upstream") ? 429 : 200,
                                "hostKey", "host", "providerId", "p"));
                        String message = "{\"type\":\"message\",\"content\":[],\"model\":\"actual\","
                                + "\"usage\":{\"input_tokens\":3,\"output_tokens\":1},\"stop_reason\":\"end_turn\"}";
                        String body = !stream ? message : "data: {\"type\":\"message_start\",\"message\":" + message + "}\n\n"
                                + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"x\"}}\n\n"
                                + (cause.equals("sseError") ? "data: {\"type\":\"error\"}\n\n" :
                                "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":4},\"delta\":{\"stop_reason\":\"end_turn\"}}\n\n"
                                + "data: {\"type\":\"message_stop\"}\n\n");
                        session.data(1, meta);
                        if (cause.equals("upstream")) body = "";
                        else session.data(2, body);
                        byte[] bytes = (meta + body).getBytes(StandardCharsets.UTF_8);
                        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                        session.receive(new ShortSseSessions.Receipt(session.token, body.isEmpty() ? 1 : 2, bytes.length,
                                cause.equals("receipt") ? "0".repeat(64) : digest));
                        return session;
                    }).when(executions).submit(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
                    if (cause.equals("write"))
                        assertThatThrownBy(() -> endpoint.messages(user, request, response)).isInstanceOf(java.io.UncheckedIOException.class);
                    else endpoint.messages(user, request, response);
                    assertThat(sessions.snapshot()).containsEntry("reservedSlots", 0L);
                    actual.put(cause, response.getStatus() + ":" + response.getContentAsString());
                }
            }
            if (observer == CallObserver.NOOP) expected.putAll(actual);
            else assertThat(actual).isEqualTo(expected);
        }
        var totals = real.summary("1001", null);
        assertThat(totals.active()).isZero();
        assertThat(totals.finished()).isEqualTo(12);
        assertThat(totals.outcomes()).containsEntry(CallObserver.Outcome.completed, 2L)
                .containsEntry(CallObserver.Outcome.rejected, 4L).containsEntry(CallObserver.Outcome.interrupted, 2L)
                .containsEntry(CallObserver.Outcome.timeout, 1L).containsEntry(CallObserver.Outcome.upstream_error, 2L)
                .containsEntry(CallObserver.Outcome.execution_error, 1L);
        assertThat(totals.tokens().output().total()).isEqualTo(5);
        var history = real.history("1001").entries().reversed();
        assertThat(history.get(0).call().firstTextNanos()).isNotNull();
        assertThat(history.get(1).call().firstTextNanos()).isNull();
        assertThat(history.get(2).call().receiptVerified()).isTrue();
        assertThat(history.get(2).call().terminalWritten()).isFalse();
        assertThat(history.get(2).call().writeFailed()).isTrue();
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
