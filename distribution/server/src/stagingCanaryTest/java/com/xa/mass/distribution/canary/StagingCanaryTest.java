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
    private static final String PROJECT = "staging-rpc";
    private static final String OWNER = "canary";
    private static final String TASK = "rpc-known";
    private static final String NUMBER = "+8613800000001";
    private static final String READER = "fixture-observer-secret";
    private static final Map<String,String> INVENTORY = Map.of(
            StagingCanary.sha256("cn-worker"), "CN/wifi", StagingCanary.sha256("us-worker"), "US/5g");
    private static final String KEY = "secret-fixture-key";
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final StagingCanary.Config CONFIG = new StagingCanary.Config(PROJECT, OWNER,
            StagingCanary.GROUP, RegistrationCanary.POOL, RegistrationCanary.EVENT, RegistrationCanary.SELECTOR, "app-checks/v1");

    @Test void deploymentSuppliesTheProjectAndTheCallerCannotOverrideIt(@TempDir Path directory) throws Exception {
        var deployed = Files.readString(Path.of("staging-canary.properties"));
        var missingProject = directory.resolve("missing-project.properties");
        Files.writeString(missingProject, deployed.replaceAll("(?m)^rpcProject=.*$", ""));
        assertThrows(VerdictFailure.class, () -> StagingCanary.Config.read(missingProject));
        var missingPool = directory.resolve("missing-pool.properties");
        Files.writeString(missingPool, deployed.replaceAll("(?m)^rpcPool=.*$", ""));
        assertThrows(VerdictFailure.class, () -> StagingCanary.Config.read(missingPool));
        assertThrows(VerdictFailure.class, () -> new StagingCanary.Config("default", OWNER,
                StagingCanary.GROUP, RegistrationCanary.POOL, RegistrationCanary.EVENT, RegistrationCanary.SELECTOR, "batch-checks/v1"));
        assertThrows(VerdictFailure.class, () -> new StagingCanary.Config(PROJECT, OWNER,
                StagingCanary.GROUP, "any", "extension.worker.string.md5", "worker.any", "batch-checks/v1"));
        assertThrows(VerdictFailure.class, () -> new StagingCanary.Config(PROJECT, OWNER,
                StagingCanary.GROUP, RegistrationCanary.POOL, "extension.worker.string.md5", RegistrationCanary.SELECTOR, "batch-checks/v1"));
        assertThrows(VerdictFailure.class, () -> new StagingCanary.Config(PROJECT, OWNER,
                StagingCanary.GROUP, RegistrationCanary.POOL, RegistrationCanary.EVENT, "worker.any", "batch-checks/v1"));
        assertThrows(VerdictFailure.class, () -> new StagingCanary.Config(PROJECT, OWNER,
                StagingCanary.PERSISTENT_GROUP, RegistrationCanary.POOL, RegistrationCanary.EVENT, RegistrationCanary.SELECTOR, "batch-checks/v1"));
        var loaded = StagingCanary.Config.read(Path.of("staging-canary.properties"));
        assertEquals(PROJECT, loaded.rpcProject());
        assertEquals(StagingCanary.GROUP, loaded.rpcGroup());
        assertEquals(RegistrationCanary.POOL, loaded.rpcPool());
        assertEquals(RegistrationCanary.EVENT, loaded.rpcEvent());
        assertEquals(RegistrationCanary.SELECTOR, loaded.rpcSelector());
        assertEquals(new StagingCanary.Options(1000,100,3,950,190), StagingCanary.Options.from(Map.of()));
        assertThrows(VerdictFailure.class, () -> StagingCanary.Options.from(Map.of("rpc-items","101")));
        assertThrows(VerdictFailure.class, () -> StagingCanary.Options.arguments(new String[]{"--rpc-project","staging-rpc"}));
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
        var snapshot = Map.of(StagingCanary.sha256("yes"),"US/5g",
                StagingCanary.sha256("one"),"other",StagingCanary.sha256("two"),"other");
        var profiles = StagingCanary.bindCohorts(workers, snapshot);
        assertThrows(VerdictFailure.class, () -> StagingCanary.bindCohorts(workers, INVENTORY));
        assertThrows(VerdictFailure.class, () -> StagingCanary.bindCohorts(
                List.of(worker("yes","CN","5g"), workers.get(1), workers.get(2)), snapshot));
        var target = new RegistrationCanary.Target("US","5g");
        var cohort = RegistrationCanary.cohort(new StagingCanary.Fleet(profiles,Set.of("yes","one"),Map.of()),target);
        assertEquals(Set.of("yes"), cohort.allowed());
        assertEquals(Set.of("one","two"), cohort.decoys());
        for (String only : List.of("yes","two"))
            assertThrows(VerdictFailure.class, () -> RegistrationCanary.cohort(new StagingCanary.Fleet(profiles,Set.of(only),Map.of()),target));
    }
    private static Map<?,?> worker(String id, String country, String network) {
        return Map.of("workerId",id,"workerGroupId",StagingCanary.GROUP,"endpointManagerId","test-endpoint",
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
                    "workerGroupId", StagingCanary.GROUP, "unitPricePoints", "0.000001", "execution", execution, "targetDimensions", dimensions);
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
            var fleet = new StagingCanary.Fleet(Map.of("a","US/5g","b","CN/wifi"),
                    Set.of("a", "b"), Map.of());
            var canary = new StagingCanary();
            var failure = assertThrows(VerdictFailure.class,
                    () -> new RegistrationCanary(client, canary).run(CONFIG, 2, RegistrationCanary.hourlyTarget(NOW),
                            RegistrationCanary.cohort(fleet, RegistrationCanary.hourlyTarget(NOW))));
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
        var tx = new LinkedHashMap<String,Object>(Map.of("userId",OWNER,"actorUserId",OWNER,"sequence",5L,"amountPoints","0.000007",
                "balanceBeforePoints","0.0001","balanceAfterPoints","0.000093","taskId","task","checkId",RegistrationCanary.CHECK,"unitPricePoints","0.000001","quantity",7L));
        var settled = new BatchChecks.Quote("task",OWNER,1,7,7,7,java.math.BigDecimal.valueOf(93,6),"ready","debit","applied",null,tx);
        RegistrationCanary.verifyDebit(settled,"task",OWNER,"debit",7);
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyDebit(settled,"task",OWNER,"other",7));
        tx.put("balanceAfterPoints","0.000092");
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyDebit(settled,"task",OWNER,"debit",7));
    }

    @Test void quoteMustMatchTheReceiptAndAnAlreadyFundedOperator() {
        var quote = new BatchChecks.Quote("task", OWNER, 1, 3, 3, 3, java.math.BigDecimal.valueOf(100,6), "ready", null, "none", null, null);
        RegistrationCanary.verifyQuote(quote, OWNER, 3, 3);
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyQuote(quote, OWNER, 4, 3));
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyQuote(quote, "other", 3, 3));
        var unfunded = new BatchChecks.Quote("task", OWNER, 1, 3, 3, 3, java.math.BigDecimal.valueOf(2,6), "ready", null, "none", null, null);
        assertThrows(VerdictFailure.class, () -> RegistrationCanary.verifyQuote(unfunded, OWNER, 3, 3));
    }

    @Test void targetPoolRpcChannelRejectsMissingAnyWildcardOrPartialRefill() {
        var cn = Map.of("poolName", RegistrationCanary.POOL, "target", RegistrationCanary.CN_WIFI.filter(), "count", 20L);
        var us = Map.of("poolName", RegistrationCanary.POOL, "target", RegistrationCanary.US_5G.filter(), "count", 20L);
        StagingCanary.verifyChannel(targetPoolChannel(List.of(cn, us)), TASK, CONFIG);
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyChannel(targetPoolChannel(null), TASK, CONFIG));
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyChannel(targetPoolChannel(List.of()), TASK, CONFIG));
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyChannel(targetPoolChannel(List.of(cn)), TASK, CONFIG));
        var wildcard = Map.of("poolName", RegistrationCanary.POOL, "target", Map.of(), "count", 20L);
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyChannel(targetPoolChannel(List.of(wildcard)), TASK, CONFIG));
        var downgraded = Map.of("poolName", "any", "target", RegistrationCanary.CN_WIFI.filter(), "count", 20L);
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyChannel(targetPoolChannel(List.of(downgraded, us)), TASK, CONFIG));
        var zeroCount = Map.of("poolName", RegistrationCanary.POOL, "target", RegistrationCanary.CN_WIFI.filter(), "count", 0L);
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyChannel(targetPoolChannel(List.of(zeroCount, us)), TASK, CONFIG));
    }

    @Test void targetPoolRpcRoutesToComplementaryCohortAndRejectsDecoyExecution() throws Exception {
        var batchTarget = RegistrationCanary.hourlyTarget(NOW);
        var rpcTarget = batchTarget.opposite();
        assertNotEquals(batchTarget, rpcTarget);
        assertEquals(Set.of(RegistrationCanary.CN_WIFI, RegistrationCanary.US_5G), Set.of(batchTarget, rpcTarget));

        var validPayload = new LinkedHashMap<String,Object>(Map.of("workerId", "worker-b",
                "workerGroupId", StagingCanary.GROUP, "number", NUMBER, "registered", true, "simulatedDelayMillis", 0L));
        var validResult = new Rpc.Result("succeeded", JSON.toJson(validPayload));
        assertEquals("worker-b", StagingCanary.verifyRpc(validResult, NUMBER, Set.of("worker-b"), "fixed-salt", "batch-checks/v1"));
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyRpc(validResult, NUMBER, Set.of("allowed-only"), "fixed-salt", "batch-checks/v1"));
        assertThrows(VerdictFailure.class, () -> StagingCanary.verifyRpc(new Rpc.Result("not_observed", null), NUMBER, Set.of("worker-b"), "fixed-salt", "batch-checks/v1"));

        var batchDomainConfig = new StagingCanary.Config(PROJECT, OWNER, StagingCanary.GROUP,
                RegistrationCanary.POOL, RegistrationCanary.EVENT, RegistrationCanary.SELECTOR, "batch-checks/v1");
        var sentSelectors = new ArrayList<Map<?,?>>();
        var sentEvents = new ArrayList<String>();
        var previewGroups = new ArrayList<String>();
        try (var server = new Endpoint("none"); var client = new RuntimeClient(server.uri(), KEY);
             var observer = new RuntimeClient(server.uri(), READER)) {
            server.server.createContext("/api/v1/runtime-view/worker-groups/" + StagingCanary.GROUP + "/workers:preview", exchange -> {
                assertEquals("Bearer " + READER, exchange.getRequestHeaders().getFirst("Authorization"));
                previewGroups.add(StagingCanary.GROUP);
                Endpoint.reply(exchange, 200, Map.of("sampledCount", 2, "unreadableCount", 0, "workers", List.of(
                        worker("allowed-w", rpcTarget.country(), rpcTarget.network()),
                        worker("decoy-w", batchTarget.country(), batchTarget.network()))));
            });
            server.server.createContext("/api/v1/runtime-view/worker-groups/" + StagingCanary.GROUP + "/workers:scheduling-observe", exchange ->
                    Endpoint.reply(exchange, 200, Map.of("statesByWorkerId", Map.of("allowed-w", "held-hot", "decoy-w", "held-hot"))));
            server.server.createContext("/api/v1/runtime-view/endpoint-managers/test-endpoint/workers:network-observe", exchange ->
                    Endpoint.reply(exchange, 200, Map.of("statesByWorkerId", Map.of("allowed-w", "connected", "decoy-w", "connected"))));
            server.server.createContext("/api/v1/tasks/" + TASK + "/items:call", exchange -> {
                assertEquals("Bearer " + KEY, exchange.getRequestHeaders().getFirst("Authorization"));
                server.submissions++;
                var body = object(JSON.fromJson(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), Object.class));
                var reply = new LinkedHashMap<String,Object>();
                for (Object rawItem : rows(body.get("items"))) {
                    var item = object(rawItem);
                    sentEvents.add(string(item, "eventCode"));
                    sentSelectors.add(object(item.get("workerSelector")));
                    var payload = object(item.get("payload"));
                    assertEquals(Set.of("number", "salt", "ranges", "delayMs"), payload.keySet());
                    String number = string(payload, "number");
                    String salt = string(payload, "salt");
                    String executor = server.submissions == 1 ? "allowed-w" : "decoy-w";
                    long prefix = java.nio.ByteBuffer.wrap(framedHash("batch-checks/v1/outcome", executor, salt, number)).getLong();
                    boolean registered = Long.remainderUnsigned(prefix, 1000) < 500;
                    reply.put(string(item, "messageId"), Map.of("status", "succeeded", "opaqueResultPayload", JSON.toJson(Map.of(
                            "workerId", executor, "workerGroupId", StagingCanary.GROUP,
                            "number", number, "registered", registered, "simulatedDelayMillis", 0L))));
                }
                Endpoint.reply(exchange, 200, reply);
            });
            var canary = new StagingCanary();
            var failure = assertThrows(VerdictFailure.class, () -> canary.run(client, observer,
                    Map.of(StagingCanary.sha256("allowed-w"),rpcTarget.country()+"/"+rpcTarget.network(),
                            StagingCanary.sha256("decoy-w"),batchTarget.country()+"/"+batchTarget.network()),
                    TASK, batchDomainConfig,
                    new StagingCanary.Options(1, 2, 2, 0, 2), NOW));
            assertEquals("Executor outside reviewed target cohort", failure.getMessage());
            assertEquals("rpc-round-2", canary.report.get("phase"));
            assertEquals("rpc-round-1", canary.report.get("lastCompletedPhase"));
            assertEquals(List.of(StagingCanary.GROUP), previewGroups);
            assertEquals(4, sentEvents.size());
            assertTrue(sentEvents.stream().allMatch(RegistrationCanary.EVENT::equals));
            assertTrue(sentSelectors.stream().allMatch(Map.of("executorName", RegistrationCanary.SELECTOR, "input", rpcTarget.filter())::equals));
            var rpc = object(canary.checks.get("rpc"));
            assertEquals(RegistrationCanary.POOL, rpc.get("pool"));
            assertEquals(Map.of("country", rpcTarget.country(), "networkType", rpcTarget.network()), rpc.get("target"));
            assertEquals(1, rpc.get("actualExecutors"));
            assertEquals(2, rpc.get("verified"));
            assertTrue(server.unexpected.isEmpty(), server.unexpected.toString());
        }
    }

    private static Map<String,Object> targetPoolChannel(Object refill) {
        var meta = new LinkedHashMap<String,Object>(Map.of("userId", OWNER, "server.inputOwner", "raw"));
        var descriptor = new LinkedHashMap<String,Object>(Map.of("taskId", TASK, "workerGroupId", StagingCanary.GROUP,
                "idleDisposition", "PARK_WHEN_IDLE", "projectId", PROJECT, "metadata", meta));
        if (refill != null) descriptor.put("refill", refill);
        return Map.of("taskId", TASK, "task", descriptor);
    }

    @ParameterizedTest
    @ValueSource(strings = {"observer-owner", "observer-grant", "observer-extra", "operator-view",
            "worker-replaced", "missing-batch-target", "disconnected", "network-missing", "operator-permission", "operator-id", "task-scope", "project-scope", "grant", "fleet", "taskId", "projectId", "userId", "workerGroupId", "server.inputOwner", "idleDisposition", "refill", "forbidden"})
    void refusesToSubmitOnAnyFleetOrOwnershipMismatch(String fault) throws Exception {
        try (var server = new Endpoint(fault); var client = new RuntimeClient(server.uri(), KEY);
             var observer = new RuntimeClient(server.uri(), READER)) {
            var canary = new StagingCanary();
            var snapshot = new LinkedHashMap<>(INVENTORY);
            if (fault.equals("missing-batch-target")) {
                var batch = RegistrationCanary.hourlyTarget(NOW);
                snapshot.replaceAll((id, label) -> label.equals(batch.country()+"/"+batch.network()) ? "other" : label);
            }
            var failure = assertThrows(RuntimeException.class, () -> canary.run(client,observer,snapshot,TASK,CONFIG,
                    new StagingCanary.Options(1,1,1,1,2),NOW));
            canary.fail(failure);
            assertEquals(false,canary.report.get("passed"));
            assertEquals(0,server.submissions);
            assertTrue(server.unexpected.isEmpty(), server.unexpected.toString());
            if (fault.equals("forbidden")) assertEquals(403, canary.report.get("httpStatus"));
            assertFalse(JSON.toJson(canary.report).contains(KEY));
            assertFalse(JSON.toJson(canary.report).contains(READER));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"lost-rpc", "unobserved-rpc"})
    void uncertainRpcPreservesOriginalIdsWithoutReplayOrBatchCreation(String fault) throws Exception {
        try (var server = new Endpoint(fault); var client = new RuntimeClient(server.uri(), KEY);
             var observer = new RuntimeClient(server.uri(), READER)) {
            var canary = new StagingCanary();
            var failure = assertThrows(RuntimeException.class, () -> canary.run(client,observer,INVENTORY,TASK,CONFIG,new StagingCanary.Options(1,2,3,1,2),NOW));
            canary.fail(failure);
            assertEquals(1,server.submissions);
            assertEquals(true,canary.report.get("outcomeUnconfirmed"));
            assertEquals("rpc-round-1",canary.report.get("phase"));
            assertEquals("rpc-channel",canary.report.get("lastCompletedPhase"));
            assertEquals(TASK,object(canary.checks.get("rpc")).get("taskId"));
            assertEquals(server.received,object(canary.checks.get("rpc")).get("messageIds"));
            assertTrue(server.unexpected.isEmpty(),server.unexpected.toString());
            assertFalse(JSON.toJson(canary.report).contains(KEY));
            assertFalse(JSON.toJson(canary.report).contains(READER));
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
            var auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (path.equals("/api/v1/me") && ("Bearer " + READER).equals(auth)) {
                response = Map.of("userId",fault.equals("observer-owner") ? OWNER : "reader", "displayName","Reader",
                        "role",Map.of("id","fleet-reader","taskScope","own","projectScope","assigned",
                                "permissions",fault.equals("observer-extra") ? List.of("runtime.view","console.view","platform.manage")
                                        : List.of("runtime.view","console.view")),
                        "projectIds",fault.equals("observer-grant") ? List.of(PROJECT) : List.of());
            } else if (!("Bearer " + (path.startsWith("/api/v1/runtime-view/") ? READER : KEY)).equals(auth)) {
                unexpected.add("credential");
                status = 401;
                response = Map.of();
            } else if (path.equals("/api/v1/me")) {
                response = Map.of("userId",fault.equals("operator-id")?"other":OWNER, "displayName","User",
                        "role",Map.of("id","restricted","permissions",fault.equals("operator-permission")
                                ? List.of("platform.use") : fault.equals("operator-view")
                                ? List.of("platform.use","batch-checks.tasks","runtime.view") : List.of("platform.use","batch-checks.tasks"),
                                "taskScope",fault.equals("task-scope")?"all":"own","projectScope",fault.equals("project-scope")?"all":"assigned"),
                        "projectIds",fault.equals("grant")?List.of("batch-checks"):List.of(PROJECT,"batch-checks"));
            } else if (path.endsWith("/workers:preview")) {
                if (path.contains(StagingCanary.PERSISTENT_GROUP)) {
                    response = Map.of("sampledCount",1,"unreadableCount",0,"workers",List.of(Map.of("workerId","persistent-worker")));
                } else {
                    response = Map.of("sampledCount",2,"unreadableCount",0,"workers",List.of(
                            redacted(fault.equals("worker-replaced") ? "new-worker" : "cn-worker"), redacted("us-worker")));
                }
            } else if (path.endsWith("/workers:network-observe")) {
                response = Map.of("statesByWorkerId", fault.equals("network-missing") ? Map.of()
                        : Map.of("cn-worker", fault.equals("disconnected") ? "disconnected" : "connected", "us-worker","connected"));
            } else if (path.endsWith("/workers:scheduling-observe")) {
                String state = fault.equals("fleet") ? "recovery" : "held-hot";
                if (path.contains(StagingCanary.PERSISTENT_GROUP)) {
                    response = Map.of("statesByWorkerId",Map.of("persistent-worker",state));
                } else {
                    response = Map.of("statesByWorkerId",Map.of("cn-worker",state,"us-worker",state));
                }
            } else if (path.equals("/api/v1/projects/" + PROJECT + "/tasks/" + TASK)) {
                var meta = new LinkedHashMap<>(Map.of("userId",OWNER,"server.inputOwner","raw"));
                var refill = fault.equals("refill")
                        ? List.of(Map.of("poolName","any","target",Map.of(),"count",1L))
                        : List.of(
                                Map.of("poolName",RegistrationCanary.POOL,"target",RegistrationCanary.CN_WIFI.filter(),"count",20L),
                                Map.of("poolName",RegistrationCanary.POOL,"target",RegistrationCanary.US_5G.filter(),"count",20L));
                var descriptor = new LinkedHashMap<String,Object>(Map.of("taskId",TASK,"workerGroupId",StagingCanary.GROUP,
                        "idleDisposition","PARK_WHEN_IDLE","projectId",PROJECT,"metadata",meta,"refill",refill));
                if (meta.containsKey(fault)) meta.put(fault,"wrong");
                if (descriptor.containsKey(fault) && !fault.equals("refill")) descriptor.put(fault,"wrong");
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
        static Map<?,?> redacted(String id) {
            return Map.of("workerId",id,"workerGroupId",StagingCanary.GROUP,"endpointManagerId","test-endpoint",
                    "workerProperties", Map.of());
        }
        static void reply(HttpExchange exchange, int status, Object response) throws IOException {
            byte[] bytes = JSON.toJson(response).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status,bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        }
    }
}
