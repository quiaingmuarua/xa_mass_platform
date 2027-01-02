package com.xa.mass.shortsse;

import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.task.call.ServiceTaskRotation;
import com.xa.mass.server.task.call.TaskRpcStreamService;
import java.util.Optional;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ChatTurnContractTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path auth;
    private com.xa.mass.worker.javase.PersonalTestAccess access;
    @org.junit.jupiter.api.AfterEach void releaseAccess() { if (access != null) access.close(); }

    /** Only the application response contract is simulated here. The Server owns wire integrity. */
    private static final class Turn implements TaskRpcStreamService.Execution {
        private final String cause;
        private final String meta;
        private final String body;
        private final String id = UUID.randomUUID().toString();
        private boolean closed;

        Turn(String cause, String meta, String body) {
            this.cause = cause;
            this.meta = meta;
            this.body = body;
        }

        public String messageId() { return id; }
        public String boundWorker() { return meta == null ? null : "worker"; }
        public void close() { closed = true; }
        public void cancel() { closed = true; }
        public TaskRpcStreamService.Completion consume(TaskRpcStreamService.ConsumerAction action)
                throws java.io.IOException, InterruptedException {
            if (meta == null) throw new TaskRpcStreamService.Failure(cause);
            action.accept(1, meta);
            long seq = 1;
            if (cause.equals("split")) {
                for (int i = 0; i < body.length(); i++) action.accept(++seq, body.substring(i, i + 1));
            } else if (!body.isEmpty()) action.accept(++seq, body);
            if (cause.equals("badReceipt") || cause.equals("receipt"))
                throw new TaskRpcStreamService.Failure("receipt");
            return new TaskRpcStreamService.Completion(seq,
                    (meta + body).getBytes(StandardCharsets.UTF_8).length, "a".repeat(64), boundWorker());
        }
    }

    private static final String THROUGH_DELTA = """
            event: message_start
            data: {"type":"message_start","message":{"type":"message","content":[]}}

            : keepalive
            event: content_block_delta
            data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"你好"}}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}

            """;
    private static final String STOP = "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
    private static final String DONE = "data: [DONE]\n\n";

    private CallObserver.Finished stream(String events, String mode, boolean success) throws Exception {
        return stream(events, mode, success, "你好", 2);
    }

    private CallObserver.Finished stream(String events, String mode, boolean success, String text, int tokens) throws Exception {
        var cache = new ProviderAffinity(true, System::nanoTime);
        var model = ChatResources.declare("m", List.of(new ChatResources.Declaration("m", null)),
                32, 64, 60000).models().getFirst();
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.addHeader("X-XA-Session-Id", "session");
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        var writer = new MessagesResponse(response, new tools.jackson.databind.ObjectMapper());
        var seen = new java.util.ArrayList<CallObserver.Finished>();
        writer.observation = new MessageObservation(new CallObserver() {
            @Override public void onFinished(Finished call) { seen.add(call); }
        }, "caller");
        var execution = new Turn(mode, "{\"status\":200,\"hostKey\":\"h\",\"providerId\":\"p\"}", events);
        writer.write(execution, true, cache.select(model, "caller", request), true);
        writer.observation.finish(response.getStatus());
        var call = seen.getFirst();
        String output = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(call.stopReason()).isEqualTo("end_turn");
        assertThat(call.tokens().output()).isEqualTo(tokens);
        assertThat(call.terminalWritten()).as("failure %s", call.reason()).isEqualTo(success);
        assertThat(call.outcome() == CallObserver.Outcome.completed).isEqualTo(success);
        assertThat(cache.select(model, "caller", request).preferred() != null).isEqualTo(success);
        assertThat(execution.closed).isTrue();
        if (success) {
            assertThat(call.receiptVerified()).isTrue();
            assertThat(output).containsOnlyOnce("event: message_stop").contains(text).doesNotContain("api_error", "[DONE]");
        } else assertThat(output).containsOnlyOnce("event: error").doesNotContain("event: message_stop");
        return call;
    }

    // Sanitized Magpie sample. Preserve record order, LF delimiters and byte offsets.
    // Replace identifiers, text and extra metadata with synthetic values and JSON whitespace.
    private static String record(String type, String fields, int size) {
        String row = "event: " + type + "\ndata: {\"type\":\"" + type + "\"" + fields + "}";
        return row + " ".repeat(size - row.length()) + "\n\n";
    }

    @Test void magpieCanSendOneStandaloneDoneAfterTheVerifiedNativeMessage() throws Exception {
        String sample = record("message_start", ",\"message\":{\"type\":\"message\",\"content\":[],"
                + "\"role\":\"assistant\",\"usage\":{\"input_tokens\":16}}", 508)
                + record("content_block_start", ",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}", 115)
                + record("ping", "", 33)
                + record("content_block_delta", ",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"xy\"}", 115)
                + record("content_block_stop", ",\"index\":0", 71)
                + record("message_delta", ",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":4}", 832)
                + STOP + DONE;
        assertThat(sample.getBytes(StandardCharsets.UTF_8)).hasSize(1751);
        for (String split : List.of("valid", "split")) {
            var turn = stream(sample, split, true, "xy", 4);
            assertThat(turn.nativeStop()).isTrue();
            assertThat(turn.tokens().input()).isEqualTo(16);
        }
        assertThat(stream(sample, "badReceipt", false, "xy", 4).reason()).isEqualTo("receipt");
    }

    @Test void doneCannotReplaceANativeStopOrHideATail() throws Exception {
        assertThat(stream(THROUGH_DELTA + DONE, "valid", false).reason()).isEqualTo("sse_parse");
        for (String tail : List.of(DONE + DONE, DONE + STOP, "event: error\n" + DONE,
                "data: [DONE]extra\n\n", DONE + "data: {\"type\":\"error\"}\n\n")) {
            assertThat(stream(THROUGH_DELTA + STOP + tail, "split", false).reason()).isEqualTo("sse_after_stop");
        }
        assertThat(stream(THROUGH_DELTA + STOP + "data: [DONE]\n", "valid", false).reason())
                .isEqualTo("sse_incomplete");
    }

    @Test void trailingSseCommentsDoNotInvalidateAnOtherwiseCompleteTurn() throws Exception {
        for (var ending : List.of("\n", "\r\n", "\r")) {
            stream((THROUGH_DELTA + STOP + ": keepalive\n\n").replace("\n", ending), "split", true);
        }
        stream(THROUGH_DELTA + STOP + ": keepalive\n", "valid", true);
        stream(THROUGH_DELTA.replace("你好", "你好🌍") + STOP, "valid", true);
        stream("\ufeff" + THROUGH_DELTA.replace("event: message_start\n", "event: message_start\r\n")
                + "event: message_stop\rdata: {\"type\":\r\ndata: \"message_stop\"}\n\r: done", "split", true);
    }

    @Test void disabledAffinityStillObservesTheWorkerPairWithoutAdvertisingAnyPreference() throws Exception {
        var model = ChatResources.declare("m", List.of(new ChatResources.Declaration("m", null)),
                32, 64, 60000).models().getFirst();
        var selection = new ProviderAffinity(false, System::nanoTime)
                .select(model, "caller", new org.springframework.mock.web.MockHttpServletRequest());
        for (String status : List.of("200", "200.1", "\"200\"", "302", "200,\"status\":200")) {
            var response = new org.springframework.mock.web.MockHttpServletResponse();
            var writer = new MessagesResponse(response, new tools.jackson.databind.ObjectMapper());
            var seen = new java.util.ArrayList<CallObserver.Finished>();
            writer.observation = new MessageObservation(new CallObserver() {
                @Override public void onFinished(Finished call) { seen.add(call); }
            }, "caller");
            writer.write(new Turn("valid", "{\"status\":" + status + ",\"hostKey\":\"local\",\"providerId\":\"p\"}",
                    THROUGH_DELTA + STOP), true, selection, false);
            writer.observation.finish(response.getStatus());
            var call = seen.getFirst();
            assertThat(response.getHeader("X-XA-Provider")).isNull();
            if ("200".equals(status)) {
                assertThat(call.provider()).isEqualTo(new ProviderAffinity.Provider("local", "p"));
                assertThat(call.selection()).isEqualTo("independent");
                assertThat(call.outcome()).isEqualTo(CallObserver.Outcome.completed);
            } else {
                assertThat(call.reason()).as(status).isEqualTo("metadata");
                assertThat(call.terminalWritten()).isFalse();
                assertThat(call.upstreamStatus()).isNull();
            }
        }
    }

    @Test void endTurnCannotHideIncompleteMessagesInvalidTailOrBadReceipts() throws Exception {
        var absent = stream(THROUGH_DELTA, "valid", false);
        assertThat(absent.reason()).isEqualTo("sse_missing_stop");
        assertThat(absent.receiptVerified()).isTrue();
        assertThat(absent.nativeStop()).isFalse();
        assertThat(stream(THROUGH_DELTA + STOP.stripTrailing(), "split", false).reason()).isEqualTo("sse_incomplete");
        for (var extra : List.of(STOP, "data: {\"type\":\"content_block_delta\"}\n\n",
                "data: invalid\n\n", ": comment\ndata: {}\n\n")) {
            var failed = stream(THROUGH_DELTA + STOP + extra, "split", false);
            assertThat(failed.reason()).isEqualTo("sse_after_stop");
            assertThat(failed.receiptVerified()).isFalse();
            assertThat(failed.nativeStop()).isTrue();
        }
        assertThat(stream(THROUGH_DELTA + "data: }\n\n", "valid", false).reason()).isEqualTo("sse_parse");
        assertThat(stream(THROUGH_DELTA + "data: {\"type\":\"error\"}\n\n", "valid", false).reason())
                .isEqualTo("upstream_event");
        assertThat(stream(THROUGH_DELTA + "data: {\"type\":\"error\",\"type\":\"message_stop\"}\n\n", "valid", false)
                .reason()).isEqualTo("sse_parse");
        assertThat(stream(THROUGH_DELTA + "data: {\"type\":\"message_stop\"} {}\n\n", "valid", false).reason())
                .isEqualTo("sse_parse");
        assertThat(stream(THROUGH_DELTA + "event: ping\ndata: {\"type\":\"message_stop\"}\n\n", "valid", false)
                .reason()).isEqualTo("sse_type");
        assertThat(stream(THROUGH_DELTA + STOP + ": ok\n\n", "badReceipt", false).reason()).isEqualTo("receipt");
    }

    @Test void receiptAloneCannotEstablishProviderAffinity() throws Exception {
        var cache = new ProviderAffinity(true, System::nanoTime);
        var model = ChatResources.declare("x", List.of(new ChatResources.Declaration("x", null)), 32, 64, 60000).models().getFirst();
        var mapper = new tools.jackson.databind.ObjectMapper();
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.addHeader("X-XA-Session-Id", "session");
        for (String cause : List.of("missing", "invalidHost", "badReceipt", "noStop", "noReason", "noFlush", "valid")) {
            var choice = cache.select(model, "caller", request);
            assertThat(choice.preferred()).as(cause).isNull();
            String meta = cause.equals("missing") ? "{\"status\":200}" :
                    mapper.writeValueAsString(Map.of("status", 200, "hostKey", cause.equals("invalidHost") ? "/" : "机 A", "providerId", "p"));
            String events = "data: {\"type\":\"message_start\",\"message\":{\"type\":\"message\",\"content\":[]}}\n\n"
                    + "data: {\"type\":\"message_delta\",\"delta\":" +
                    (cause.equals("noReason") ? "{}" : "{\"stop_reason\":\"end_turn\"}") + "}\n\n"
                    + (cause.equals("noStop") ? "" : "data: {\"type\":\"message_stop\"}\n\n");
            var session = new Turn(cause, meta, events);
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
            assertThat(session.closed).isTrue();
        }
    }

    @Test void qualifiedNamesAreOpaqueModelIds() {
        String id = "google/models/gemini-flash-latest";
        var resources = ChatResources.declare(id, List.of(new ChatResources.Declaration(id, null)), 32, 64, 60000);
        assertThat(resources.models().getFirst().target()).isEqualTo(Map.of("model", List.of(id)));
        for (String bad : List.of("/x", "x/", "x//y", "x/.", "../x", ".", "a/../b", "x?y",
                "x#y", "x\ny", "x\\y", "a".repeat(129))) {
            assertThatThrownBy(() -> ChatResources.declare(bad, List.of(new ChatResources.Declaration(bad, null)), 32, 64, 60000))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void startupChecksOneBindingAndEachActualQueryWithoutPreparingAnRpcTask() {
        var resources = ChatResources.declare("a", List.of(
                new ChatResources.Declaration("a", List.of("alias")),
                new ChatResources.Declaration("b", null)), 17, 64, 60000);
        var config = new ChatScenarioConfiguration(resources);
        var targets = org.mockito.Mockito.mock(TargetPoolAdmissionService.class);
        var rpc = org.mockito.Mockito.mock(ServiceTaskRotation.class);
        var model = new TargetPoolAdmissionService.Dimension("model", "worker", "chat.models", true, true);
        var pool = new TargetPoolAdmissionService.TargetPool("chat-model-target", List.of(model), null);
        org.mockito.Mockito.when(targets.targetPoolForFunction("chat-workers", "worker.chat.model"))
                .thenReturn(Optional.of(pool));
        var channel = config.llmChannel(config.chatProject(), rpc, targets);
        assertThat(channel.model("alias")).isSameAs(channel.model("a"));
        org.mockito.Mockito.verify(targets).targetPoolForFunction("chat-workers", "worker.chat.model");
        for (var actual : resources.models())
            org.mockito.Mockito.verify(targets).normalizeQuery("chat-workers", actual.selector(null));
        org.mockito.Mockito.verify(targets).normalizeRefill("chat-workers", resources.refill());
        org.mockito.Mockito.verifyNoMoreInteractions(targets);
        org.mockito.Mockito.verify(rpc).bind(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(resources.channelId()), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(false), org.mockito.ArgumentMatchers.eq(java.time.Duration.ofHours(6)));
        org.mockito.Mockito.verifyNoMoreInteractions(rpc);

        org.mockito.Mockito.when(targets.normalizeRefill("chat-workers", resources.refill()))
                .thenThrow(new IllegalArgumentException("unavailable Pool"));
        assertThatIllegalArgumentException().isThrownBy(() -> config.llmChannel(config.chatProject(), rpc, targets))
                .withMessageContaining("refill").withMessageNotContaining("private1");
        org.mockito.Mockito.verifyNoMoreInteractions(rpc);
    }

    @Test void missingTargetMetadataCannotSilentlyDisableAffinity() {
        var resources = ChatResources.declare("x", List.of(new ChatResources.Declaration("x", null)),
                32, 64, 60000);
        var config = new ChatScenarioConfiguration(resources);
        var targets = org.mockito.Mockito.mock(TargetPoolAdmissionService.class);
        assertThatIllegalArgumentException().isThrownBy(() -> config.llmChannel(config.chatProject(), null, targets))
                .withMessageContaining("chat-workers").withMessageContaining("worker.chat.model")
                .withMessageContaining("chat-model-target");
    }

    @Test void catalogAndSelectionComeFromOneDeclaration() {
        var models = List.of(new ChatResources.Declaration("remote", null),
                new ChatResources.Declaration("local", null));
        var resources = ChatResources.declare("local", models, 32, 64, 60000);
        var channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, false);
        var controller = new ModelController(channel, org.mockito.Mockito.mock(com.xa.mass.server.user.UserDirectory.class), java.util.Optional.empty());
        var owner = caller("owner", List.of("chat.use"), List.of("chat"));
        assertThat(controller.catalog(owner).models()).containsExactly("remote", "local");
        assertThat(controller.catalog(owner).defaultModel()).isEqualTo("local");
        assertThat(channel.model("remote").selector(null).input()).isEqualTo(
                Map.of("model", List.of("remote"), "$order", Map.of("random", true)));
        assertThat(resources.refill()).extracting("count").containsExactly(32);
        assertThat(resources.refill().getFirst().target().query()).isEmpty();
        assertThatThrownBy(() -> controller.configuration(owner, null, new org.springframework.mock.web.MockHttpServletResponse())).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> controller.catalog(caller("other", List.of(), List.of("chat")))).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> controller.catalog(caller("other", List.of("chat.use"), List.of()))).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> ChatResources.declare("unknown", models, 32, 64, 60000)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChatResources.declare("local", List.of(models.getLast(), models.getLast()), 32, 64, 60000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ChatResources.declare("local", List.of(new ChatResources.Declaration("local", List.of("local"))), 32, 64, 60000))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void definitionLabelsOnlyEnrichAuthorizedModels(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) {
        var r = ChatResources.declare("",List.of(),32,64,60000);
        var users = org.mockito.Mockito.mock(com.xa.mass.server.user.UserDirectory.class);
        try (var pg = new com.xa.mass.worker.javase.LlmTestDatabase(root.resolve("definitions")); var defs = pg.definitions();
             var c = pg.consumption(defs,users)) {
            var channel = new ChatChannel(null,new ChatScenarioConfiguration(r).chatProject(),r,false,c);
            var reference = new ModelReference("""
                {"format":1,"date":"2026-12-01","models":{"maker/real":{"context":64000,"tools":true},"maker/private":{"context":512}}}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var api = new ModelController(channel,users,Optional::empty,Optional.of(defs),reference);
            var user = caller("1000",List.of("chat.use"),List.of("chat"));
            assertThat(api.catalog(user).models()).isEmpty();
            defs.change(com.xa.mass.worker.javase.SupplyDefinitions.Kind.MAKER,
                Map.of("revision",defs.read().revision(),"operation","create","id","maker","displayName","Maker"));
            for (String id : List.of("real","private"))
                defs.change(com.xa.mass.worker.javase.SupplyDefinitions.Kind.MODEL,Map.of("revision",defs.read().revision(),
                        "operation","create","id",id,"displayName",id+" name","modelProvider","maker",
                        "aliases",id.equals("real")?List.of("alias"):List.of()));
            defs.change(com.xa.mass.worker.javase.SupplyDefinitions.Kind.CHANNEL,Map.of("revision",defs.read().revision(),
                    "operation","create","id","channel","addressMode","host","authentication","none","displayName","name",
                    "modelMapping",Map.of("real","real","private","private")));
            com.xa.mass.worker.javase.PersonalTestAccess.assign(c, users,"1000","channel",List.of("real"));
            var input = new java.util.HashMap<String,Object>();
            input.put("revision",defs.read().revision());
            input.put("profileRevision",defs.read().profileRevision());
            input.put("document",Map.of("schemaVersion",1L,"models",List.of(Map.of("id","real","modelProvider","maker",
                "kind","chat","profile",Map.of("capabilities",Map.of("toolCalling",false))))));
            input.put("confirmation",defs.reviewLibrary(input).confirmation());
            defs.applyLibrary(input);
            var profiles = api.catalog(user).modelProfiles();
            assertThat(profiles).containsOnlyKeys("real");
            assertThat(profiles.get("real").specifications().contextWindow()).isEqualTo(64000);
            assertThat(profiles.get("real").capabilities().toolCalling()).isFalse();
            assertThat(api.catalog(user).modelDisplayNames()).containsOnly(entry("real","real name"));
            assertThat(api.catalog(user).providerDisplayNames()).containsOnly(entry("maker","Maker"));
            assertThat(channel.model("alias")).isSameAs(channel.model("real"));
        }
    }

    @Test void discoveryAndAliasShareAdmissionWithoutPreparingATask() {
        var declarations = List.of(new ChatResources.Declaration("real", List.of("desktop", "alt"), "maker"),
                new ChatResources.Declaration("secret", List.of("hidden"), "hidden-maker"),
                new ChatResources.Declaration("coding", List.of("coding-client")));
        var resources = ChatResources.declare("real", declarations, 32, 64, 60000);
        access = new com.xa.mass.worker.javase.PersonalTestAccess(auth,resources,"1000","real","coding");
        var channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, false, access.consumption);
        var catalog = new ModelController(channel, org.mockito.Mockito.mock(com.xa.mass.server.user.UserDirectory.class), java.util.Optional.empty());
        var user = caller("1000", List.of("chat.use"), List.of("chat"));
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        access.authenticate(request);
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        assertThat(channel.model("desktop")).isSameAs(channel.model("real"));
        assertThat(channel.model("Desktop")).isNull();
        assertThat(catalog.catalog(user).aliases()).doesNotContainKey("secret");
        assertThat(catalog.catalog(user).modelProviders()).isEqualTo(Map.of("real", "maker","coding","maker"));
        var page = catalog.models(user, request, response, 2, null, null);
        assertThat(page.data()).extracting(ModelController.ModelInfo::id).containsExactly("coding", "coding-client");
        assertThat(page.hasMore()).isTrue();
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(catalog.models(user, request, response, 1000, page.lastId(), null).lastId()).isEqualTo("alt");
        assertThat(catalog.models(user, request, response, 1, null, "alt").firstId()).isEqualTo("desktop");
        assertThatThrownBy(() -> catalog.models(user, request, response, 10, "hidden", null))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        var plain = catalog.models(user, request, response, 1000, null, null).data();
        request.addHeader("User-Agent", "claude-cli/1");
        request.addHeader("x-claude-code-session-id", "demo");
        assertThat(catalog.models(user, request, response, 1000, null, null).data()).isEqualTo(plain);
        for (String bad : List.of("real", "desktop", "secret", "bad name", "prefix/*", "x/../y"))
            assertThatThrownBy(() -> ChatResources.declare("real", List.of(declarations.getFirst(),
                    new ChatResources.Declaration("secret", List.of(bad))), 32, 64, 60000))
                    .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void aliasRewritesOnlyTheTopLevelTokenAndAccountsForActualUtf8Bytes() throws Exception {
        var resources = ChatResources.declare("real", List.of(new ChatResources.Declaration("real", List.of("a"))), 32, 64, 60000);
        var channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, false);
        var endpoint = new InferenceGateway(channel, null, new tools.jackson.databind.ObjectMapper(), CallObserver.NOOP);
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
                assertThat(endpoint.resolveBody(com.xa.mass.worker.javase.MessagesModelToken.readRequest(json),
                        json, bytes.length, "real", a)).isEqualTo(prefix + "\"real\"" + suffix);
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
                var concurrent = inputs.new Admission();
                try (concurrent) {
                    if (total==8) assertThatThrownBy(()->concurrent.read(other))
                            .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                                    e->assertThat(e.getReason()).isEqualTo("input_budget"));
                }
                int expanded = total == 8 ? 7 : 9;
                assertThatThrownBy(() -> a.resize(expanded))
                        .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                                e -> {
                                    assertThat(e.getStatusCode().value()).isEqualTo(total == 8 ? 429 : 413);
                                    if (total==8) assertThat(e.getReason()).isEqualTo("input_budget");
                                });
            }
            var whole = new org.springframework.mock.web.MockHttpServletRequest();
            whole.setContent(new byte[8]);
            try (var a = inputs.new Admission()) { assertThat(a.read(whole)).hasSize(8); }
        }
    }

    @Test void restrictedModelsAreEnforcedBeforeChannelPreparationIncludingForAdmins() throws Exception {
        var declarations = List.of(new ChatResources.Declaration("public", null),
                new ChatResources.Declaration("closed", List.of("hidden")),
                new ChatResources.Declaration("personal", null),
                new ChatResources.Declaration("coding", List.of("code-alias")));
        var resources = ChatResources.declare("public", declarations, 32, 64, 60000);
        access = new com.xa.mass.worker.javase.PersonalTestAccess(auth,resources,"1000","public","personal","coding");
        var tasks = org.mockito.Mockito.mock(ServiceTaskRotation.Channel.class);
        var channel = new ChatChannel(tasks, new ChatScenarioConfiguration(resources).chatProject(), resources, false, access.consumption);
        var catalog = new ModelController(channel, org.mockito.Mockito.mock(com.xa.mass.server.user.UserDirectory.class), java.util.Optional.empty());
        var owner = caller("1000", List.of("chat.use", "runtime.view"), List.of("chat"));
        var other = com.xa.mass.server.task.access.TaskCaller.fromDirectory(
                new com.xa.mass.server.user.UserDirectory.User("accept4", "Test", "admin", List.of()),
                new com.xa.mass.server.user.UserDirectory.Role("admin", "Admin", List.of("chat.use", "runtime.view","projects.manage"),
                        "all", "all", "/chat"));
        assertThat(catalog.catalog(owner).models()).containsExactlyInAnyOrder("public", "personal", "coding");
        assertThat(catalog.catalog(owner).playgroundModels()).containsExactlyInAnyOrder("public", "personal", "coding");
        assertThat(catalog.catalog(other).models()).containsExactlyInAnyOrder("public","personal","coding");
        var mapper = new tools.jackson.databind.ObjectMapper();
        var configResponse = new org.springframework.mock.web.MockHttpServletResponse();
        assertThat(mapper.writeValueAsString(catalog.configuration(other, null, configResponse)))
                .doesNotContain("1000", "allowedUserIds", "builtInSupply");
        org.mockito.Mockito.when(tasks.observe()).thenReturn(new ServiceTaskRotation.Lifecycle(true, 21600000L,
                resources.channelId(), "NOT_CREATED", null, null, null, 0, null, 0, null, null, null, null, null, 1));
        assertThat(catalog.configuration(owner, "lifecycle", configResponse).lifecycle().state()).isEqualTo("NOT_CREATED");
        assertThat(configResponse.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThatThrownBy(() -> catalog.configuration(caller("1000", List.of("chat.use"), List.of("chat")),
                "lifecycle", configResponse)).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> catalog.configuration(owner, "supply,lifecycle", configResponse)).isInstanceOf(ServerException.class);
        org.mockito.Mockito.verify(tasks).observe();
        org.mockito.Mockito.verifyNoMoreInteractions(tasks);
        assertThatThrownBy(() -> catalog.configuration(owner, "supply", configResponse)).isInstanceOf(ServerException.class);
        for (String role : List.of("llm-admin", "member", "admin")) {
            var caller = com.xa.mass.server.task.access.TaskCaller.fromDirectory(
                    new com.xa.mass.server.user.UserDirectory.User("reader", "Test", role, List.of("chat")),
                    new com.xa.mass.server.user.UserDirectory.Role(role, "Test", role.equals("admin")
                            ? List.of("chat.use") : List.of("chat.use", "runtime.view"), "own", "assigned", "/llm"));
            assertThatThrownBy(() -> catalog.configuration(caller, "supply", configResponse)).isInstanceOf(ServerException.class);
        }
        assertThat(resources.refill()).isEqualTo(ChatResources.declare("public", declarations.subList(0, 1),
                32, 64, 60000).refill());
        var endpoint = new MessagesController(new InferenceGateway(channel, null, mapper, CallObserver.NOOP));
        for (String id : List.of("unknown", "closed", "hidden", "personal")) {
            var request = new org.springframework.mock.web.MockHttpServletRequest();
            access.authenticate(request);
            request.setContent(mapper.writeValueAsBytes(Map.of("model", id, "messages", List.of(), "max_tokens", 4)));
            var response = new org.springframework.mock.web.MockHttpServletResponse();
            if (id.equals("personal")) {
                request.addHeader("User-Agent", "claude-cli/2");
                request.addHeader("x-claude-code-session-id", "test");
            }
            endpoint.messages(id.equals("personal") ? other : owner, request, response);
            assertThat(response.getStatus()).isEqualTo(List.of("unknown","closed","hidden").contains(id) ? 400 : 403);
        }
    }

    private static com.xa.mass.server.task.access.TaskCaller caller(String id, List<String> permissions, List<String> projects) {
        return com.xa.mass.server.task.access.TaskCaller.fromDirectory(
                new com.xa.mass.server.user.UserDirectory.User(id, id, "member", projects),
                new com.xa.mass.server.user.UserDirectory.Role("member", "Operator", permissions, "own", "assigned", "/chat"));
    }

    @Test void reviewedBearerCannotSelectAnotherKeyOrSubmitAgainstChangedAccess() throws Exception {
        var resources = ChatResources.declare("actual", List.of(new ChatResources.Declaration("actual", null)),
                32, 64, 1024, 2048, 60000, ChatResources.DEFAULT_CHANNEL, false);
        access = new com.xa.mass.worker.javase.PersonalTestAccess(auth, resources, "1001", "actual");
        var c = access.consumption;
        var caller = caller("1001", List.of("chat.use"), List.of("chat"));
        var channel = new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, false, c);
        var executions = org.mockito.Mockito.mock(TaskRpcStreamService.class);
        var mapper = new tools.jackson.databind.ObjectMapper();
        var gateway = new InferenceGateway(channel, executions, mapper, CallObserver.NOOP);
        var key = c.keyAccess("1001").getFirst().key().keyId();
        var authorization = c.access("1001").authorization();
        for (String reason : List.of("key_mismatch", "duplicate", "partial", "authorization_changed", "channel_changed")) {
            var request = new org.springframework.mock.web.MockHttpServletRequest();
            access.authenticate(request);
            request.addHeader("X-XA-Expected-Key-Id", reason.equals("key_mismatch") ? "another" : key);
            request.addHeader("X-XA-Expected-Channel", reason.equals("channel_changed") ? "other" : "fixture");
            if (!reason.equals("partial"))
                request.addHeader("X-XA-Expected-Authorization", reason.equals("authorization_changed") ? "stale" : authorization);
            if (reason.equals("duplicate")) request.addHeader("X-XA-Expected-Key-Id", key);
            request.setContent(mapper.writeValueAsBytes(Map.of("model","actual","messages",List.of(),"max_tokens",4)));
            var response = new org.springframework.mock.web.MockHttpServletResponse();
            new MessagesController(gateway).messages(caller,request,response);
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(response.getHeader("X-XA-Access-Reason")).isEqualTo(
                    reason.equals("partial") || reason.equals("duplicate") ? "invalid_expectation" : reason);
            if (reason.equals("key_mismatch")) {
                var other = new org.springframework.mock.web.MockHttpServletResponse();
                new ResponsesController(gateway).responses(caller,request,other);
                assertThat(other.getHeader("X-XA-Access-Reason")).isEqualTo("key_mismatch");
            }
        }
        org.mockito.Mockito.verifyNoInteractions(executions);
        assertThat(c.keyAccess("1001").getFirst().spend().activeCalls()).isZero();
    }

    @Test void disabledUsageRefusesChargingBeforeExecutionAndKeepsInternalCausesPrivate() throws Exception {
        var resources = ChatResources.declare("actual",List.of(new ChatResources.Declaration("actual",null)),
                32,64,1024,2048,60000,ChatResources.DEFAULT_CHANNEL,false);
        access = new com.xa.mass.worker.javase.PersonalTestAccess(auth,resources,"1001","actual");
        var c=access.consumption;
        var group=c.policy().groups().getFirst();
        var draft=new java.util.HashMap<String,Object>();
        draft.put("revision",c.policy().revision());
        draft.put("definitionRevision",c.policy().definitionRevision());
        draft.put("group",Map.of("id","lab","name","Lab","description","","enabled",true,
                "revision",group.revision(),"recommended",false,"chargeCredits",true,"defaults",Map.of(),
                "channels",Map.of("fixture",Map.of("scope","selected","models",List.of("actual")))));
        draft.put("confirmation",c.change(draft,false).confirmation());
        c.change(draft,true);
        var user=caller("1001",List.of("chat.use"),List.of("chat"));
        var channel=new ChatChannel(null,new ChatScenarioConfiguration(resources).chatProject(),resources,false,c);
        var executions=org.mockito.Mockito.mock(TaskRpcStreamService.class);
        var mapper=new tools.jackson.databind.ObjectMapper();
        var endpoint=new MessagesController(new InferenceGateway(channel,executions,mapper,CallObserver.NOOP));
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        access.authenticate(request);
        request.setContent(mapper.writeValueAsBytes(Map.of("model","actual","messages",List.of(),"max_tokens",4)));
        var response=new org.springframework.mock.web.MockHttpServletResponse();
        endpoint.messages(user,request,response);
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("X-XA-Access-Reason")).isEqualTo("settlement_unavailable");
        assertThat(c.keyAccess("1001").getFirst().spend().activeCalls()).isZero();
        org.mockito.Mockito.verifyNoInteractions(executions);
        for (var reason : Settlement.UNAVAILABLE) {
            var blocked=new org.springframework.mock.web.MockHttpServletResponse();
            var output=new MessagesResponse(blocked,mapper);
            var memory=new InMemoryCallObserver();
            output.observation=new MessageObservation(memory,"1001");
            output.refuse(503,reason);
            output.observation.finish(503);
            assertThat(blocked.getHeader("X-XA-Access-Reason")).isEqualTo("settlement_unavailable");
            assertThat(blocked.getContentAsString()).doesNotContain(reason);
            var entry=memory.history("1001").entries().getFirst();
            assertThat(UsageController.project(entry,true,UsageController.Visibility.INSTANCE).reason()).isEqualTo(reason);
            if (reason.startsWith("writer") || reason.startsWith("settlement") || reason.startsWith("runtime"))
                assertThat(UsageController.project(entry,false,UsageController.Visibility.PERSONAL).reason())
                        .isEqualTo("settlement_unavailable");
        }
    }

    @Test void observationDoesNotControlExecutionOrWriterCleanup() throws Exception {
        var mapper = new tools.jackson.databind.ObjectMapper();
        var declaration = List.of(new ChatResources.Declaration("actual", List.of("alias")),
                new ChatResources.Declaration("secret", null));
        var resources = ChatResources.declare("actual", declaration, 32, 64, 60000);
        access = new com.xa.mass.worker.javase.PersonalTestAccess(auth,resources,"1001","actual");
        var user = caller("1001", List.of("chat.use"), List.of("chat"));
        var faulty = new CallObserver() {
            public void onStarted(String id, long at) { throw new IllegalStateException(); }
            public void onFinished(Finished call) { throw new IllegalStateException(); }
        };
        var real = new InMemoryCallObserver();
        var expected = new java.util.HashMap<String, String>();
        for (var observer : List.of(CallObserver.NOOP, real, faulty)) {
            var actual = new java.util.HashMap<String, String>();
            var live = org.mockito.Mockito.spy(new ChatChannel(null, new ChatScenarioConfiguration(resources).chatProject(), resources, true, access.consumption));
            var use = org.mockito.Mockito.mock(ServiceTaskRotation.Use.class);
            org.mockito.Mockito.when(use.taskId()).thenReturn("task");
            org.mockito.Mockito.doReturn(use).when(live).acquire();
            var executions = org.mockito.Mockito.mock(TaskRpcStreamService.class);
            var endpoint = new MessagesController(new InferenceGateway(live, executions, mapper, observer));
            for (String cause : List.of("deny", "input", "oversize", "quota", "deadline", "cancelled",
                    "upstream", "sseError", "receipt", "write", "json", "sse")) {
                var request = new org.springframework.mock.web.MockHttpServletRequest();
                access.authenticate(request);
                boolean stream = !cause.equals("json");
                request.setContent(switch (cause) {
                    case "input" -> new byte[]{'{'};
                    case "oversize" -> new byte[ChatResources.DEFAULT_REQUEST_BYTES + 1];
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
                var opened = new java.util.concurrent.atomic.AtomicReference<Turn>();
                org.mockito.Mockito.clearInvocations(use);
                org.mockito.Mockito.doAnswer(inv -> {
                    if (opened.get() != null) assertThat(opened.get().closed).isTrue();
                    return null;
                }).when(use).close();
                org.mockito.Mockito.reset(executions);
                org.mockito.Mockito.doAnswer(inv -> {
                    if (cause.equals("quota")) throw new ServerException(
                            ServerErrorCode.STREAM_CAPACITY_EXCEEDED, "stream.register", null, null);
                    inv.<java.util.function.Supplier<TaskRpcStreamService.PrivateInput>>getArgument(6).get().close();
                    String meta = mapper.writeValueAsString(Map.of("status", cause.equals("upstream") ? 429 : 200,
                            "hostKey", "host", "providerId", "p"));
                    String message = "{\"type\":\"message\",\"content\":[],\"model\":\"actual\","
                            + "\"usage\":{\"input_tokens\":3,\"output_tokens\":1},\"stop_reason\":\"end_turn\"}";
                    String body = !stream ? message : "data: {\"type\":\"message_start\",\"message\":" + message + "}\n\n"
                            + "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"x\"}}\n\n"
                            + (cause.equals("sseError") ? "data: {\"type\":\"error\"}\n\n" :
                            "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":4},\"delta\":{\"stop_reason\":\"end_turn\"}}\n\n"
                            + "data: {\"type\":\"message_stop\"}\n\n");
                    if (cause.equals("deadline") || cause.equals("cancelled")) meta = null;
                    var turn = new Turn(cause, meta, cause.equals("upstream") ? "" : body);
                    inv.<java.util.function.Consumer<String>>getArgument(7).accept(turn.messageId());
                    opened.set(turn);
                    return turn;
                }).when(executions).submit(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
                if (cause.equals("write"))
                    assertThatThrownBy(() -> endpoint.messages(user, request, response)).isInstanceOf(java.io.UncheckedIOException.class);
                else endpoint.messages(user, request, response);
                if (opened.get() != null) assertThat(opened.get().closed).isTrue();
                if (cause.equals("quota")) {
                    assertThat(response.getHeader("X-XA-Access-Reason")).isEqualTo("session_limit");
                    if (observer==real) assertThat(real.history("1001").entries().getLast().call().reason())
                            .isEqualTo("session_limit");
                }
                org.mockito.Mockito.verify(use, org.mockito.Mockito.times(
                        opened.get() != null || cause.equals("quota") ? 1 : 0)).close();
                actual.put(cause, response.getStatus() + ":" + response.getContentAsString());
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

}
