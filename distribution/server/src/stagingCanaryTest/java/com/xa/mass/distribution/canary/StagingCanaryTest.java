package com.xa.mass.distribution.canary;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.xa.mass.client.BatchChecks;
import com.xa.mass.client.CsvExport;
import com.xa.mass.client.Rpc;
import com.xa.mass.client.RuntimeClient;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.xa.mass.distribution.canary.CanaryData.*;
import static org.junit.jupiter.api.Assertions.*;

class StagingCanaryTest {
    private static final String PROJECT = "default";
    private static final String GROUP = "persistent-workers";
    private static final String OWNER = "canary";
    private static final String TASK = "rpc-known";
    private static final String NUMBER = "+8613800000001";
    private static final String KEY = "secret-fixture-key";
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final StagingCanary.Config CONFIG = new StagingCanary.Config(PROJECT, OWNER, GROUP,
            "extension.worker.string.md5", "worker.any", "app-checks/v1");

    @Test void deploymentSuppliesTheProjectAndTheCallerCannotOverrideIt(@TempDir Path directory) throws Exception {
        var deployed = Files.readString(Path.of("staging-canary.properties"));
        var missingProject = directory.resolve("missing-project.properties");
        Files.writeString(missingProject, deployed.replaceAll("(?m)^rpcProject=.*$", ""));
        assertThrows(VerdictFailure.class, () -> StagingCanary.Config.read(missingProject));
        assertFalse(StagingCanary.Config.read(Path.of("staging-canary.properties")).rpcProject().isBlank());
        assertEquals(new StagingCanary.Options(1000,100,3,950,190), StagingCanary.Options.from(Map.of()));
        assertThrows(VerdictFailure.class, () -> StagingCanary.Options.from(Map.of("rpc-items","101")));
        assertThrows(VerdictFailure.class, () -> StagingCanary.Options.arguments(new String[]{"--rpc-project","default"}));
    }

    @Test void hourlyPairBalancesBothTargetsIndependentlyOfAvailableWorkers() {
        var order = new HashSet<RegistrationCanary.Target>();
        var cn = new RegistrationCanary.Target("CN","wifi");
        var us = new RegistrationCanary.Target("US","5g");
        for (int hour = 0; hour < 48; hour += 2) {
            var t = NOW.plusSeconds(3600L * hour);
            var first = RegistrationCanary.hourlyTarget(t);
            assertEquals(Set.of(cn, us), Set.of(first, RegistrationCanary.hourlyTarget(t.plusSeconds(3600))));
            assertEquals(first, RegistrationCanary.hourlyTarget(t.plusSeconds(3599)));
            order.add(first);
        }
        assertEquals(Set.of(cn, us), order);
    }

    @Test void cohortRequiresBothDimensionsAndLiveNegativeWitness() {
        var workers = List.of(worker("yes","US","5g"), worker("one","US","wifi"), worker("two","CN","5g"));
        var target = new RegistrationCanary.Target("US","5g");
        var cohort = RegistrationCanary.cohort(new StagingCanary.Fleet(workers,Set.of("yes","one"),Map.of()),target);
        assertEquals(Set.of("yes"), cohort.allowed());
        assertEquals(Set.of("one","two"), cohort.decoys());
        for (String only : List.of("yes","two"))
            assertThrows(VerdictFailure.class, () -> RegistrationCanary.cohort(new StagingCanary.Fleet(workers,Set.of(only),Map.of()),target));
    }
    private static Map<?,?> worker(String id, String country, String network) {
        return Map.of("workerId",id,"workerGroupId",StagingCanary.GROUP,
                "workerProperties", Map.of("country",country,"networkType",network));
    }

    @Test void downgradeToAnyStopsAtCreatedDescriptorBeforeImportOrApproval() throws Exception {
        try (var server = new Endpoint(""); var client = new RuntimeClient(server.uri(), KEY)) {
            var selector = Map.of("executorName", "worker.staging.batch-target", "input", Map.of());
            var refill = List.of(Map.of("poolName", "staging-batch-target", "target", Map.of(), "count", 1));
            var execution = Map.of("eventCode", "extension.worker.app.registration.check", "seedsPerItem", 1,
                    "workerSelector", selector, "refill", refill);
            var dimensions = List.of("country", "networkType").stream()
                    .map(name -> Map.of("name", name, "propertyKey", name, "source", "worker")).toList();
            var check = Map.of("checkId", RegistrationCanary.CHECK, "label", "Registration", "checkType", "simulated-registration-v1",
                    "workerGroupId", StagingCanary.GROUP, "unitPrice", 1, "execution", execution, "targetDimensions", dimensions);
            server.server.createContext("/api/v1/batch-checks/catalog", exchange ->
                    Endpoint.reply(exchange, 200, Map.of("projectId", "batch-checks", "checks", List.of(check))));
            String id = "registration-task";
            server.server.createContext("/api/v1/batch-checks/tasks", exchange -> {
                if (!exchange.getRequestURI().getPath().equals("/api/v1/batch-checks/tasks")) server.unexpected.add("batch mutation");
                Endpoint.reply(exchange, 201, Map.of("taskId", id));
            });
            var target = RegistrationCanary.hourlyTarget(NOW).filter();
            var metadata = Map.of("workerTarget", JSON.toJson(target), "workerSelector",
                    JSON.toJson(Map.of("executorName", "worker.any", "input", Map.of())));
            var frozen = Map.of("refill", List.of(Map.of("poolName", "staging-batch-target", "target", target, "count", 1)),
                    "metadata", metadata);
            server.server.createContext("/api/v1/projects/batch-checks/tasks/" + id,
                    exchange -> Endpoint.reply(exchange, 200, Map.of("task", frozen)));
            var fleet = new StagingCanary.Fleet(List.of(worker("a", "US", "5g"), worker("b", "CN", "wifi")),
                    Set.of("a", "b"), Map.of());
            var canary = new StagingCanary();
            var failure = assertThrows(VerdictFailure.class,
                    () -> new RegistrationCanary(client, canary).run(CONFIG, 2, NOW, fleet));
            assertEquals("Frozen registration route differs from the requested Worker target", failure.getMessage());
            assertEquals("batch-contract", canary.report.get("phase"));
            assertEquals("batch-create", canary.report.get("lastCompletedPhase"));
            assertTrue(server.unexpected.isEmpty(), server.unexpected.toString());
        }
    }

    @Test void oneMissingIdFailsTheWholeResultBatch() throws Exception {
        try (var server = new Endpoint(""); var client = new RuntimeClient(server.uri(), KEY)) {
            server.server.createContext("/api/v1/tasks/registration-task/results:load", exchange -> {
                var ids = rows(JSON.fromJson(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), Object.class));
                ids.forEach(id -> server.received.add((String) id));
                Endpoint.reply(exchange, 200, Map.of(server.received.getFirst(), Map.of("status", "succeeded")));
            });
            var canary = new RegistrationCanary(client, new StagingCanary());
            var failure = assertThrows(VerdictFailure.class, () -> canary.readResults("registration-task",
                    List.of(NUMBER, "+8613800000002"), "salt", Set.of("worker"), CONFIG.registrationHashDomain()));
            assertEquals(2, new HashSet<>(server.received).size());
            assertEquals("Missing or unexpected registration Result IDs", failure.getMessage());
            assertTrue(server.unexpected.isEmpty(), server.unexpected.toString());
        }
    }

    @Test void resultChecksActualExecutorAndPinnedWorkerDomain() {
        // Fixed vectors from the two released kits. The legacy bucket is 917, the current one 324.
        var result = new LinkedHashMap<String,Object>(Map.of("workerId","worker-b", "workerGroupId",StagingCanary.GROUP,
                "number",NUMBER, "registered",false, "simulatedDelayMillis",0L));
        assertFalse(RegistrationCanary.verifyResult(result,NUMBER,Set.of("worker-b"),"fixed-salt","app-checks/v1"));
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyResult(result,NUMBER,Set.of("worker-b"),"fixed-salt","batch-checks/v1"));
        result.put("registered",true);
        assertTrue(RegistrationCanary.verifyResult(result,NUMBER,Set.of("worker-b"),"fixed-salt","batch-checks/v1"));
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyResult(result,NUMBER,Set.of("other"),"fixed-salt","batch-checks/v1"));
    }

    @Test void csvContentFilteringAndDuplicatesAreIndependentlyVerified() throws IOException {
        String header = "\ufeff种子,判定,检查类型,执行配置,地区,注册状态\r\n";
        String row = "'" + NUMBER + ",满足,模拟注册,\"comma,label\",CN,已注册\r\n";
        var answers = Map.of(NUMBER,true);
        RegistrationCanary.verifyCsv(csv(header+row,1), "all", answers,"comma,label");
        RegistrationCanary.verifyCsv(csv(header+row,1), "matched", answers,"comma,label");
        RegistrationCanary.verifyCsv(csv(header,0), "unmatched", answers,"comma,label");
        for (var bad : List.of(csv(header+row+row,1), csv(header,1), csv(header+row.replace("已注册","未注册"),1)))
            assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyCsv(bad,"all",answers,"comma,label"));
    }
    private static CsvExport csv(String text, long count) { return new CsvExport(text.getBytes(StandardCharsets.UTF_8), count); }

    @Test void debitMustCorrespondToOriginalTaskOwnerQuantityAndRequest() {
        var tx = new LinkedHashMap<String,Object>(Map.of("userId",OWNER,"actorUserId",OWNER,"sequence",5L,"delta",-7L,
                "balanceBefore",100L,"balanceAfter",93L,"business",Map.of("taskId","task","checkId",RegistrationCanary.CHECK,"unitPrice",1L,"quantity",7L)));
        var settled = new BatchChecks.Quote("task",OWNER,1,7,7,7,93,"ready","debit","applied",null,tx);
        RegistrationCanary.verifyDebit(settled,"task",OWNER,"debit",7);
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyDebit(settled,"task",OWNER,"other",7));
        tx.put("balanceAfter",92L);
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyDebit(settled,"task",OWNER,"debit",7));
    }

    @Test void quoteMustMatchTheReceiptAndAnAlreadyFundedOperator() {
        var quote = new BatchChecks.Quote("task", OWNER, 1, 3, 3, 3, 100, "ready", null, "none", null, null);
        RegistrationCanary.verifyQuote(quote, OWNER, 3, 3);
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyQuote(quote, OWNER, 4, 3));
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyQuote(quote, "other", 3, 3));
        var unfunded = new BatchChecks.Quote("task", OWNER, 1, 3, 3, 3, 2, "ready", null, "none", null, null);
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyQuote(unfunded, OWNER, 3, 3));
    }

    @Test void rpcVerifiesUtf8InputAndHash() {
        String seed = "中文";
        var result = new Rpc.Result("succeeded", "{\"valid\":true,\"input\":\"中文\",\"md5\":\"a7bac2239fcdcb3a067903d8077c4a07\"}");
        StagingCanary.verifyRpc(result,seed);
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyRpc(result,"another"));
        var changed = new Rpc.Result(result.status(), result.opaqueResultPayload().replace("a7bac223", "11111111"));
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyRpc(changed,seed));
    }

    @ParameterizedTest
    @ValueSource(strings = {"operator-role", "operator-id", "task-scope", "project-scope", "grant", "fleet", "taskId", "projectId", "userId", "workerGroupId", "server.inputOwner", "idleDisposition", "forbidden"})
    void refusesToSubmitOnAnyFleetOrOwnershipMismatch(String fault) throws Exception {
        try (var server = new Endpoint(fault); var client = new RuntimeClient(server.uri(), KEY)) {
            var canary = new StagingCanary();
            var failure = assertThrows(RuntimeException.class, () -> canary.run(client,TASK,CONFIG,new StagingCanary.Options(1,1,1,1,1),NOW));
            canary.fail(failure);
            assertEquals(false,canary.report.get("passed"));
            assertEquals(0,server.submissions);
            assertTrue(server.unexpected.isEmpty(), server.unexpected.toString());
            if (fault.equals("forbidden")) assertEquals(403, canary.report.get("httpStatus"));
            assertFalse(JSON.toJson(canary.report).contains(KEY));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"lost-rpc", "unobserved-rpc"})
    void uncertainRpcPreservesOriginalIdsWithoutReplayOrBatchCreation(String fault) throws Exception {
        try (var server = new Endpoint(fault); var client = new RuntimeClient(server.uri(), KEY)) {
            var canary = new StagingCanary();
            var failure = assertThrows(RuntimeException.class, () -> canary.run(client,TASK,CONFIG,new StagingCanary.Options(1,2,3,1,1),NOW));
            canary.fail(failure);
            assertEquals(1,server.submissions);
            assertEquals(true,canary.report.get("outcomeUnconfirmed"));
            assertEquals("rpc-round-1",canary.report.get("phase"));
            assertEquals("rpc-channel",canary.report.get("lastCompletedPhase"));
            assertEquals(TASK,object(canary.checks.get("rpc")).get("taskId"));
            assertEquals(server.received,object(canary.checks.get("rpc")).get("messageIds"));
            assertTrue(server.unexpected.isEmpty(),server.unexpected.toString());
            assertFalse(JSON.toJson(canary.report).contains(KEY));
        }
    }

    /** Each test supplies its allowed requests. Unexpected downstream actions remain observable. */
    static final class Endpoint implements AutoCloseable {
        private final String fault;
        private final HttpServer server;
        final List<String> unexpected = new ArrayList<>();
        final List<String> received = new ArrayList<>();
        int submissions;
        Endpoint(String fault) throws IOException {
            this.fault = fault;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/", this::handle);
            server.start();
        }
        URI uri() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
        public void close() { server.stop(0); }
        private void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            int status = 200;
            Object response;
            if (!("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                unexpected.add("credential");
                status = 401;
                response = Map.of();
            } else if (path.equals("/api/v1/me")) {
                response = Map.of("userId",fault.equals("operator-id")?"other":OWNER, "displayName","User",
                        "role",Map.of("id",fault.equals("operator-role")?"admin":"operator","permissions",List.of(),
                                "taskScope",fault.equals("task-scope")?"all":"own","projectScope",fault.equals("project-scope")?"all":"assigned"),
                        "projectIds",fault.equals("grant")?List.of("batch-checks"):List.of(PROJECT,"batch-checks"));
            } else if (path.endsWith("/workers:preview")) {
                String id = path.contains(GROUP) ? "rpc-worker" : "batch-worker";
                response = Map.of("sampledCount",1,"unreadableCount",0,"workers",List.of(Map.of("workerId",id)));
            } else if (path.endsWith("/workers:scheduling-observe")) {
                String id = path.contains(GROUP) ? "rpc-worker" : "batch-worker";
                response = Map.of("statesByWorkerId",Map.of(id,fault.equals("fleet")?"recovery":"held-hot"));
            } else if (path.equals("/api/v1/projects/" + PROJECT + "/tasks/" + TASK)) {
                var meta = new LinkedHashMap<>(Map.of("userId",OWNER,"server.inputOwner","raw"));
                var descriptor = new LinkedHashMap<String,Object>(Map.of("taskId",TASK,"workerGroupId",GROUP,"idleDisposition","PARK_WHEN_IDLE","projectId",PROJECT,"metadata",meta));
                if (meta.containsKey(fault)) meta.put(fault,"wrong");
                if (descriptor.containsKey(fault)) descriptor.put(fault,"wrong");
                response = Map.of("taskId",TASK,"task",descriptor);
                if (fault.equals("forbidden")) status = 403;
            } else if (path.equals("/api/v1/tasks/" + TASK + "/items:call")) {
                submissions++;
                var body = object(JSON.fromJson(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8),Object.class));
                var result = new LinkedHashMap<String,Object>();
                for (Object item : rows(body.get("items"))) {
                    String id = string(object(item),"messageId");
                    received.add(id);
                    result.put(id,Map.of("status","not_observed"));
                }
                response = result;
                if (fault.equals("lost-rpc")) status = 503;
            } else {
                unexpected.add(path);
                response = Map.of();
                status = 404;
            }
            reply(exchange, status, response);
        }
        static void reply(HttpExchange exchange, int status, Object response) throws IOException {
            byte[] bytes = JSON.toJson(response).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status,bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        }
    }
}
