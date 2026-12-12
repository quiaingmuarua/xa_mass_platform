package com.xa.mass.workersimulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.javase.JavaWorkerManager;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import com.xa.mass.workerdelivery.json.Jsons;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerSimulatorControlServerTest {

    private static final String GROUP = "scenario-group";
    private static final String INVENTORY = "client-1.jsonl";
    private static final String CLIENT = INVENTORY + ":1";

    @TempDir
    Path temporaryDirectory;

    private JavaWorkerManager manager;
    private WorkerSimulator workers;
    private WorkerSimulatorScheduledStops scheduledStops;
    private WorkerSimulatorControlServer server;
    private HttpClient http;

    @BeforeEach
    void startControlServer() throws Exception {
        temporaryDirectory = temporaryDirectory.toRealPath();
        Path root = temporaryDirectory.resolve("data/scenario-workers");
        Path group = root.resolve(GROUP);
        Files.createDirectories(group);
        List<String> records = new java.util.ArrayList<>();
        for (int line = 1; line <= 100; line++) {
            records.add(Jsons.toJson(Map.of(
                        "schemaVersion", 2,
                        "workerProperties", Map.of(
                                "labInventoryKey", INVENTORY,
                                "labInventoryLine", Integer.toString(line),
                                "labSlot", Integer.toString(line)
                        )
            )));
        }
        Files.writeString(
                group.resolve(INVENTORY),
                String.join("\n", records) + "\n",
                StandardCharsets.UTF_8
        );

        manager = mock(JavaWorkerManager.class);
        when(manager.snapshot(anyString())).thenReturn(
                new WorkerLifecycle.Snapshot(
                WorkerLifecycle.State.STOPPED,
                "worker-1",
                null,
                null
        ));
        WorkerSimulatorCommandCheckpoints checkpoints =
                new WorkerSimulatorCommandCheckpoints();
        WorkerEventDefinition<?> definition =
                StringUtilityWorkerEvents.definitions().get(0);
        WorkerEventDefinition<?> checkpointDefinition =
                WorkerSimulatorLabEvents.checkpoint(checkpoints);
        workers = new WorkerSimulator(
                URI.create("http://127.0.0.1:18082"),
                root.toString(),
                0,
                SimulatorTestConfig.groups(Jsons.toJson(Map.of(
                        GROUP,
                        Map.of("events", List.of(
                                definition.eventName(),
                                checkpointDefinition.eventName()
                        ))
                ))),
                Map.of(
                        definition.eventName(), definition,
                        checkpointDefinition.eventName(), checkpointDefinition
                ),
                (runtimeApiBaseUrl, preparedGroup) -> manager,
                checkpoints,
                new WorkerSimulatorExecutionWitnesses()
        , com.xa.mass.workersimulator.messaging.MessageSettings.defaults(), null);
        workers.start(WorkerSimulatorStartupPlan.parse("""
                {
                  "initialWorkers":[],
                  "scheduledStops":[]
                }
                """));
        scheduledStops = new WorkerSimulatorScheduledStops(workers);
        server = WorkerSimulatorControlServer.open(
                0,
                workers,
                scheduledStops
        );
        server.start();
        http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    @AfterEach
    void closeControlServer() {
        if (server != null) {
            server.close();
        }
        if (scheduledStops != null) {
            scheduledStops.close();
        }
        if (workers != null) {
            workers.close();
        }
    }

    @Test
    void servesSelfContainedLabConsoleOnExactRoutes() throws Exception {
        HttpResponse<String> console = request("GET", "/lab", null);

        assertThat(console.statusCode()).isEqualTo(200);
        assertThat(console.headers().firstValue("Content-Type"))
                .hasValue("text/html; charset=utf-8");
        assertThat(console.headers().firstValue("Cache-Control"))
                .hasValue("no-store");
        assertThat(console.headers().firstValue("X-Content-Type-Options"))
                .hasValue("nosniff");
        assertThat(console.headers().firstValue("Content-Security-Policy"))
                .hasValueSatisfying(value -> assertThat(value)
                        .contains("connect-src 'self'", "frame-ancestors 'none'"));
        assertThat(console.body())
                .contains(
                        "Worker Simulator",
                        "/lab/v1/workers",
                        "Save properties",
                        "设备输入",
                        "Schedule stop"
                )
                .doesNotContain(
                        "https://",
                        "http://",
                        "<script src=",
                        "<link rel=\"stylesheet\""
                );

        assertThat(request("GET", "/lab/", null).statusCode())
                .isEqualTo(200);
        HttpResponse<String> wrongMethod = request("POST", "/lab", null);
        assertThat(wrongMethod.statusCode()).isEqualTo(405);
        assertThat(wrongMethod.headers().firstValue("Allow"))
                .hasValue("GET");
        assertThat(request("GET", "/lab/not-found", null).statusCode())
                .isEqualTo(404);
    }

    @Test
    void witnessReadIsBoundedAndReadOnly() throws Exception {
        assertThat(request("GET", "/lab/v1/execution-witnesses?after=0&limit=100", null).statusCode()).isEqualTo(200);
        for (String query : List.of("after=-1", "after=1", "limit=101", "after=0&after=0", "unknown=1")) {
            assertThat(request("GET", "/lab/v1/execution-witnesses?" + query, null).statusCode()).isEqualTo(400);
        }
        assertThat(request("POST", "/lab/v1/execution-witnesses", "{}").statusCode()).isEqualTo(405);
        assertThat(request("GET", "/lab/v1/execution-witnesses/extra", null).statusCode()).isEqualTo(404);
    }

    @Test
    void exposesInventoryControlsAndAtomicStateReplacement()
            throws Exception {
        HttpResponse<String> list = request("GET", "/lab/v1/workers", null);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains(CLIENT).doesNotContain(
                "workerProperties"
        );

        HttpResponse<String> single = request(
                "GET",
                workerPath(),
                null
        );
        assertThat(single.statusCode()).isEqualTo(200);
        assertThat(single.body()).contains("workerProperties", "labSlot");

        assertThat(request("POST", workerPath() + ":start", null)
                .statusCode()).isEqualTo(202);
        assertThat(request("POST", workerPath() + ":stop", null)
                .statusCode()).isEqualTo(202);
        verify(manager).prepareAndStart(List.of(CLIENT));
        verify(manager).stop(CLIENT);

        String replacement = Jsons.toJson(Map.of(
                "schemaVersion", 2,
                "workerProperties", Map.of(
                        "labInventoryKey", INVENTORY,
                        "labInventoryLine", "1",
                        "labSlot", "41"
                )
        ));
        HttpResponse<String> replaced = request(
                "PUT",
                workerPath(),
                replacement
        );
        assertThat(replaced.statusCode()).isEqualTo(200);
        assertThat(replaced.body()).contains("41");
        verify(manager, never()).reportProperties(anyString());
        verify(manager, never()).reportProperties(anyString(), org.mockito.ArgumentMatchers.anyMap());

        assertThat(request(
                "GET",
                "/lab/v1/workers/" + GROUP + "/missing",
                null
        ).statusCode()).isEqualTo(404);
        assertThat(request(
                "GET",
                "/lab/v1/workers/" + GROUP + "/%2e%2e",
                null
        ).statusCode()).isEqualTo(400);
    }

    @Test
    void schedulesRejectsDuplicatesAndCancelsIdempotently()
            throws Exception {
        String body = Jsons.toJson(Map.of("delayMillis", 60_000));
        assertThat(request(
                "POST",
                workerPath() + ":schedule-stop",
                body
        ).statusCode()).isEqualTo(202);
        assertThat(request(
                "POST",
                workerPath() + ":schedule-stop",
                body
        ).statusCode()).isEqualTo(409);
        assertThat(request(
                "DELETE",
                workerPath() + ":scheduled-stop",
                null
        ).statusCode()).isEqualTo(204);
        assertThat(request(
                "DELETE",
                workerPath() + ":scheduled-stop",
                null
        ).statusCode()).isEqualTo(204);
    }

    @Test
    void startReportsConflictWhilePriorStopIsStillConverging()
            throws Exception {
        doThrow(new IllegalStateException("still stopping"))
                .when(manager)
                .prepareAndStart(List.of(CLIENT));

        HttpResponse<String> response = request(
                "POST",
                workerPath() + ":start",
                null
        );

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).contains("state_conflict");
    }

    @Test
    void slowPrepareDoesNotBlockAStopRequestForTheSameWorker()
            throws Exception {
        CountDownLatch prepareEntered = new CountDownLatch(1);
        CountDownLatch releasePrepare = new CountDownLatch(1);
        doAnswer(invocation -> {
            prepareEntered.countDown();
            if (!releasePrepare.await(2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Prepare was not released");
            }
            return null;
        }).when(manager).prepareAndStart(List.of(CLIENT));

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> starting = caller.submit(() ->
                    request("POST", workerPath() + ":start", null));
            assertThat(prepareEntered.await(1, TimeUnit.SECONDS)).isTrue();

            HttpResponse<String> stopped = request(
                    "POST",
                    workerPath() + ":stop",
                    null
            );
            assertThat(stopped.statusCode()).isEqualTo(202);
            verify(manager).stop(CLIENT);

            releasePrepare.countDown();
            assertThat(starting.get(1, TimeUnit.SECONDS).statusCode())
                    .isEqualTo(202);
        } finally {
            releasePrepare.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void batchStopAcceptsOneAndOneHundredCoordinates() throws Exception {
        HttpResponse<String> one = request(
                "POST",
                "/lab/v1/workers:stop",
                batchStopBody(1)
        );

        assertThat(one.statusCode()).isEqualTo(202);
        assertThat(one.body()).contains("\"acceptedCount\":1");
        verify(manager).stop(CLIENT);

        clearInvocations(manager);
        HttpResponse<String> hundred = request(
                "POST",
                "/lab/v1/workers:stop",
                batchStopBody(100)
        );

        assertThat(hundred.statusCode()).isEqualTo(202);
        assertThat(hundred.body()).contains("\"acceptedCount\":100");
        verify(manager, times(100)).stop(anyString());
    }

    @Test
    void batchStopValidatesEveryCoordinateBeforeMutation() throws Exception {
        String duplicate = Jsons.toJson(List.of(
                coordinate(CLIENT),
                coordinate(CLIENT)
        ));
        assertThat(request(
                "POST",
                "/lab/v1/workers:stop",
                duplicate
        ).statusCode()).isEqualTo(400);

        assertThat(request(
                "POST",
                "/lab/v1/workers:stop",
                batchStopBody(101)
        ).statusCode()).isEqualTo(400);

        String unknown = Jsons.toJson(List.of(
                coordinate(CLIENT),
                coordinate("missing.jsonl:1")
        ));
        assertThat(request(
                "POST",
                "/lab/v1/workers:stop",
                unknown
        ).statusCode()).isEqualTo(404);
        verify(manager, never()).stop(anyString());
    }

    @Test
    void batchStopDoesNotHoldTheInventoryGateDuringManagerCalls()
            throws Exception {
        CountDownLatch stopEntered = new CountDownLatch(1);
        CountDownLatch releaseStop = new CountDownLatch(1);
        doAnswer(invocation -> {
            stopEntered.countDown();
            if (!releaseStop.await(2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Stop was not released");
            }
            return null;
        }).when(manager).stop(CLIENT);

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> stopping = caller.submit(() ->
                    request(
                            "POST",
                            "/lab/v1/workers:stop",
                            batchStopBody(1)
                    ));
            assertThat(stopEntered.await(1, TimeUnit.SECONDS)).isTrue();

            assertThat(request("GET", workerPath(), null).statusCode())
                    .isEqualTo(200);

            releaseStop.countDown();
            assertThat(stopping.get(1, TimeUnit.SECONDS).statusCode())
                    .isEqualTo(202);
        } finally {
            releaseStop.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void armsReadsAndReleasesCommandCheckpoint() throws Exception {
        String path = workerPath() + ":command-checkpoint";
        String body = Jsons.toJson(Map.of(
                "checkpointToken", "checkpoint-1",
                "maximumHoldMillis", 30_000
        ));

        HttpResponse<String> armed = request("PUT", path, body);
        assertThat(armed.statusCode()).isEqualTo(201);
        assertThat(armed.body()).contains(
                "checkpoint-1",
                "ARMED"
        );
        assertThat(request("PUT", path, body).statusCode()).isEqualTo(409);
        assertThat(request("GET", path, null).statusCode()).isEqualTo(200);
        assertThat(request("DELETE", path, null).statusCode())
                .isEqualTo(204);
        assertThat(request("GET", path, null).statusCode()).isEqualTo(404);
    }

    @Test
    void scheduledStopFiresOnceAndCancelledStopDoesNotFire()
            throws Exception {
        assertThat(scheduledStops.schedule(GROUP, CLIENT, 200)).isTrue();
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (scheduledStops.scheduledStopAtEpochMillis(GROUP, CLIENT)
                != null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(scheduledStops.scheduledStopAtEpochMillis(GROUP, CLIENT))
                .isNull();
        // The due-map entry is removed before the asynchronous stop callback executes.
        verify(manager, org.mockito.Mockito.timeout(1000).times(1)).stop(CLIENT);

        assertThat(scheduledStops.schedule(GROUP, CLIENT, 500)).isTrue();
        assertThat(scheduledStops.cancel(GROUP, CLIENT)).isTrue();
        Thread.sleep(600);

        verify(manager, times(1)).stop(CLIENT);
    }

    private HttpResponse<String> request(
            String method,
            String path,
            String body
    ) throws Exception {
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        HttpRequest request = HttpRequest.newBuilder(
                        server.baseUri().resolve(path)
                )
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .method(method, publisher)
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void persistsBeforePublishingDeltasAndFullReplacementWithoutTouchingOtherRows() throws Exception {
        running();
        List<String> before = Files.readAllLines(inventoryPath());
        Map<String, String> delta = Map.of("sequence", "1", "empty", "");
        when(manager.reportProperties(CLIENT, delta)).thenAnswer(call -> {
            assertThat(workers.workerSnapshot(GROUP, CLIENT, true).workerProperties())
                    .containsAllEntriesOf(delta).containsEntry("labSlot", "1");
            return true;
        });
        assertThat(Jsons.parseObject(propertyInput("properties.update", workerPath(),
                Jsons.toJson(delta)).body()))
                .isEqualTo(Map.of("persisted", true, "sendAccepted", true));
        Map<String, String> replacement = Map.of(
                "labInventoryKey", INVENTORY, "labInventoryLine", "1");
        when(manager.reportProperties(CLIENT)).thenAnswer(call -> {
            assertThat(workers.workerSnapshot(GROUP, CLIENT, true).workerProperties())
                    .isEqualTo(replacement);
            return true;
        });
        assertThat(propertyInput("properties.replace", workerPath(),
                Jsons.toJson(replacement)).statusCode()).isEqualTo(200);
        assertThat(Files.readAllLines(inventoryPath()).subList(1, 100))
                .isEqualTo(before.subList(1, 100));
        verify(manager).reportProperties(CLIENT, delta);
        verify(manager).reportProperties(CLIENT);
        verify(manager, never()).prepareAndStart(org.mockito.ArgumentMatchers.anyList());
        verify(manager, never()).stop(anyString());
    }

    @Test
    void rejectedSendRetainsFileAndReleasesGateWithoutRetry() throws Exception {
        running();
        Map<String, String> delta = Map.of("changed", "persisted");
        when(manager.reportProperties(CLIENT, delta)).thenReturn(false);
        HttpResponse<String> response = propertyInput("properties.update", workerPath(), Jsons.toJson(delta));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(Jsons.parseObject(response.body()))
                .isEqualTo(Map.of("persisted", true, "sendAccepted", false));
        assertThat(workers.workerSnapshot(GROUP, CLIENT, true).workerProperties())
                .containsAllEntriesOf(delta);
        verify(manager, times(1)).reportProperties(CLIENT, delta);
        assertThat(propertyInput("properties.update", workerPath(), "{}").statusCode()).isEqualTo(200);
    }

    @Test
    void publicationConflictDoesNotQueueAndDoesNotBlockOtherRowsOrStopOrShutdown() throws Exception {
        running();
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(manager.reportProperties(CLIENT, Map.of("changed", "yes"))).thenAnswer(call -> {
            sending.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test publication was not released");
            }
            return false;
        });
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<HttpResponse<String>> publishing = callers.submit(() -> propertyInput("properties.update", workerPath(), "{\"changed\":\"yes\"}"));
            try {
                assertThat(sending.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(propertyInput("properties.update", workerPath(), "{}").statusCode()).isEqualTo(409);
                assertThat(propertyInput("properties.replace", workerPath(), "{}").statusCode()).isEqualTo(409);
                assertThat(request("PUT", workerPath(), "{}").statusCode()).isEqualTo(409);
                String secondPath = "/lab/v1/workers/" + GROUP + "/" + INVENTORY + ":2";
                assertThat(propertyInput("properties.update", secondPath, "{\"other\":\"yes\"}")
                        .statusCode()).isEqualTo(200);
                assertThat(workers.workerSnapshot(GROUP, CLIENT, true).workerProperties())
                        .containsEntry("changed", "yes").doesNotContainKey("other");
                assertThat(request("POST", workerPath() + ":stop", null).statusCode()).isEqualTo(202);
                callers.submit(workers::close).get(1, TimeUnit.SECONDS);
                verify(manager).close();
            } finally {
                release.countDown();
            }
            assertThat(publishing.get(1, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void closingControlListenerDoesNotWaitForAnInFlightPublication() throws Exception {
        running();
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(manager.reportProperties(CLIENT, Map.of())).thenAnswer(call -> {
            sending.countDown();
            boolean released = false;
            while (!released) {
                try {
                    released = release.await(5, TimeUnit.SECONDS);
                    if (!released) {
                        throw new IllegalStateException("Test publication was not released");
                    }
                } catch (InterruptedException ignored) {
                    // Model a send that does not finish just because its caller is interrupted.
                }
            }
            return false;
        });
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            callers.submit(() -> propertyInput("properties.update", workerPath(), "{}"));
            try {
                assertThat(sending.await(1, TimeUnit.SECONDS)).isTrue();
                callers.submit(() -> {
                    server.close();
                    workers.close();
                }).get(1, TimeUnit.SECONDS);
                verify(manager).close();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void rejectsInvalidPropertiesCoordinatesUnknownAndStoppedWorkersBeforeSending() throws Exception {
        assertThat(propertyInput("properties.update", workerPath(), "{}").statusCode()).isEqualTo(409);
        running();
        List<String> before = Files.readAllLines(inventoryPath());
        for (String body : List.of("{\"x\":1}", "{\"x\":null}", "[]",
                "{\"labInventoryLine\":\"2\"}", "{\"clientWorkerKey\":\"invalid\"}")) {
            assertThat(propertyInput("properties.update", workerPath(), body).statusCode()).isEqualTo(400);
        }
        assertThat(propertyInput("properties.replace", workerPath(), "{\"labInventoryKey\":\"wrong\"}").statusCode()).isEqualTo(400);
        assertThat(propertyInput("properties.update", "/lab/v1/workers/missing/missing", "{}").statusCode())
                .isEqualTo(404);
        when(manager.desiredRunning(CLIENT)).thenReturn(false);
        assertThat(propertyInput("properties.update", workerPath(), "{}").statusCode()).isEqualTo(409);
        assertThat(Files.readAllLines(inventoryPath())).isEqualTo(before);
        verify(manager, never()).reportProperties(anyString());
        verify(manager, never()).reportProperties(anyString(), org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    void sendExceptionKeepsPersistedStateAndReleasesGate() throws Exception {
        running();
        when(manager.reportProperties(CLIENT, Map.of("changed", "yes")))
                .thenThrow(new RuntimeException("SDK failure"));
        assertThat(propertyInput("properties.update", workerPath(), "{\"changed\":\"yes\"}")
                .statusCode()).isEqualTo(500);
        assertThat(workers.workerSnapshot(GROUP, CLIENT, true).workerProperties())
                .containsEntry("changed", "yes");
        assertThat(propertyInput("properties.update", workerPath(), "{}").statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> propertyInput(String eventName, String path, String payload) throws Exception {
        return request("POST", path + ":inputs", "{\"eventName\":\"" + eventName + "\",\"payload\":" + payload + "}");
    }

    @Test
    void inputsDescribeInstalledCapabilitiesAndRejectMalformedAndRetiredRoutes() throws Exception {
        var descriptions = Jsons.parseArray(request("GET", workerPath() + ":inputs", null).body());
        assertThat(descriptions).hasSize(2);
        assertThat(descriptions.stream().map(item -> (String) ((Map<?, ?>) item).get("eventName")))
                .containsExactly("properties.update", "properties.replace");
        assertThat(((Map<?, ?>) descriptions.get(1)).get("payloadExample").toString())
                .doesNotContain("labInventoryKey", "labInventoryLine");
        for (String body : List.of("{}", "[]", "{\"eventName\":null,\"payload\":{}}",
                "{\"eventName\":\"properties.update\",\"payload\":null}",
                "{\"eventName\":\"properties.update\",\"payload\":{},\"forward\":\"x\"}",
                "{\"eventName\":\"uninstalled.input\",\"payload\":{\"text\":\"x\"}}",
                "{\"eventName\":\"message.read\",\"payload\":{\"messageId\":\"x\"}}",
                "{\"eventName\":\"platform.worker.properties.updated\",\"payload\":{}}")) {
            assertThat(request("POST", workerPath() + ":inputs", body).statusCode()).isEqualTo(400);
        }
        assertThat(request("POST", workerPath() + ":inputs?x=1", "{}").statusCode()).isEqualTo(400);
        assertThat(request("GET", workerPath() + ":messages?limit=1", null).statusCode()).isEqualTo(400);
        for (String method : List.of("PATCH", "PUT", "GET")) {
            assertThat(request(method, workerPath() + ":properties", "{}").statusCode()).isEqualTo(404);
        }
        verify(manager, never()).reportProperties(anyString());
        verify(manager, never()).reportProperties(anyString(), org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    void emptyReplacementPreservesOnlyPhysicalCoordinatesAndDoesNotPrepare() throws Exception {
        running();
        assertThat(propertyInput("properties.replace", workerPath(), "{}").statusCode()).isEqualTo(200);
        assertThat(workers.workerSnapshot(GROUP, CLIENT, true).workerProperties())
                .isEqualTo(Map.of("labInventoryKey", INVENTORY, "labInventoryLine", "1"));
        verify(manager).reportProperties(CLIENT);
        verify(manager, never()).prepareAndStart(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void oversizedDeviceInputDoesNotPersistOrPublish() throws Exception {
        running();
        var before = Files.readAllLines(inventoryPath());
        assertThat(propertyInput("properties.update", workerPath(), Jsons.toJson(Map.of("large", "x".repeat(65_536))))
                .statusCode()).isEqualTo(400);
        assertThat(request("POST", workerPath() + ":inputs", " ".repeat(1_000_001)).statusCode()).isEqualTo(400);
        assertThat(Files.readAllLines(inventoryPath())).isEqualTo(before);
        verify(manager, never()).reportProperties(anyString());
        verify(manager, never()).reportProperties(anyString(), org.mockito.ArgumentMatchers.anyMap());
    }

    private void running() {
        when(manager.desiredRunning(anyString())).thenReturn(true);
        when(manager.snapshot(anyString())).thenReturn(new WorkerLifecycle.Snapshot(
                WorkerLifecycle.State.RUNNING, "worker-1", null, null));
    }

    private Path inventoryPath() {
        return temporaryDirectory.resolve("data/scenario-workers").resolve(GROUP).resolve(INVENTORY);
    }

    private static String workerPath() {
        return "/lab/v1/workers/" + GROUP + "/" + CLIENT;
    }

    private static String batchStopBody(int count) {
        List<Map<String, Object>> coordinates = new java.util.ArrayList<>();
        for (int line = 1; line <= count; line++) {
            coordinates.add(coordinate(INVENTORY + ":" + line));
        }
        return Jsons.toJson(coordinates);
    }

    private static Map<String, Object> coordinate(String labWorkerKey) {
        return Map.of(
                "workerGroupId", GROUP,
                "labWorkerKey", labWorkerKey
        );
    }
}
