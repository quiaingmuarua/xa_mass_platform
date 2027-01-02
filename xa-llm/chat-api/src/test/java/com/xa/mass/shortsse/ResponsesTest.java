package com.xa.mass.shortsse;

import com.xa.mass.server.task.call.TaskRpcStreamService;
import com.xa.mass.worker.javase.Consumption;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.*;

class ResponsesTest {
    private static final String START = """
            data: {"type":"response.created","sequence_number":0,"response":{"id":"r","status":"in_progress"}}

            data: {"type":"response.output_item.added","sequence_number":1,"output_index":0,"item":{"type":"message","id":"m"}}

            data: {"type":"response.output_text.delta","sequence_number":2,"output_index":0,"item_id":"m","delta":"已读取"}

            data: {"type":"response.output_item.done","sequence_number":3,"output_index":0,"item":{"type":"message","id":"m"}}

            """;
    private static final String TOOL = """
            event: response.output_item.added
            data: {"type":"response.output_item.added","sequence_number":4,"output_index":1,"item":{"type":"custom_tool_call","id":"t","call_id":"patch"}}

            data: {"type":"response.custom_tool_call_input.delta","sequence_number":5,"output_index":1,"item_id":"t","delta":"写入🔥"}

            data: {"type":"response.output_item.done","sequence_number":6,"output_index":1,"item":{"type":"custom_tool_call","id":"t","call_id":"patch","input":"写入🔥"}}

            """;
    private static final String STOP = """
            data: {"type":"response.completed","sequence_number":7,"response":{"id":"r","model":"reported","status":"completed","output":[{"type":"message","id":"m"},{"type":"custom_tool_call","id":"t","call_id":"patch","input":"写入🔥"}],"usage":{"input_tokens":120,"input_tokens_details":{"cached_tokens":40,"cache_write_tokens":10},"output_tokens":70,"output_tokens_details":{"reasoning_tokens":60},"total_tokens":190}}}

            """;
    private static final String DONE = "data: [DONE]\n\n";
    private static final String META = """
            {"status":200,"hostKey":"alpha","providerId":"one","upstreamRequestModel":"remote"}
            """;
    private final ChatResources.Model model = ChatResources.declare("m",
            List.of(new ChatResources.Declaration("m", null)), 32, 64, 60000).models().getFirst();
    private final ProviderAffinity affinity = new ProviderAffinity(true, System::nanoTime);
    private final ResponsesOutput.Budget budget = new ResponsesOutput.Budget(32768);
    private final MockHttpServletRequest request = new MockHttpServletRequest();

    private CallObserver.Finished stream(String data, boolean badReceipt, boolean success) throws Exception {
        var response = new MockHttpServletResponse();
        var output = new ResponsesOutput(response, new ObjectMapper(), budget);
        var calls = new ArrayList<CallObserver.Finished>();
        var observation = new MessageObservation(new CallObserver() {
            @Override public void onFinished(Finished call) { calls.add(call); }
        }, "1001");
        observation.model = "m";
        observation.keyId = "key-1001";
        observation.entrypoint = "responses";
        observation.submitted = observation.streaming = true;
        output.observation = observation;
        var turn = new TaskRpcStreamService.Execution() {
            public String messageId() { return "msg"; }
            public String boundWorker() { return "w"; }
            public void close() {}
            public void cancel() {}
            public TaskRpcStreamService.Completion consume(TaskRpcStreamService.ConsumerAction action) throws IOException, InterruptedException {
                action.accept(1, META);
                int seq = 1;
                for (int i=0; i<data.length(); i+=7)
                    action.accept(++seq, data.substring(i, Math.min(data.length(), i+7)));
                assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("已读取")
                        .doesNotContain("patch", "写入", "response.completed");
                if (badReceipt) throw new TaskRpcStreamService.Failure("receipt");
                return new TaskRpcStreamService.Completion(seq, data.length(), "a".repeat(64), boundWorker());
            }
        };
        output.write(turn, true, affinity.select(model, "member|key|q", request, true), false);
        observation.finish(response.getStatus());
        var delivered = response.getContentAsString(StandardCharsets.UTF_8);
        if (success) assertThat(delivered).isEqualTo(data.replace("\r\n", "\n").replace(DONE, ""));
        else assertThat(delivered).contains("event: error").doesNotContain("patch", "写入", "response.completed", "secret-text");
        assertThat(budget.used()).isZero();
        assertThat(calls).hasSize(1);
        assertThat(calls.getFirst().terminalWritten()).isEqualTo(success);
        return calls.getFirst();
    }

    private static UsagePricing.Decision bill(CallObserver.Finished call) {
        return UsagePricing.decision(call, new UsagePricing.Price(1, new UsagePricing.Rates("1","3","0.5","2")),
                new Consumption.Terms(UUID.randomUUID(),"g","group",10000,true,4), true);
    }

    @Test void releasesOnlyAfterReceiptAndDoesNotChargeReasoningTwice() throws Exception {
        var call = stream((START+TOOL+STOP).replace("\n","\r\n"), false, true);
        assertThat(call.tokens()).isEqualTo(new CallObserver.Tokens(70L,70L,40L,10L));
        assertThat(call.outcome()).isEqualTo(CallObserver.Outcome.completed);
        assertThat(call.upstreamRequestModel()).isEqualTo("remote");
        assertThat(call.upstreamModel()).isEqualTo("reported");
        assertThat(call.firstTextNanos()).isNotNull();
        assertThat(bill(call).debit()).isEqualByComparingTo("3200000000000");
        var ds = stream(START+TOOL+STOP.replace(",\"cache_write_tokens\":10",""), false, true);
        assertThat(ds.tokens()).isEqualTo(new CallObserver.Tokens(80L,70L,40L,null));
        assertThat(bill(ds).standard().status()).isEqualTo(UsagePricing.Status.estimated);
    }

    @Test void rejectsAmbiguousUsageWithoutUndoingVerifiedDelivery() throws Exception {
        for (var stop : List.of(STOP.replace(":40",":-1"), STOP.replace(":40",":121"),
                STOP.replace(":70",":9007199254740992"), STOP.replace(":60",":71"),
                STOP.replace(":190",":189"), STOP.replace(":10}",":0,\"cache_write_tokens_details\":{\"ttl_30m_tokens\":1}}"), STOP.replace(":10}",":10,\"cache_write_tokens_details\":{\"ttl_30m_tokens\":10}}"))) {
            var bill = bill(stream(START+TOOL+stop, false, true));
            assertThat(bill.status()).isEqualTo("unbillable");
            assertThat(bill.debit()).isZero();
        }
    }

    @Test void optionalTransportTrailerNeverCompletesOrDuplicatesAnExecution() throws Exception {
        var data = START + TOOL + STOP;
        var original = stream(data, false, true);
        var call = stream((data + DONE).replace("\n", "\r\n"), false, true);
        assertThat(call.tokens()).isEqualTo(original.tokens());
        assertThat(bill(call).debit()).isEqualByComparingTo(bill(original).debit()).isPositive();
        assertThat(bill(stream(data + DONE, true, false)).debit()).isZero();
        for (String tail : List.of(DONE, DONE + STOP, STOP + DONE + DONE, STOP + DONE + START,
                STOP + "event: error\n" + DONE, STOP + "data: [DONE]\n", STOP + "data: [DONE]x\n\n")) {
            assertThat(bill(stream(START + TOOL + tail, false, false)).debit()).isZero();
        }
    }

    @Test void missingOrCorruptTailNeverCommitsAToolOrEstablishesAffinity() throws Exception {
        request.addHeader("thread-id","abc");
        for (var data : List.of(START+TOOL, START+TOOL+STOP.stripTrailing(), START+TOOL+STOP+STOP,
                START+TOOL+STOP.replace("\"id\":\"t\"","\"id\":\"t\",\"status\":\"incomplete\""),
                START+TOOL+STOP.replace("\"r\"","\"different\""), START+TOOL+STOP.replace(":7",":8"),
                START+TOOL.replace("\"patch\"","\"other\"")+STOP, START+TOOL+STOP.replace("completed","incomplete"),
                START+TOOL+STOP.replace("completed","failed"), START+TOOL+"data: {\"type\":\"error\",\"message\":\"secret-text\"}\n\n",
                START+TOOL+"data: "+"x".repeat(32768))) {
            assertThat(bill(stream(data, false, false)).debit()).isZero();
        }
        assertThat(bill(stream(START+TOOL+STOP, true, false)).debit()).isZero();
        assertThat(affinity.select(model,"member|key|q",request,true).preferred()).isNull();
    }

    @Test void passesNativeReasoningContentPartsWithoutReportingAssistantText() throws Exception {
        var http = new MockHttpServletResponse();
        var output = new ResponsesOutput(http, new ObjectMapper(), new ResponsesOutput.Budget(4096));
        var calls = new ArrayList<CallObserver.Finished>();
        output.observation = new MessageObservation(new CallObserver() {
            @Override public void onFinished(Finished call) { calls.add(call); }
        }, "member");
        var prefix = START.substring(0, START.indexOf("\n\n") + 2);
        var events = prefix + """
                data: {"type":"response.output_item.added","sequence_number":1,"output_index":0,"item":{"id":"rs","type":"reasoning"}}

                data: {"type":"response.content_part.added","sequence_number":2,"output_index":0,"item_id":"rs","part":{"type":"reasoning_text","text":""}}

                data: {"type":"response.reasoning_text.delta","sequence_number":3,"output_index":0,"item_id":"rs","delta":"checking"}

                """;
        output.consume(events);
        assertThat(http.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(events);
        output.observation.finish(200);
        assertThat(calls.getFirst().firstTextNanos()).isNull();
    }

    @Test void preservesOverlappingToolCallsInOrderWithEncryptedReasoning() throws Exception {
        var tail = """
                data: {"type":"response.output_item.added","sequence_number":4,"output_index":1,"item":{"type":"reasoning","id":"plan"}}

                data: {"type":"response.output_item.done","sequence_number":5,"output_index":1,"item":{"type":"reasoning","id":"plan","encrypted_content":"opaque"}}

                data: {"type":"response.output_item.added","sequence_number":6,"output_index":2,"item":{"type":"function_call","id":"a","call_id":"first"}}

                data: {"type":"response.output_item.added","sequence_number":7,"output_index":3,"item":{"type":"tool_search_call","id":"b","call_id":"second","execution":"client"}}

                data: {"type":"response.output_item.done","sequence_number":8,"output_index":3,"item":{"type":"tool_search_call","id":"b","call_id":"second","execution":"client"}}

                data: {"type":"response.output_item.done","sequence_number":9,"output_index":2,"item":{"type":"function_call","id":"a","call_id":"first","arguments":"{}"}}

                data: {"type":"response.completed","sequence_number":10,"response":{"id":"r","status":"completed","output":[{"type":"message","id":"m"},{"type":"reasoning","id":"plan","encrypted_content":"opaque"},{"type":"function_call","id":"a","call_id":"first","arguments":"{}"},{"type":"tool_search_call","id":"b","call_id":"second","execution":"client"}]}}

                """;
        assertThat(bill(stream(START+tail, false, true)).status()).isEqualTo("unbillable");
        stream(START+tail.replace("second", "first"), false, false);
    }

    @Test void onlyVerifiedResponsesCommitPersonalSpendAndWalletOnce(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)
            throws Exception {
        var facts = List.of(stream(START+TOOL+STOP, false, true), stream(START+TOOL+STOP, true, false),
                stream(START+TOOL+STOP.replace(":40",":150"),false,true));
        try (var db = com.xa.mass.server.assembly.controlplane.PgFixture.open(root)) {
            var wallet = new com.xa.mass.server.credits.PlatformWallet(db);
            wallet.adjust("1001","1000",new com.xa.mass.server.credits.PlatformWallet.Adjustment(
                    UUID.randomUUID().toString(),"topup","1","test",null));
            var ledger = new UsageDatabase(db,wallet);
            ledger.start(1L);
            try (var c = com.xa.mass.server.assembly.controlplane.PgFixture.maintenance(root); var sql = c.createStatement()) {
                sql.execute("""
                        INSERT INTO llm.personal_keys(id,user_id,credential_hash,name,revision,created_at)
                        VALUES ('key-1001','1001',repeat('a',64),'Responses',1,'2026-01-01T00:00:00Z')
                        """);
                sql.execute("INSERT INTO llm.key_spend(key_id,user_id,tracking_since) VALUES ('key-1001','1001',0)");
                var price = new UsagePricing.Price(1,new UsagePricing.Rates("1","3","0.5","2"));
                var terms = new Consumption.Terms(UUID.randomUUID(),"g","paid",5000,true,4);
                var rows = facts.stream().map(call -> new UsageStore.Item(UUID.randomUUID().toString(),call,price,terms,
                        UsagePricing.decision(call,price,terms,true),true)).toList();
                ledger.append(rows,1L,null,null);
                ledger.append(rows,2L,null,null);
                assertThat(UsageDatabase.number(sql,"SELECT count(*) FROM llm.usage_calls WHERE entrypoint='responses'"))
                        .isEqualTo(3);
                assertThat(UsageDatabase.number(sql,"SELECT total_debited FROM llm.key_spend WHERE key_id='key-1001'"))
                        .isEqualTo(1_600_000_000_000L);
                // This test calls the transaction directly, without the writer's in-memory publication.
                assertThat(UsageDatabase.number(sql,"SELECT balance FROM platform.credit_accounts WHERE user_id='1001'"))
                        .isEqualTo(9_998_400_000_000_000L);
                assertThat(new com.xa.mass.server.credits.PlatformWallet(db).balance("1001").availablePoints())
                        .isEqualTo("0.99984");
            }
        }
    }

    @Test void earlySnapshotsCannotBypassTheToolBarrierOrEchoAnError() {
        for (var extra : List.of("\"output\":[{\"type\":\"function_call\",\"call_id\":\"patch\"}]",
                "\"error\":{\"message\":\"secret-text\"}")) {
            var client = new MockHttpServletResponse();
            var out = new ResponsesOutput(client, new ObjectMapper(), new ResponsesOutput.Budget(4096));
            assertThatThrownBy(() -> out.consume(START.replace("\"status\":", extra + ",\"status\":")))
                    .hasMessage("sse_order");
            assertThat(client.getContentAsByteArray()).isEmpty();
        }
    }

    @Test void sharedByteBudgetAlsoChargesIncompleteRecordsAndUnicode() throws Exception {
        var shared = new ResponsesOutput.Budget(9);
        var a = new ResponsesOutput(new MockHttpServletResponse(),new ObjectMapper(),shared);
        var b = new ResponsesOutput(new MockHttpServletResponse(),new ObjectMapper(),shared);
        a.consume("中文");
        assertThat(shared.used()).isEqualTo(6);
        assertThatThrownBy(() -> b.consume("🔥")).hasMessage("sse_limit");
        a.release();
        b.release();
        assertThat(shared.used()).isZero();
        assertThatThrownBy(() -> a.charge(ResponsesOutput.PER_CALL + 1)).hasMessage("sse_limit");
    }

    @Test void usesThreadBeforeSessionAndKeepsCredentialsAndProtocolsSeparate() throws Exception {
        request.addHeader("session-id","session");
        request.addHeader("thread-id","thread");
        stream(START+TOOL+STOP, false, true);
        request.removeHeader("session-id");
        assertThat(affinity.select(model,"member|key|q",request,true).preferred()).isNotNull();
        assertThat(affinity.select(model,"member|other|q",request,true).preferred()).isNull();
        assertThat(affinity.select(model,"other|key|q",request,true).preferred()).isNull();
        request.removeHeader("thread-id");
        request.addHeader("X-XA-Session-Id","thread");
        var a = affinity.select(model,"member|key|q",request,true);
        assertThat(a.preferred()).isNull();
        a.delivered(new ProviderAffinity.Provider("h","p"));
        assertThat(affinity.select(model,"member|key|q",request,false).preferred()).isNull();
        request.addHeader("thread-id","thread");
        request.addHeader("thread-id","other");
        assertThatThrownBy(() -> affinity.select(model,"member|key|q",request,true))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
}
