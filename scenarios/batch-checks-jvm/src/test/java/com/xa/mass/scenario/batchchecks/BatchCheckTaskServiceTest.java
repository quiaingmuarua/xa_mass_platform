package com.xa.mass.scenario.batchchecks;

import com.xa.mass.server.task.access.TaskCaller;

import com.xa.mass.kernel.score.TaskItemScoreBandCore.TaskItemScoreCounts;
import com.xa.mass.kernel.task.TaskRuntime.TaskItem;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.server.api.v1.contract.ActionOutcome;
import com.xa.mass.server.api.v1.contract.runtimeview.TaskView;
import com.xa.mass.server.api.v1.contract.task.*;
import com.xa.mass.server.project.*;
import com.xa.mass.server.task.*;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.task.result.TaskResultsExportService;
import com.xa.mass.workerdelivery.json.Jsons;
import java.time.*;
import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BatchCheckTaskServiceTest {
    static final TaskCaller CALLER = com.xa.mass.server.testing.TaskCallers.caller("proof", "admin");
    final ProjectDirectory projects = mock(ProjectDirectory.class);
    final ProjectTaskQueryService queries = mock(ProjectTaskQueryService.class);
    final TaskCreationService creation = mock(TaskCreationService.class);
    final TaskDataService data = mock(TaskDataService.class);
    final OperationGuard operations = new OperationGuard();
    final TaskResultsExportService exports = mock(TaskResultsExportService.class);

    BatchCheckTaskService service() {
        when(creation.createForRequest(org.mockito.ArgumentMatchers.eq(CALLER), org.mockito.ArgumentMatchers.eq("batch-checks"), any(), anyString())).thenReturn(new TaskCreateResponse("task"));
        when(data.importFiniteTaskItems(org.mockito.ArgumentMatchers.eq(CALLER), org.mockito.ArgumentMatchers.eq("batch-checks"), anyString(), anyList())).thenAnswer(call -> {
            List<TaskItemRequest> items = call.getArgument(3);
            var result = new LinkedHashMap<String, ActionOutcome>();
            items.forEach(item -> result.put(item.messageId(), ActionOutcome.applied())); return result;
        });
        when(queries.get(org.mockito.ArgumentMatchers.eq(CALLER), eq("batch-checks"), anyString())).thenAnswer(call -> entry(call.getArgument(2), "pre_review"));
        var service = new BatchCheckTaskService(projects, queries, creation, data, operations, exports,
                BatchCheckTestSettings.settings(), BatchCheckTestSettings.contracts(), mock(BatchCheckCredits.class),
                Clock.fixed(Instant.parse("2026-09-18T01:00:00Z"), ZoneOffset.UTC));
        service.start(); return service;
    }
    ProjectTaskQueryService.Entry entry(String id, String state) {
        var metadata = metadata();
        return new ProjectTaskQueryService.Entry(id, 1L, new TaskView(id, "batch-checks", "app-a-sim", "CLOSE_WHEN_IDLE",
                List.of(RefillTarget.of("batch-check-target", new EligibilityQuery(Map.of()), 100)), Map.of(), "test", metadata), state, null);
    }
    static Map<String, String> metadata() {
        var result = new HashMap<>(Map.of("server.inputOwner", "batch-checks", "scenario", "batch-checks",
                "userId", "proof", "checkId", "app-a-registration", "country", "CN", "salt", "fixed"));
        result.put("inputVersion", "5"); result.put("seedsPerItem", "1"); result.put("seedType", "phonenumber");
        result.put("checkLabel", "App A"); result.put("checkTypeLabel", "模拟注册"); result.put("checkType", BatchCheckContracts.SIMULATED);
        result.put("contractParameters", Jsons.toJson(simulation())); result.put("eventCode", "extension.worker.app.registration.check");
        result.put("workerSelector", Jsons.toJson(Map.of("executorName", "worker.batch-check.target", "input", Map.of())));
        return result;
    }
    static String numberId(String number) { return "number-" + BatchCheckSpecification.digest("batch-checks/v1/number", number); }
    static Map<String, Object> simulation() {
        return Map.of("ranges", Map.of("registered", List.of(0, 500), "unregistered", List.of(500, 900), "failed", List.of(900, 1000)), "delayMs", List.of(2000, 5000));
    }
    static Map<String, Object> request() {
        return new LinkedHashMap<>(Map.of("requestId", "request", "checkId", "app-a-registration", "country", "CN"));
    }
    static InputStream file(String text) { return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)); }

    @Test void createsOnlyAnEmptyTaskAndDoesNotRetainAFiftyRequestBudget() {
        try (var service = service()) {
            var unknown = request(); unknown.put("checkId", "not-configured");
            assertThatThrownBy(() -> service.create(CALLER, unknown)).hasMessageContaining("Unsupported checkId");
            for (int i = 0; i < 51; i++) { var input = request(); input.put("requestId", "r" + i); service.create(CALLER, input); }
            verify(creation, times(51)).createForRequest(org.mockito.ArgumentMatchers.eq(CALLER), org.mockito.ArgumentMatchers.eq("batch-checks"), argThat(req -> req.metadata().get("inputVersion").equals("5")
                    && !req.metadata().containsKey("numbers") && req.refill().getFirst().poolName().equals("batch-check-target")), anyString());
            verifyNoInteractions(data);
            var invalid = request(); invalid.put("numbers", List.of("+86123"));
            assertThatThrownBy(() -> service.create(CALLER, invalid)).hasMessageContaining("Unknown");
            when(creation.createForRequest(org.mockito.ArgumentMatchers.eq(CALLER), org.mockito.ArgumentMatchers.eq("batch-checks"), any(), anyString())).thenThrow(new TaskCreationUnconfirmedException("stable", null));
            assertThatThrownBy(() -> service.create(CALLER, request())).isInstanceOfSatisfying(BatchCheckTaskService.RequestFailure.class,
                    error -> assertThat(error.taskId).isEqualTo("stable"));
        }
    }
    @Test void creationFingerprintAndVersionedSaltAreStableWithoutInputNumbers() {
        var first = BatchCheckSpecification.parse(CALLER, request());
        var other = request(); other.put("requestId", "other");
        var second = BatchCheckSpecification.parse(CALLER, other);
        assertThat(first.fingerprint()).isEqualTo(second.fingerprint());
        assertThat(first.salt(LocalDate.of(2026, 9, 18))).isNotEqualTo(second.salt(LocalDate.of(2026, 9, 18)));
        other.put("simulation", Map.of());
        assertThatThrownBy(() -> BatchCheckSpecification.parse(CALLER, other)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void creatorComesOnlyFromCallerAndRemainsInTheCreationFingerprint() {
        var first = BatchCheckSpecification.parse(com.xa.mass.server.testing.TaskCallers.caller("  callera  ", "operator", "batch-checks"), request());
        var same = BatchCheckSpecification.parse(com.xa.mass.server.testing.TaskCallers.caller("callera", "admin"), request());
        var other = BatchCheckSpecification.parse(com.xa.mass.server.testing.TaskCallers.caller("callerb", "operator", "batch-checks"), request());
        assertThat(first.fingerprint()).isEqualTo(same.fingerprint()).isNotEqualTo(other.fingerprint());
        assertThat(first.salt(LocalDate.of(2026, 10, 13))).isEqualTo(other.salt(LocalDate.of(2026, 10, 13)));
        try (var service = service()) {
            service.create(com.xa.mass.server.testing.TaskCallers.caller("outside1", "operator", "batch-checks"), request());
            verify(creation).createForRequest(eq(com.xa.mass.server.testing.TaskCallers.caller("outside1", "operator", "batch-checks")), eq("batch-checks"), argThat(req -> !req.metadata().containsKey("userId")
                    && !req.metadata().containsKey("role")), anyString());
        }
        for (String field : List.of("userId", "role")) {
            var input = request(); input.put(field, "admin");
            assertThatThrownBy(() -> BatchCheckSpecification.parse(CALLER, input)).hasMessageContaining("Unknown");
        }
    }
    @Test void foreignTaskRejectionPrecedesFileAndResourceEffects() {
        try (var service = service()) {
            var foreign = com.xa.mass.server.testing.TaskCallers.caller("other", "operator", "batch-checks");
            when(queries.get(foreign, "batch-checks", "task")).thenThrow(new com.xa.mass.server.error.ServerException(com.xa.mass.server.error.ServerErrorCode.TASK_ACCESS_DENIED, "test.access", null, null));
            var unreadable = new InputStream() { public int read() { throw new AssertionError("must not read upload"); } };
            for (org.assertj.core.api.ThrowableAssert.ThrowingCallable call : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                    () -> service.results(foreign, "task"), () -> service.importSeeds(foreign, "task", unreadable),
                    () -> service.export(foreign, "task", "all")))
                assertThatThrownBy(call).isInstanceOfSatisfying(com.xa.mass.server.error.ServerException.class, error -> assertThat(error.errorCode()).isEqualTo(com.xa.mass.server.error.ServerErrorCode.TASK_ACCESS_DENIED));
            verifyNoInteractions(data, exports, creation);
        }
    }
    @Test void importsOneHundredThousandNumbersInBoundedBatchesWithoutApproval() {
        try (var service = service()) {
            String text = IntStream.range(0, 100000).mapToObj(i -> "86138" + String.format("%08d", i)).collect(java.util.stream.Collectors.joining("\n"));
            var report = service.importSeeds(CALLER, "task", file(text + "\n+8613800000000\n\n"));
            assertThat(report.uniqueCount()).isEqualTo(100000);
            assertThat(report.addedCount()).isEqualTo(100000);
            assertThat(report.duplicateCount()).isEqualTo(1);
            assertThatThrownBy(() -> service.importSeeds(CALLER, "task", file(text + "\n8613900000000"))).hasMessageContaining("100,000");
            verify(data, times(1000)).importFiniteTaskItems(org.mockito.ArgumentMatchers.eq(CALLER), org.mockito.ArgumentMatchers.eq("batch-checks"), eq("task"), argThat(batch -> batch.size() == 100
                    && batch.stream().allMatch(item -> item.ttlMillis() == null && item.payload().get("salt").equals("fixed"))));
            verifyNoInteractions(creation);
        }
    }
    @Test void validatesTheWholeFileBeforeWritesAndAlwaysDeletesTheSpool() throws Exception {
        try (var service = service()) {
            assertThatThrownBy(() -> service.importSeeds(CALLER, "task", file("86123\nwrong"))).hasMessageContaining("第 2 行");
            assertThatThrownBy(() -> service.importSeeds(CALLER, "task", new ByteArrayInputStream(new byte[]{(byte)0xc3, 0x28}))).hasMessageContaining("UTF-8");
            assertThatThrownBy(() -> service.importSeeds(CALLER, "task", file("1".repeat(BatchCheckSeedFile.MAX_BYTES + 1)))).hasMessageContaining("10 MiB");
            verify(data, never()).importFiniteTaskItems(org.mockito.ArgumentMatchers.eq(CALLER), org.mockito.ArgumentMatchers.eq("batch-checks"), anyString(), anyList());
            var spool = BatchCheckSeedFile.read(file("\uFEFF86123\r\n +86123 \r\n"), BatchCheckContracts.registration(), "CN");
            assertThat(spool.duplicateCount()).isEqualTo(1);
            var path = spool.file(); spool.close(); assertThat(path).doesNotExist();
        }
    }
    @Test void stopsAtAnUnconfirmedBatchAndRefusesImportsAfterApproval() {
        try (var service = service()) {
            when(data.importFiniteTaskItems(org.mockito.ArgumentMatchers.eq(CALLER), org.mockito.ArgumentMatchers.eq("batch-checks"), anyString(), anyList())).thenAnswer(call -> {
                List<TaskItemRequest> items = call.getArgument(3);
                var outcomes = new LinkedHashMap<String, ActionOutcome>();
                items.forEach(item -> outcomes.put(item.messageId(), ActionOutcome.applied()));
                return outcomes;
            })
                    .thenThrow(new IllegalStateException());
            String text = IntStream.range(0, 101).mapToObj(i -> "86138" + String.format("%08d", i)).collect(java.util.stream.Collectors.joining("\n"));
            assertThatThrownBy(() -> service.importSeeds(CALLER, "task", file(text))).isInstanceOfSatisfying(BatchCheckTaskService.RequestFailure.class,
                    error -> { assertThat(error.status).isEqualTo(503); assertThat(error.taskId).isEqualTo("task");
                        assertThat(error.confirmedAdded).isEqualTo(100L); assertThat(error.existing).isZero(); });
            verify(data, times(2)).importFiniteTaskItems(org.mockito.ArgumentMatchers.eq(CALLER), org.mockito.ArgumentMatchers.eq("batch-checks"), eq("task"), anyList());
            when(queries.get(CALLER, "batch-checks", "task")).thenReturn(entry("task", "terminal"));
            assertThatThrownBy(() -> service.importSeeds(CALLER, "task", file("86123"))).hasMessageContaining("待审核");
        }
    }
    @Test void importConcurrencyIsReleasedAfterEachFile() throws Exception {
        try (var service = service(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var entered = new CountDownLatch(2); var release = new CountDownLatch(1);
            when(data.importFiniteTaskItems(org.mockito.ArgumentMatchers.eq(CALLER), org.mockito.ArgumentMatchers.eq("batch-checks"), anyString(), anyList())).thenAnswer(call -> {
                entered.countDown(); assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                List<TaskItemRequest> items = call.getArgument(3);
                return Map.of(items.getFirst().messageId(), ActionOutcome.applied());
            });
            var a = executor.submit(() -> service.importSeeds(CALLER, "a", file("86123")));
            var b = executor.submit(() -> service.importSeeds(CALLER, "b", file("86123")));
            try { assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> service.importSeeds(CALLER, "c", file("86123"))).isInstanceOfSatisfying(BatchCheckTaskService.RequestFailure.class, e -> assertThat(e.status).isEqualTo(429));
            } finally { release.countDown(); }
            a.get(); b.get(); assertThat(service.importSeeds(CALLER, "c", file("86123")).addedCount()).isEqualTo(1);
        }
    }
    @Test void queriesStoredTruthWithoutLocalSubmissionAndPreservesBadContentRows() {
        try (var service = service()) {
            var task = new TaskView("stored", "batch-checks", "app-a-sim", "CLOSE_WHEN_IDLE", List.of(), Map.of(), "stored name",
                    metadata());
            var entry = new ProjectTaskQueryService.Entry("stored", 123L, task, "terminal", null);
            when(queries.get(CALLER, "batch-checks", "stored")).thenReturn(entry);
            var item = new TaskItem(numberId("+86123"), "extension.worker.app.registration.check", 1L, Map.of("number", "+86123"), 5, 600_000L, new WorkerQuery("worker.any", Map.of()));
            var valid = Jsons.toJson(Map.of("number", "+86123", "workerGroupId", "app-a-sim", "workerId", "actual", "registered", false, "simulatedDelayMillis", 12));
            when(data.previewTaskResults(CALLER, "stored")).thenReturn(new TaskDataService.ResultPreview(List.of(
                    new TaskDataService.ResultEntry(numberId("+86123"), item, TaskItemResultResponse.succeeded(valid)),
                    new TaskDataService.ResultEntry("bad", item, TaskItemResultResponse.succeeded("not-json")),
                    new TaskDataService.ResultEntry("failed", item, TaskItemResultResponse.failed())), true));
            var response = service.results(CALLER, "stored");
            var rows = (List<Map<String, Object>>) response.get("results");
            assertThat(rows.get(0)).containsEntry("matched", false).containsEntry("resultStatus", "succeeded").doesNotContainKeys("registered", "workerId");
            assertThat((Map<String,Object>) rows.get(0).get("details")).containsEntry("workerId", "actual");
            assertThat(rows.get(1)).containsKey("contentError").containsEntry("resultStatus", "succeeded");
            assertThat(rows.get(2)).containsEntry("resultStatus", "failed").doesNotContainKey("matched");
            assertThat(response).containsEntry("truncated", true);
            verifyNoInteractions(creation);
        }
    }
    @Test void exportsOnlyAssociatedBusinessAnswersFromCommonRecords() throws Exception {
        try (var service = service()) {
            when(queries.get(CALLER, "batch-checks", "task")).thenReturn(entry("task", "terminal"));
            var items = new LinkedHashMap<String, TaskItem>();
            var records = new ArrayList<String>();
            int index = 0;
            for (String kind : List.of("registered", "unregistered", "bad-json", "no-answer", "wrong-number", "no-item", "no-number", "wrong-id", "wrong-group", "wrong-event")) {
                String number = "+86123" + index++, id = numberId(number);
                var payload = kind.equals("no-number") ? Map.<String, Object>of() : Map.<String, Object>of("number", number);
                if (!kind.equals("no-item")) items.put(id, new TaskItem(kind.equals("wrong-id") ? "another" : id,
                        kind.equals("wrong-event") ? "extension.worker.other" : "extension.worker.app.registration.check", 1L, payload, 5, 600_000L, new WorkerQuery("worker.any", Map.of())));
                var content = new LinkedHashMap<String, Object>(Map.of("number", number, "workerGroupId", "app-a-sim",
                        "workerId", "worker", "registered", !kind.equals("unregistered"), "simulatedDelayMillis", 2));
                if (kind.equals("no-answer")) content.remove("registered");
                if (kind.equals("no-number")) content.remove("number");
                if (kind.equals("wrong-group")) content.put("workerGroupId", "another-group");
                if (kind.equals("wrong-number")) content.put("number", "+86124");
                records.add(Jsons.toJson(Map.of("messageId", id, "opaqueResultPayload", kind.equals("bad-json") ? "not-json" : Jsons.toJson(content))));
            }
            doAnswer(call -> {
                java.util.function.Consumer<com.xa.mass.server.task.result.TaskResultRecord> consumer = call.getArgument(2);
                for (String line : records) {
                    var record = Jsons.parseObject(line);
                    String id = (String) record.get("messageId");
                    consumer.accept(new com.xa.mass.server.task.result.TaskResultRecord(id,
                            com.xa.mass.kernel.task.TaskRuntime.TaskItemResult.succeeded((String) record.get("opaqueResultPayload")), items.get(id)));
                }
                return null;
            }).when(exports).forEachResult(eq(CALLER), eq("task"), any());
            for (String filter : List.of("all", "matched", "unmatched")) {
                var csv = service.export(CALLER, "task", filter);
                try {
                    assertThat(csv.count()).isEqualTo(filter.equals("all") ? 2L : 1L);
                    var lines = Files.readAllLines(csv.file(), StandardCharsets.UTF_8);
                    assertThat(lines).hasSize((int) csv.count() + 1);
                    assertThat(lines.get(1)).startsWith("\"'+86123");
                    if (!filter.equals("all")) assertThat(lines.get(1)).contains(filter.equals("matched") ? "\"满足\"" : "\"不满足\"");
                } finally { Files.deleteIfExists(csv.file()); }
            }
        }
    }

    @Test void carrierImportsItsSavedProtocolAndExportsOnlyValidPositiveAndNegativeAnswers() throws Exception {
        try (var service = service()) {
            var meta = metadata();
            meta.put("checkId", "original-carrier"); meta.put("checkType", BatchCheckContracts.ORIGINAL_CARRIER);
            meta.put("checkLabel", "Carrier fixture"); meta.put("checkTypeLabel", "原始运营商识别");
            meta.put("contractParameters", "{}"); meta.put("eventCode", "extension.worker.phonenumber.original-carrier");
            meta.put("workerSelector", "{\"executorName\":\"worker.any\",\"input\":{}}");
            var view = new TaskView("carrier", "batch-checks", "scenario-phone-number-workers", "CLOSE_WHEN_IDLE",
                    List.of(), Map.of(), "carrier", meta);
            when(queries.get(CALLER, "batch-checks", "carrier")).thenReturn(new ProjectTaskQueryService.Entry("carrier", 1L, view, "pre_review", null));
            service.importSeeds(CALLER, "carrier", file("8613800000000"));
            verify(data).importFiniteTaskItems(eq(CALLER), eq("batch-checks"), eq("carrier"), argThat(items ->
                    items.size() == 1 && items.getFirst().payload().equals(Map.of("rawNumber", "+8613800000000"))
                            && items.getFirst().eventCode().equals("extension.worker.phonenumber.original-carrier")));
            var entries = new ArrayList<TaskDataService.ResultEntry>();
            for (int i = 0; i < 5; i++) {
                String number = "+861380000000" + i;
                var item = new TaskItem(numberId(number), meta.get("eventCode"), 1L, Map.of("rawNumber", number), 5,
                        600_000L, new WorkerQuery("worker.any", Map.of()));
                var content = new HashMap<String,Object>(Map.of("input", number, "possible", true, "valid", true,
                        "originalCarrier", i == 0 ? "China Mobile" : ""));
                if (i == 2) { content.put("valid", false); content.put("error", "INVALID_PHONE_NUMBER"); content.remove("originalCarrier"); }
                if (i == 3) content.remove("originalCarrier");
                entries.add(new TaskDataService.ResultEntry(numberId(number), item,
                        i == 4 ? TaskItemResultResponse.failed() : TaskItemResultResponse.succeeded(Jsons.toJson(content))));
            }
            when(data.previewTaskResults(CALLER, "carrier")).thenReturn(new TaskDataService.ResultPreview(entries, false));
            var rows = (List<Map<String,Object>>) service.results(CALLER, "carrier").get("results");
            assertThat(rows.get(0)).containsEntry("matched", true).doesNotContainKeys("registered", "workerId", "workerGroupId");
            assertThat(rows.get(1)).containsEntry("matched", false);
            assertThat(rows.get(2)).containsEntry("matched", false);
            assertThat(rows.get(3)).containsKey("contentError").doesNotContainKey("matched");
            assertThat(rows.get(4)).containsEntry("resultStatus", "failed").doesNotContainKey("matched");
            doAnswer(call -> {
                java.util.function.Consumer<com.xa.mass.server.task.result.TaskResultRecord> consumer = call.getArgument(2);
                for (var entry : entries) consumer.accept(new com.xa.mass.server.task.result.TaskResultRecord(entry.messageId(),
                        entry.result().status() == TaskItemResultStatus.FAILED ? com.xa.mass.kernel.task.TaskRuntime.TaskItemResult.failed()
                                : com.xa.mass.kernel.task.TaskRuntime.TaskItemResult.succeeded(entry.result().opaqueResultPayload()), entry.item()));
                return null;
            }).when(exports).forEachResult(eq(CALLER), eq("carrier"), any());
            for (String filter : List.of("all", "matched", "unmatched")) {
                var csv = service.export(CALLER, "carrier", filter);
                try {
                    assertThat(csv.count()).isEqualTo(filter.equals("all") ? 3 : filter.equals("matched") ? 1 : 2);
                    String text = Files.readString(csv.file());
                    assertThat(text).contains("原始运营商", "识别说明").doesNotContain("+8613800000003", "+8613800000004");
                    if (!filter.equals("matched")) assertThat(text).contains("INVALID_PHONE_NUMBER", "NO_CARRIER_MAPPING");
                } finally { Files.deleteIfExists(csv.file()); }
            }
            assertThatThrownBy(() -> service.export(CALLER, "carrier", "registered")).isInstanceOfSatisfying(BatchCheckTaskService.RequestFailure.class,
                    failure -> assertThat(failure.status).isEqualTo(400));
        }
    }

    @Test @SuppressWarnings("unchecked")
    void exposesTargetDimensionsAndRoutesWorkerTargetThroughMatchingAdmission() {
        var matching = mock(com.xa.mass.workermatching.WorkerMatchingCatalog.class);
        var meta = new com.xa.mass.workermatching.WorkerMatchingCatalog.TargetPoolMeta(
                List.of(
                        new com.xa.mass.workermatching.buckets.TupleBuckets.Dimension(
                                "country", com.xa.mass.workermatching.buckets.TupleBuckets.Source.WORKER, "country", true),
                        new com.xa.mass.workermatching.buckets.TupleBuckets.Dimension(
                                "device", com.xa.mass.workermatching.buckets.TupleBuckets.Source.WORKER, "device", true)
                ),
                "batchCheckCooldownUntil"
        );
        when(matching.capabilities("app-a-sim")).thenReturn(new com.xa.mass.workermatching.WorkerMatchingCatalog.Capabilities(
                Set.of("any", "batch-check-target"),
                List.of(
                        new com.xa.mass.workermatching.WorkerMatchingCatalog.FunctionCapability("worker.any", "any"),
                        new com.xa.mass.workermatching.WorkerMatchingCatalog.FunctionCapability("worker.batch-check.target", "batch-check-target")
                )
        ));
        when(matching.capabilities("demo-sim")).thenReturn(new com.xa.mass.workermatching.WorkerMatchingCatalog.Capabilities(
                Set.of("any"),
                List.of(new com.xa.mass.workermatching.WorkerMatchingCatalog.FunctionCapability("worker.any", "any"))
        ));
        when(matching.targetPoolMeta("batch-check-target")).thenReturn(meta);
        when(matching.normalizeQuery(eq("app-a-sim"), any())).thenAnswer(inv -> {
            WorkerQuery q = inv.getArgument(1);
            var map = (Map<String, ?>) q.input();
            if (map.containsKey("unknown")) throw new IllegalArgumentException("unknown dimension: unknown");
            return q;
        });
        when(matching.normalizeRefill(eq("app-a-sim"), anyList())).thenAnswer(inv -> inv.getArgument(1));
        when(creation.createForRequest(eq(CALLER), eq("batch-checks"), any(), anyString())).thenReturn(new TaskCreateResponse("task-target"));

        var baseSettings = BatchCheckTestSettings.settings();
        var pinnedChecks = new LinkedHashMap<>(baseSettings.checks());
        var appA = baseSettings.requireCheck("app-a-registration");
        pinnedChecks.put("app-a-pinned-device", new BatchCheckSettings.Check(
                "App A Android Only",
                "app-a-sim",
                new BatchCheckSettings.Execution(
                        appA.execution().eventCode(),
                        List.of(RefillTarget.of("batch-check-target", new EligibilityQuery(Map.of("device", List.of("android"))), 100)),
                        new WorkerQuery("worker.batch-check.target", Map.of("device", List.of("android"))),
                        1
                ),
                appA.checkType(),
                appA.parameters(),
                1L
        ));
        var settings = new BatchCheckSettings(baseSettings.typeDefaults(), pinnedChecks);

        var targetPools = new TargetPoolAdmissionService(matching);

        try (var service = new BatchCheckTaskService(projects, queries, creation, data, operations, exports,
                settings, BatchCheckTestSettings.contracts(), mock(BatchCheckCredits.class), targetPools,
                Clock.fixed(Instant.parse("2026-09-18T01:00:00Z"), ZoneOffset.UTC))) {
            service.start();

            // Catalog exposes targetDimensions for TargetPool checks and empty list for any-pool checks
            var catalogChecks = (List<Map<String, Object>>) service.catalog().get("checks");
            var appACatalog = catalogChecks.stream().filter(c -> "app-a-registration".equals(c.get("checkId"))).findFirst().orElseThrow();
            var carrierCatalog = catalogChecks.stream().filter(c -> "original-carrier".equals(c.get("checkId"))).findFirst().orElseThrow();
            var pinnedCatalog = catalogChecks.stream().filter(c -> "app-a-pinned-device".equals(c.get("checkId"))).findFirst().orElseThrow();
            assertThat((List<Map<String, Object>>) appACatalog.get("targetDimensions")).hasSize(2)
                    .extracting(d -> d.get("name")).containsExactly("country", "device");
            assertThat((List<?>) carrierCatalog.get("targetDimensions")).isEmpty();
            assertThat((List<Map<String, Object>>) pinnedCatalog.get("targetDimensions")).filteredOn(d -> "device".equals(d.get("name")))
                    .singleElement().satisfies(d -> assertThat(d.get("pinnedValues")).isEqualTo(List.of("android")));

            // Valid multi-attribute workerTarget merges into refill & workerSelector and writes metadata.workerTarget
            var targeted = request();
            targeted.put("requestId", "req-target-1");
            targeted.put("workerTarget", Map.of("country", List.of("US", "GB"), "device", List.of("android")));
            service.create(CALLER, targeted);

            var captor = org.mockito.ArgumentCaptor.forClass(TaskCreateRequest.class);
            var fpCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(creation).createForRequest(eq(CALLER), eq("batch-checks"), captor.capture(), fpCaptor.capture());
            var created = captor.getValue();
            assertThat(created.refill().getFirst().target().query())
                    .containsEntry("country", List.of("GB", "US"))
                    .containsEntry("device", List.of("android"));
            assertThat(created.metadata().get("workerTarget"))
                    .isEqualTo("{\"country\":[\"GB\",\"US\"],\"device\":[\"android\"]}");
            assertThat(Jsons.parseObject(created.metadata().get("workerSelector")).get("input"))
                    .isEqualTo(Map.of("country", List.of("GB", "US"), "device", List.of("android")));

            // Different workerTarget produces different creation fingerprint
            var otherTarget = request();
            otherTarget.put("workerTarget", Map.of("country", List.of("CN")));
            assertThat(BatchCheckSpecification.parse(CALLER, targeted).fingerprint())
                    .isNotEqualTo(BatchCheckSpecification.parse(CALLER, otherTarget).fingerprint())
                    .isNotEqualTo(BatchCheckSpecification.parse(CALLER, request()).fingerprint());

            // Non-TargetPool check rejects workerTarget with 400
            var carrierTargeted = new LinkedHashMap<String, Object>(Map.of(
                    "requestId", "req-carrier-bad", "checkId", "original-carrier", "country", "CN",
                    "workerTarget", Map.of("country", List.of("US"))));
            assertThatThrownBy(() -> service.create(CALLER, carrierTargeted))
                    .isInstanceOfSatisfying(BatchCheckTaskService.RequestFailure.class, f -> assertThat(f.status).isEqualTo(400));

            // Unknown dimension rejected via Matching normalizeQuery with 400
            var unknownDim = request();
            unknownDim.put("workerTarget", Map.of("unknown", List.of("x")));
            assertThatThrownBy(() -> service.create(CALLER, unknownDim))
                    .isInstanceOfSatisfying(BatchCheckTaskService.RequestFailure.class, f -> assertThat(f.status).isEqualTo(400));

            // Overriding admin-pinned dimension is rejected with 400
            var overridePinned = new LinkedHashMap<String, Object>(Map.of(
                    "requestId", "req-pin-bad", "checkId", "app-a-pinned-device", "country", "CN",
                    "workerTarget", Map.of("device", List.of("ios"))));
            assertThatThrownBy(() -> service.create(CALLER, overridePinned))
                    .isInstanceOfSatisfying(BatchCheckTaskService.RequestFailure.class, f -> assertThat(f.status).isEqualTo(400));

            // Narrowing unpinned dimension alongside pinned dimension succeeds
            var narrowUnpinned = new LinkedHashMap<String, Object>(Map.of(
                    "requestId", "req-pin-ok", "checkId", "app-a-pinned-device", "country", "CN",
                    "workerTarget", Map.of("country", List.of("US"))));
            service.create(CALLER, narrowUnpinned);
        }
    }
}
