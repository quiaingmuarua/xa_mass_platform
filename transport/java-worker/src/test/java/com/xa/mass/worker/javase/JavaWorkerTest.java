package com.xa.mass.worker.javase;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_IDENTIFY_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.WORKER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerManagementEventDefinitions;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import okhttp3.WebSocketListener;

class JavaWorkerTest {

    private static final String WORKER_ID =
            "server-issued-worker-id";
    private static final String PREPARE_PATH = "/api/v1/worker-groups/group-1/workers:prepare";
    private static final String SOCKET_PATH = "/api/v1/worker-delivery/websocket";

    private MockWebServer server;
    private JavaWorker worker;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (worker != null) {
            worker.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    void injectsFixedClientKeyAndDelegatesEachStartToSharedRuntime()
            throws Exception {
        serveSessions();
        worker = worker(Map.of("runtime", "java"));

        assertEquals(0, server.getRequestCount());

        RecordedRequest firstPrepare = startSession();

        assertEquals(
                "fixed-installation",
                properties(firstPrepare).get("clientWorkerKey")
        );
        assertEquals("java", properties(firstPrepare).get("runtime"));

        worker.stop();
        await(() -> worker.snapshot().state()
                == WorkerLifecycle.State.STOPPED);
        RecordedRequest secondPrepare = startSession();
        assertEquals("fixed-installation", properties(secondPrepare).get("clientWorkerKey"));
        assertEquals(WORKER_ID, worker.snapshot().workerId());
    }

    @Test
    void changedPropertiesAreLoadedByTheNextExplicitStart()
            throws Exception {
        AtomicReference<Map<String, String>> properties =
                new AtomicReference<>(Map.of(
                        "runtime", "java",
                        "region", "initial"
                ));
        serveSessions();
        worker = JavaWorker.create(
                URI.create(server.url("/").toString()),
                "group-1",
                "fixed-installation",
                WorkerTransportType.WEBSOCKET,
                properties::get,
                definitions(),
                WorkerConnectionOptions.of(
                        Duration.ofSeconds(2),
                        reconnectPolicy()
                )
        );

        RecordedRequest firstPrepare = startSession();
        assertEquals("initial", properties(firstPrepare).get("region"));

        properties.set(Map.of(
                "runtime", "java",
                "region", "updated"
        ));
        worker.stop();
        await(() -> worker.snapshot().state()
                == WorkerLifecycle.State.STOPPED);
        RecordedRequest secondPrepare = startSession();
        assertEquals("updated", properties(secondPrepare).get("region"));
    }

    @Test
    void createRequiresPropertiesProvider() {
        assertThrows(
                NullPointerException.class,
                () -> JavaWorker.create(
                        URI.create(server.url("/").toString()),
                        "group-1",
                        "fixed-installation",
                        WorkerTransportType.WEBSOCKET,
                        null
                )
        );
    }

    @Test
    void createOwnsItsPlatformResourcesAndAllowsNoExtensions() {
        JavaWorker built = JavaWorker.create(
                URI.create(server.url("/").toString()),
                "group-1",
                "fixed-installation",
                WorkerTransportType.WEBSOCKET,
                Map::of
        );

        built.close();
    }

    @Test
    void hostCannotOverrideDefaultManagementEvents() {
        assertThrows(
                IllegalArgumentException.class,
                () -> JavaWorker.create(
                        URI.create(server.url("/").toString()),
                        "group-1",
                        "fixed-installation",
                        WorkerTransportType.WEBSOCKET,
                        Map::of,
                        List.of(WorkerEventDefinition.extension(
                                WorkerManagementEventDefinitions.PROBE_EVENT,
                                payload -> null,
                                ignored -> "null"
                        ))
                )
        );
    }

    @Test
    void callerCannotOverrideReservedClientWorkerKey() throws Exception {
        worker = worker(Map.of("clientWorkerKey", "caller-owned"));

        worker.start();
        await(() -> worker.snapshot().state()
                == WorkerLifecycle.State.STOPPED);
        assertEquals(0, server.getRequestCount());
        assertTrue(worker.snapshot().diagnosticMessage().contains(
                "IllegalArgumentException"
        ));
    }

    @Test
    void websocketBusinessHandlerRunsOnTheOkHttpVirtualReader()
            throws Exception {
        CountDownLatch resultReceived = new CountDownLatch(1);
        AtomicReference<Boolean> virtualHandler = new AtomicReference<>();
        AtomicBoolean commandSent = new AtomicBoolean();
        WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
        URI endpoint = URI.create(server.url(
                "/api/v1/worker-delivery/websocket"
        ).toString().replaceFirst("^http", "ws"));
        server.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"status\":\"prepared\",\"workerId\":\"" + WORKER_ID + "\","
                        + "\"transportType\":\"WEBSOCKET\","
                        + "\"endpointUri\":\"" + endpoint + "\"}")
                .build());
        server.enqueue(new MockResponse.Builder()
                .webSocketUpgrade(new WebSocketListener() {
                    @Override
                    public void onMessage(
                            okhttp3.WebSocket webSocket,
                            String text
                    ) {
                        if (commandSent.compareAndSet(false, true)) {
                            DeliveryCommand command = DeliveryCommand.create(
                                    TASK,
                                    WORKER,
                                    "extension.worker.test.observe",
                                    System.currentTimeMillis() + 10_000,
                                    "{}",
                                    "task-correlation"
                            );
                            webSocket.send(codec.encodeDeliveryCommand(command));
                        } else if ("task-correlation".equals(
                                codec.decodeDeliveryReport(text).forward()
                        )) {
                            resultReceived.countDown();
                        }
                    }

                    @Override
                    public void onClosing(okhttp3.WebSocket socket, int code, String reason) {
                        socket.close(code, reason);
                    }
                })
                .build());
        worker = JavaWorker.create(
                URI.create(server.url("/").toString()),
                "group-1",
                "fixed-installation",
                WorkerTransportType.WEBSOCKET,
                () -> Map.of("runtime", "java"),
                List.of(WorkerEventDefinition.extension(
                        "test.observe",
                        WorkerEventParameterResolvers.jsonMap(),
                        ignored -> {
                            virtualHandler.set(Thread.currentThread().isVirtual());
                            return "null";
                        }
                )),
                WorkerConnectionOptions.of(
                        Duration.ofSeconds(2),
                        reconnectPolicy()
                )
        );

        worker.start();
        takeRequest();
        takeRequest();

        assertTrue(resultReceived.await(5, TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE, virtualHandler.get());
    }

    private JavaWorker worker(Map<String, String> properties) {
        return JavaWorker.create(
                URI.create(server.url("/").toString()),
                "group-1",
                "fixed-installation",
                WorkerTransportType.WEBSOCKET,
                () -> properties,
                definitions(),
                WorkerConnectionOptions.of(
                        Duration.ofSeconds(2),
                        reconnectPolicy()
                )
        );
    }

    @Test
    void pollingIsRejectedByTheTextMessageAssembly() {
        assertThrows(
                IllegalArgumentException.class,
                () -> JavaWorker.create(
                        URI.create(server.url("/").toString()),
                        "group-1",
                        "fixed-installation",
                        WorkerTransportType.POLLING,
                        Map::of
                )
        );
    }

    @Test
    void socketTypeSelectsTheLineClient() throws Exception {
        try (ServerSocket lineServer = new ServerSocket(0)) {
            URI endpoint = URI.create(
                    "tcp://127.0.0.1:" + lineServer.getLocalPort()
            );
            server.enqueue(new MockResponse.Builder()
                    .code(200)
                    .body("{\"status\":\"prepared\",\"workerId\":\"" + WORKER_ID + "\","
                            + "\"transportType\":\"SOCKET\","
                            + "\"endpointUri\":\"" + endpoint + "\"}")
                    .build());
            worker = JavaWorker.create(
                    URI.create(server.url("/").toString()),
                    "group-1",
                    "fixed-installation",
                    WorkerTransportType.SOCKET,
                    () -> Map.of("runtime", "java"),
                    definitions(),
                    WorkerConnectionOptions.of(
                            Duration.ofSeconds(2),
                            reconnectPolicy()
                    )
            );

            worker.start();
            RecordedRequest bind = takeRequest();
            assertEquals(
                    "SOCKET",
                    Jsons.parseObject(bind.getBody().utf8())
                            .get("transportType")
            );
            lineServer.setSoTimeout(5_000);
            try (java.net.Socket socket = lineServer.accept();
                 BufferedReader reader = new BufferedReader(
                         new InputStreamReader(
                                 socket.getInputStream(),
                                 StandardCharsets.UTF_8
                         )
                 )) {
                DeliveryReport identityFrame = new WorkerDeliveryCodec()
                        .decodeDeliveryReport(
                                reader.readLine()
                        );
                assertNotNull(identityFrame);
                assertEquals(WORKER, identityFrame.src());
                assertEquals(WORKER_ID, identityFrame.sourceId());
                assertEquals(ADAPTER, identityFrame.dst());
                assertEquals(
                        WORKER_CONNECTION_IDENTIFY_EVENT_CODE,
                        identityFrame.messageType()
                );
                assertEquals("", identityFrame.diagnosticCode());
                assertEquals("null", identityFrame.payload());
                assertEquals("", identityFrame.forward());
            }
        }
    }

    private static List<WorkerEventDefinition<?>> definitions() {
        return List.of(WorkerEventDefinition.extension(
                "test.observe",
                WorkerEventParameterResolvers.jsonMap(),
                parameters -> "null"
        ));
    }

    private static TextMessageReconnectPolicy reconnectPolicy() {
        return TextMessageReconnectPolicy.of(
                20,
                Duration.ofMillis(20),
                Duration.ofMillis(100)
        );
    }

    private void serveSessions() {
        String endpoint = server.url(SOCKET_PATH).toString().replaceFirst("^http", "ws");
        // MockWebServer records requests before dispatch. A restart can reach Prepare
        // while the previous connection's upgrade is still waiting for its response.
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if (PREPARE_PATH.equals(request.getTarget())) {
                    return new MockResponse.Builder()
                            .body("{\"status\":\"prepared\",\"workerId\":\"" + WORKER_ID + "\","
                                    + "\"transportType\":\"WEBSOCKET\","
                                    + "\"endpointUri\":\"" + endpoint + "\"}")
                            .build();
                }
                if (SOCKET_PATH.equals(request.getTarget())) {
                    return new MockResponse.Builder().webSocketUpgrade(new WebSocketListener() {
                        @Override
                        public void onClosing(okhttp3.WebSocket socket, int code, String reason) {
                            socket.close(code, reason);
                        }
                    }).build();
                }
                return new MockResponse.Builder().code(404).build();
            }
        });
    }

    private RecordedRequest startSession() throws InterruptedException {
        worker.start();
        RecordedRequest prepare = takeRequest();
        assertEquals("POST", prepare.getMethod());
        assertEquals(PREPARE_PATH, prepare.getTarget());
        RecordedRequest upgrade = takeRequest();
        assertEquals("GET", upgrade.getMethod());
        assertEquals(SOCKET_PATH, upgrade.getTarget());
        assertTrue("websocket".equalsIgnoreCase(upgrade.getHeaders().get("Upgrade")));
        return prepare;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> properties(RecordedRequest request) {
        return (Map<String, Object>) Jsons.parseObject(
                request.getBody().utf8()
        ).get("workerProperties");
    }

    private RecordedRequest takeRequest() throws InterruptedException {
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull(request);
        return request;
    }

    private static void await(Check check) throws Exception {
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (check.satisfied()) {
                return;
            }
            Thread.sleep(10);
        }
        assertTrue(check.satisfied(), "condition was not satisfied");
    }

    @FunctionalInterface
    private interface Check {
        boolean satisfied() throws Exception;
    }

}
