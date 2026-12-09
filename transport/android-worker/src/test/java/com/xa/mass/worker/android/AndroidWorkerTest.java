package com.xa.mass.worker.android;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_IDENTIFY_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import com.xa.mass.worker.execution.WorkerEventDefinition;
import com.xa.mass.worker.execution.WorkerEventHandler;
import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.execution.WorkerManagementEventDefinitions;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerLifecycle;
import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class)
public class AndroidWorkerTest {

    private static final String WORKER_GROUP_ID = "android-demo-workers";
    private static final String WORKER_ID =
            "server-issued-worker-id";
    private static final String EVENT_CODE =
            "extension.worker.test.observe";

    private Application application;
    private MockWebServer server;
    private AndroidWorker worker;
    private AtomicReference<Map<String, String>> properties;

    @Before
    public void setUp() throws Exception {
        application = RuntimeEnvironment.getApplication();
        application.getSharedPreferences(
                AndroidClientWorkerKeyStore.PREFERENCES,
                Context.MODE_PRIVATE
        ).edit().clear().commit();
        server = new MockWebServer();
        server.start();
        properties = new AtomicReference<>(Map.of(
                "runtime",
                "android",
                "region",
                "local"
        ));
    }

    @After
    public void tearDown() throws Exception {
        if (worker != null) {
            worker.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    public void reportsFlatPropertiesAndAnswersAdapterBaselineThroughSharedCore() throws Exception {
        WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
        var reports = new java.util.concurrent.LinkedBlockingQueue<DeliveryReport>();
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {
            @Override
            public void onMessage(WebSocket socket, String text) {
                DeliveryReport report = codec.decodeDeliveryReport(text);
                if (WORKER_CONNECTION_IDENTIFY_EVENT_CODE.equals(report.messageType())) {
                    socket.send(codec.encodeDeliveryCommand(DeliveryCommand.create(
                            ADAPTER, DeliveryEndpoint.WORKER, "platform.worker.properties.snapshot",
                            System.currentTimeMillis() + 30_000, "null", ""
                    )));
                } else {
                    reports.add(report);
                }
            }
        }));
        worker = worker(context -> properties.get());
        assertFalse(worker.reportProperties());
        worker.start();
        takeRequest();
        takeRequest();
        DeliveryReport baseline = reports.poll(5, TimeUnit.SECONDS);
        assertNotNull(baseline);
        assertEquals(ADAPTER, baseline.dst());
        assertEquals("platform.worker.properties.replaced", baseline.messageType());
        assertEquals("", baseline.forward());
        assertEquals(properties.get(), Jsons.parseObject(baseline.payload()));

        properties.set(Map.of("network.type", "cellular", "battery", "88"));
        assertTrue(worker.reportProperties(Map.of("network.type", "cellular")));
        DeliveryReport patch = reports.poll(5, TimeUnit.SECONDS);
        assertNotNull(patch);
        assertEquals("platform.worker.properties.updated", patch.messageType());
        assertEquals(Map.of("network.type", "cellular"), Jsons.parseObject(patch.payload()));
        assertTrue(worker.reportProperties());
        DeliveryReport full = reports.poll(5, TimeUnit.SECONDS);
        assertNotNull(full);
        assertEquals("platform.worker.properties.replaced", full.messageType());
        assertEquals(properties.get(), Jsons.parseObject(full.payload()));
        assertEquals(2, server.getRequestCount()); // One Prepare and one physical handshake.
        assertTrue(reports.isEmpty()); // No extra ordinary snapshot Result.
        worker.close();
        assertFalse(worker.reportProperties());
    }

    @Test
    public void terminalCloseDisconnectsRealWsPeerBeforeAdmittedHandlerReturns() throws Exception {
        WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        CountDownLatch peerDisconnected = new CountDownLatch(1);
        Semaphore release = new Semaphore(0);
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {
            @Override
            public void onMessage(WebSocket socket, String text) {
                DeliveryReport report = codec.decodeDeliveryReport(text);
                if (WORKER_CONNECTION_IDENTIFY_EVENT_CODE.equals(report.messageType())) {
                    socket.send(codec.encodeDeliveryCommand(command("blocked-close")));
                }
            }

            @Override
            public void onClosed(WebSocket socket, int code, String reason) {
                peerDisconnected.countDown();
            }

            @Override
            public void onFailure(WebSocket socket, Throwable error, Response response) {
                peerDisconnected.countDown();
            }
        }));
        worker = worker(context -> properties.get(), parameters -> {
            entered.countDown();
            release.acquireUninterruptibly();
            completed.countDown();
            return "null";
        });
        ExecutorService closer = Executors.newSingleThreadExecutor();
        try {
            worker.start();
            assertTrue("real Handler was not admitted", entered.await(5, TimeUnit.SECONDS));
            assertEquals(2, server.getRequestCount());

            closer.submit(worker::close).get(1, TimeUnit.SECONDS);

            assertEquals(WorkerLifecycle.State.STOPPED, worker.snapshot().state());
            assertEquals("close waited for the admitted Handler", 1, completed.getCount());
            assertTrue("peer did not observe physical closure", peerDisconnected.await(5, TimeUnit.SECONDS));
            assertEquals("peer closure required the Handler to return", 1, completed.getCount());
            assertThrows(IllegalStateException.class, worker::start);
            release.release();
            assertTrue("admitted Handler did not finish after release", completed.await(5, TimeUnit.SECONDS));
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
            Thread.sleep(100);
            assertEquals("new connection during bounded post-close observation", 2, server.getRequestCount());
        } finally {
            release.release();
            if (entered.getCount() == 0) {
                assertTrue(completed.await(5, TimeUnit.SECONDS));
            }
            closer.shutdownNow();
        }
    }

    @Test
    public void firstStartPreparesAndExecutesThroughCoreTransport()
            throws Exception {
        WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
        CountDownLatch resultReceived = new CountDownLatch(1);
        AtomicReference<DeliveryReport> identity =
                new AtomicReference<>();
        AtomicReference<DeliveryReport> result = new AtomicReference<>();
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {
            @Override
            public void onMessage(WebSocket socket, String text) {
                if (identity.get() == null) {
                    identity.set(codec.decodeDeliveryReport(text));
                    socket.send(codec.encodeDeliveryCommand(
                            command("visible")
                    ));
                    return;
                }
                result.set(codec.decodeDeliveryReport(text));
                resultReceived.countDown();
            }
        }));
        AtomicReference<Context> providerContext = new AtomicReference<>();
        worker = worker(context -> {
            providerContext.set(context);
            return properties.get();
        });

        assertEquals(0, server.getRequestCount());

        worker.start();
        assertTrue(resultReceived.await(5, TimeUnit.SECONDS));

        RecordedRequest preparation = takeRequest();
        RecordedRequest socket = takeRequest();
        assertTrue(preparation.getTarget().endsWith("workers:prepare"));
        Map<String, Object> preparationBody = Jsons.parseObject(
                preparation.getBody().utf8()
        );
        assertEquals("CLIENT_KEY", preparationBody.get("workerKind"));
        @SuppressWarnings("unchecked")
        Map<String, Object> registeredProperties =
                (Map<String, Object>) preparationBody.get("workerProperties");
        String clientWorkerKey = (String) registeredProperties.get(
                "clientWorkerKey"
        );
        assertEquals(
                UUID.fromString(clientWorkerKey).toString(),
                clientWorkerKey
        );
        assertEquals("android", registeredProperties.get("runtime"));
        assertFalse(preparationBody
                .containsKey("clientWorkerKey"));
        assertEquals(
                "/api/v1/worker-delivery/websocket",
                socket.getTarget()
        );
        assertEquals(application, providerContext.get());
        assertNotNull(identity.get());
        assertEquals(ADAPTER, identity.get().dst());
        assertEquals(
                WORKER_CONNECTION_IDENTIFY_EVENT_CODE,
                identity.get().messageType()
        );
        assertEquals("", identity.get().diagnosticCode());
        assertEquals(DeliveryEndpoint.WORKER, identity.get().src());
        assertEquals(WORKER_ID, identity.get().sourceId());
        assertEquals("null", identity.get().payload());
        assertEquals("", identity.get().forward());
        assertNotNull(result.get());
        assertEquals("", result.get().diagnosticCode());
        assertEquals(
                "visible",
                Jsons.parseObject(result.get().payload()).get("observed")
        );
    }

    @Test
    public void externallyManagedKeyIsSentOnPrepare() throws Exception {
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {}));
        worker = AndroidWorker.create(application, URI.create(server.url("/").toString()), WORKER_GROUP_ID,
                "invoice-lab2", context -> Map.of(), List.of(), WorkerConnectionOptions.defaults());
        worker.start();
        assertEquals("invoice-lab2", bindingProperties(takeRequest()).get("clientWorkerKey"));
    }

    @Test
    public void stopThenStartKeepsClientKeyAndPreparesAgain()
            throws Exception {
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {
        }));
        worker = worker(context -> properties.get());
        worker.start();
        RecordedRequest firstPrepare = takeRequest();
        takeRequest();
        String clientWorkerKey = (String) bindingProperties(firstPrepare).get(
                "clientWorkerKey"
        );
        assertTrue(firstPrepare.getTarget().endsWith("workers:prepare"));

        worker.stop();
        await(() -> worker.snapshot().state()
                == WorkerLifecycle.State.STOPPED);
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {
        }));
        worker.start();

        RecordedRequest secondPrepare = takeRequest();
        RecordedRequest secondSocket = takeRequest();
        assertTrue(secondPrepare.getTarget().endsWith(
                "/workers:prepare"
        ));
        assertEquals(
                clientWorkerKey,
                bindingProperties(secondPrepare).get("clientWorkerKey")
        );
        assertEquals(
                "/api/v1/worker-delivery/websocket",
                secondSocket.getTarget()
        );
        assertEquals(WORKER_ID, worker.snapshot().workerId());
    }

    @Test
    public void changedPropertiesAreLoadedByTheNextExplicitStart()
            throws Exception {
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {
        }));
        worker = worker(context -> properties.get());
        worker.start();
        takeRequest();
        takeRequest();

        properties.set(Map.of(
                "runtime",
                "android",
                "region",
                "updated"
        ));
        worker.stop();
        await(() -> worker.snapshot().state()
                == WorkerLifecycle.State.STOPPED);
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {
        }));
        worker.start();
        RecordedRequest refreshed = takeRequest();
        takeRequest();

        assertTrue(refreshed.getTarget().endsWith(
                "/workers:prepare"
        ));
        assertEquals(
                "updated",
                bindingProperties(refreshed).get("region")
        );
        assertEquals(WorkerLifecycle.State.RUNNING,
                worker.snapshot().state());
    }

    @Test
    public void reservedClientWorkerKeyFromProviderFailsBeforeNetwork()
            throws Exception {
        worker = worker(context -> Map.of(
                "clientWorkerKey",
                "caller-owned"
        ));

        worker.start();
        await(() -> worker.snapshot().state()
                == WorkerLifecycle.State.STOPPED
                && worker.snapshot().diagnosticMessage() != null);

        assertEquals(0, server.getRequestCount());
        assertTrue(worker.snapshot().diagnosticMessage().contains(
                "IllegalArgumentException"
        ));
    }

    @Test
    public void createOwnsItsPlatformResourcesAndAllowsNoExtensions() {
        AndroidWorker built = AndroidWorker.create(
                application,
                URI.create(server.url("/").toString()),
                WORKER_GROUP_ID,
                context -> properties.get()
        );

        built.close();
    }

    @Test
    public void hostCannotOverrideDefaultManagementEvents() {
        assertThrows(
                IllegalArgumentException.class,
                () -> AndroidWorker.create(
                        application,
                        URI.create(server.url("/").toString()),
                        WORKER_GROUP_ID,
                        context -> properties.get(),
                        List.of(WorkerEventDefinition.extension(
                                WorkerManagementEventDefinitions.PROBE_EVENT,
                                payload -> null,
                                ignored -> "null"
                        ))
                )
        );
    }

    @Test
    public void onlyOneActiveWorkerPerApplicationAndGroup() throws Exception {
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {
        }));
        worker = worker(context -> properties.get());
        AndroidWorker duplicate = worker(context -> properties.get());
        try {
            worker.start();
            assertThrows(IllegalStateException.class, duplicate::start);
        } finally {
            duplicate.close();
        }
    }

    @Test
    public void processLeaseIsReleasedWhenTheWorkerRunStops()
            throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch duplicateOpen = new CountDownLatch(1);
        WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
        enqueuePrepare();
        server.enqueue(webSocketSession(new ClosingWebSocketListener() {
            @Override
            public void onMessage(WebSocket socket, String text) {
                DeliveryReport identity = codec.decodeDeliveryReport(text);
                if (identity != null
                        && WORKER_CONNECTION_IDENTIFY_EVENT_CODE.equals(
                        identity.messageType()
                )) {
                    socket.send(codec.encodeDeliveryCommand(
                            command("blocked")
                    ));
                }
            }

        }));
        worker = worker(
                context -> properties.get(),
                parameters -> {
                    entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    return Jsons.toJson(Map.of(
                            "observed",
                            parameters.get("value")
                    ));
                }
        );
        AndroidWorker duplicate = worker(context -> properties.get());
        try {
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            worker.stop();
            assertEquals(
                    WorkerLifecycle.State.STOPPED,
                    worker.snapshot().state()
            );

            enqueuePrepare();
            server.enqueue(webSocketSession(new ClosingWebSocketListener() {
                @Override
                public void onOpen(
                        WebSocket socket,
                        Response response
                ) {
                    duplicateOpen.countDown();
                }

            }));
            duplicate.start();
            assertEquals(
                    WorkerLifecycle.State.RUNNING,
                    duplicate.snapshot().state()
            );
            assertTrue(duplicateOpen.await(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            duplicate.close();
        }
    }

    @Test
    public void stopDuringPreparationDiscardsThePreparedEndpoint()
            throws Exception {
        server.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"status\":\"prepared\",\"workerId\":\"" + WORKER_ID + "\","
                        + "\"transportType\":\"WEBSOCKET\","
                        + "\"endpointUri\":\"" + endpointUri() + "\"}")
                .bodyDelay(300L, TimeUnit.MILLISECONDS)
                .build());
        worker = worker(context -> properties.get());

        worker.start();
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS));
        worker.stop();
        await(() -> worker.snapshot().state()
                == WorkerLifecycle.State.STOPPED);
        Thread.sleep(100L);

        assertEquals(1, server.getRequestCount());
        assertEquals(WorkerLifecycle.State.STOPPED, worker.snapshot().state());
    }

    @Test
    public void closeDuringPreparationCancelsControlAndReleasesLease()
            throws Exception {
        server.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"status\":\"prepared\",\"workerId\":\"" + WORKER_ID + "\","
                        + "\"transportType\":\"WEBSOCKET\","
                        + "\"endpointUri\":\"" + endpointUri() + "\"}")
                .bodyDelay(30L, TimeUnit.SECONDS)
                .build());
        worker = worker(context -> properties.get());

        worker.start();
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS));
        worker.close();
        worker = null;

        AndroidWorker replacement = worker(context -> properties.get());
        replacement.close();
        assertEquals(1, server.getRequestCount());
    }

    @Test
    public void endpointExhaustionStopsWithoutAutomaticPreparation()
            throws Exception {
        enqueuePrepare();
        server.enqueue(new MockResponse.Builder().code(503).build());
        worker = worker(
                context -> properties.get(),
                parameters -> Jsons.toJson(Map.of(
                        "observed",
                        parameters.get("value")
                )),
                TextMessageReconnectPolicy.of(
                        1,
                        Duration.ofMillis(20),
                        Duration.ofMillis(100)
                )
        );

        worker.start();
        await(() -> worker.snapshot().state()
                == WorkerLifecycle.State.STOPPED
                && worker.snapshot().diagnosticMessage() != null);
        int completedRequests = server.getRequestCount();
        Thread.sleep(200L);

        assertEquals(2, completedRequests);
        assertEquals(completedRequests, server.getRequestCount());
        assertTrue(worker.snapshot().diagnosticMessage().contains(
                "Endpoint terminated"
        ));
    }

    private AndroidWorker worker(AndroidWorkerProperties provider) {
        return worker(
                provider,
                parameters -> Jsons.toJson(Map.of(
                        "observed",
                        parameters.get("value")
                ))
        );
    }

    private AndroidWorker worker(
            AndroidWorkerProperties provider,
            WorkerEventHandler<Map<String, Object>> handler
    ) {
        return worker(
                provider,
                handler,
                TextMessageReconnectPolicy.of(
                        20,
                        Duration.ofMillis(20),
                        Duration.ofMillis(100)
                )
        );
    }

    private AndroidWorker worker(
            AndroidWorkerProperties provider,
            WorkerEventHandler<Map<String, Object>> handler,
            TextMessageReconnectPolicy reconnectPolicy
    ) {
        return AndroidWorker.create(
                application,
                URI.create(server.url("/").toString()),
                WORKER_GROUP_ID,
                provider,
                List.of(WorkerEventDefinition.extension(
                        "test.observe",
                        WorkerEventParameterResolvers.jsonMap(),
                        handler
                )),
                WorkerConnectionOptions.of(
                        Duration.ofSeconds(2),
                        reconnectPolicy
                )
        );
    }

    private void enqueuePrepare() {
        server.enqueue(new MockResponse.Builder()
                .code(200)
                .body("{\"status\":\"prepared\",\"workerId\":\"" + WORKER_ID + "\","
                        + "\"transportType\":\"WEBSOCKET\","
                        + "\"endpointUri\":\"" + endpointUri() + "\"}")
                .build());
    }

    private MockResponse webSocketSession(WebSocketListener listener) {
        return new MockResponse.Builder()
                .webSocketUpgrade(listener)
                .build();
    }

    private URI endpointUri() {
        return URI.create(server.url(
                "/api/v1/worker-delivery/websocket"
        ).toString().replaceFirst("^http", "ws"));
    }

    private static DeliveryCommand command(String value) {
        return DeliveryCommand.create(
                DeliveryEndpoint.TASK,
                DeliveryEndpoint.WORKER,
                EVENT_CODE,
                System.currentTimeMillis() + 30_000,
                Jsons.toJson(Map.of("value", value)),
                "android-forward"
        );
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> bindingProperties(
            RecordedRequest request
    ) {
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
        assertTrue("condition was not satisfied", check.satisfied());
    }

    @FunctionalInterface
    private interface Check {
        boolean satisfied();
    }

    private static class ClosingWebSocketListener extends WebSocketListener {

        @Override
        public void onClosing(
                WebSocket socket,
                int code,
                String reason
        ) {
            socket.close(code, reason);
        }
    }
}
