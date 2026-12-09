package com.xa.mass.workerdelivery.adapter.netty;

import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_CLOSE_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.WORKER_CONNECTION_IDENTIFY_EVENT_CODE;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.ADAPTER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.SERVER;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.SYSTEM;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.TASK;
import static com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryEndpoint.WORKER;
import static org.assertj.core.api.Assertions.assertThat;

import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapter;
import com.xa.mass.workerdelivery.adapter.application.WorkerRouteVerifier;
import com.xa.mass.workerdelivery.adapter.application.WorkerRouteVerifier.Decision;
import com.xa.mass.workerdelivery.adapter.support.ScriptedHttpServer;
import com.xa.mass.workerdelivery.adapter.support.ScriptedHttpServer.Response;
import com.xa.mass.workerdelivery.json.Jsons;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryCodec;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryCommand;
import com.xa.mass.workerdelivery.protocol.WorkerDeliveryProtocol.DeliveryReport;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.xa.mass.worker.javase.JavaWorker;
import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.transport.client.TextMessageReconnectPolicy;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class NettyAdapterContractTest {

    private static final String WORKER_ID = "server-issued-worker-id";
    private static final Duration WAIT = Duration.ofSeconds(3);

    private final WorkerDeliveryCodec codec = new WorkerDeliveryCodec();
    private final List<ScriptedHttpServer> httpServers =
            new CopyOnWriteArrayList<>();

    @AfterEach
    void closeHttpServers() {
        httpServers.forEach(ScriptedHttpServer::close);
    }

    @ParameterizedTest
    @EnumSource(Protocol.class)
    void deliversCommandAndReturnsTheOriginalResult(Protocol protocol)
            throws Exception {
        TestRemoteApi remoteApi = new TestRemoteApi();
        int port = availablePort();
        WorkerDeliveryAdapter adapter = adapter(
                protocol,
                port,
                remoteApi
        );
        adapter.start();

        try (WorkerPeer worker = connect(protocol, port)) {
            worker.send(identity());
            assertBaselineRequest(worker);
            DeliveryCommand command = taskCommand("round-trip");
            remoteApi.commandBatches.add(Map.of(WORKER_ID, command));

            assertThat(codec.decodeDeliveryCommand(worker.receive()))
                    .isEqualTo(command);

            DeliveryReport report = DeliveryReport.fromCommand(
                    command,
                    WORKER,
                    WORKER_ID,
                    "platform.worker.command.succeeded",
                    "",
                    "{\"observed\":true}"
            );
            String encodedReport = codec.encodeDeliveryReport(report);
            worker.send(encodedReport);

            awaitResult(remoteApi, report);
            assertThat(remoteApi.appendedResults.stream()
                    .flatMap(List::stream))
                    .contains(report);
            assertThat(remoteApi.verifiedWorkerIds)
                    .containsExactly(WORKER_ID);
        } finally {
            adapter.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Protocol.class)
    void verifiedReconnectRequiresAnotherRemoteVerification(
            Protocol protocol
    ) throws Exception {
        TestRemoteApi remoteApi = new TestRemoteApi();
        int port = availablePort();
        WorkerDeliveryAdapter adapter = adapter(
                protocol,
                port,
                remoteApi
        );
        adapter.start();

        try {
            try (WorkerPeer first = connect(protocol, port)) {
                first.send(identity());
                assertBaselineRequest(first);
                DeliveryCommand barrier = taskCommand("first-route");
                remoteApi.commandBatches.add(Map.of(WORKER_ID, barrier));
                assertThat(codec.decodeDeliveryCommand(first.receive()))
                        .isEqualTo(barrier);
            }

            try (WorkerPeer reconnect = connect(protocol, port)) {
                reconnect.send(identity());
                assertBaselineRequest(reconnect);
                DeliveryCommand command = taskCommand("reconnect-route");
                remoteApi.commandBatches.add(Map.of(WORKER_ID, command));
                assertThat(codec.decodeDeliveryCommand(reconnect.receive()))
                        .isEqualTo(command);
            }

            assertThat(remoteApi.verificationCount).hasValue(2);
            assertThat(remoteApi.verifiedWorkerIds)
                    .containsExactly(WORKER_ID, WORKER_ID);
        } finally {
            adapter.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Protocol.class)
    void adapterShutdownClosesTheCurrentRoute(
            Protocol protocol
    ) throws Exception {
        TestRemoteApi remoteApi = new TestRemoteApi();
        int port = availablePort();
        WorkerDeliveryAdapter adapter = adapter(protocol, port, remoteApi);
        adapter.start();

        try (WorkerPeer worker = connect(protocol, port)) {
            worker.send(identity());
            assertBaselineRequest(worker);
            awaitVerified(remoteApi);

            adapter.close();

            assertThat(worker.awaitClosed()).isTrue();
        } finally {
            adapter.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Protocol.class)
    void realWorkerPropertiesRoundTripAndReconnectCalibration(Protocol protocol) throws Exception {
        TestRemoteApi remoteApi = new TestRemoteApi();
        int port = availablePort();
        remoteApi.preparedEndpoint = (protocol == Protocol.WEBSOCKET ? "ws" : "tcp")
                + "://127.0.0.1:" + port + (protocol == Protocol.WEBSOCKET ? "/api/v1/worker-delivery/websocket" : "");
        remoteApi.preparedTransport = protocol.name();
        var properties = new AtomicReference<>(Map.of(
                "battery", "87", "network.type", "wifi", "network.ssid", "home"));
        try (WorkerDeliveryAdapter adapter = adapter(protocol, port, remoteApi);
                JavaWorker worker = JavaWorker.create(
                        remoteApi.server.baseUri(), "group", "installation",
                        WorkerTransportType.valueOf(protocol.name()), properties::get, List.of(),
                        WorkerConnectionOptions.of(Duration.ofSeconds(2),
                                TextMessageReconnectPolicy.of(20, Duration.ofMillis(20), Duration.ofSeconds(1)))
                )) {
            assertThat(worker.reportProperties()).isFalse();
            adapter.start();
            worker.start();
            awaitProperties(remoteApi, properties.get());
            awaitPropertiesPublication(remoteApi, protocol.adapterId, properties.get());

            properties.set(Map.of("battery", "87", "network.type", "cellular", "network.ssid", ""));
            assertThat(worker.reportProperties(Map.of("network.type", "cellular", "network.ssid", ""))).isTrue();
            awaitProperties(remoteApi, properties.get());
            awaitPropertiesPublication(remoteApi, protocol.adapterId, properties.get());

            // Removing a Host key requires a full replacement; an empty value above kept it present.
            properties.set(Map.of("battery", "87", "network.type", "cellular"));
            assertThat(worker.reportProperties()).isTrue();
            awaitProperties(remoteApi, properties.get());

            // The SDK must not update the Host provider, and full reporting replaces the Map.
            assertThat(worker.reportProperties(Map.of("temporary", "transport-only"))).isTrue();
            awaitProperties(remoteApi, Map.of(
                    "battery", "87", "network.type", "cellular", "temporary", "transport-only"));
            assertThat(properties.get()).doesNotContainKey("temporary");
            assertThat(worker.reportProperties()).isTrue();
            awaitProperties(remoteApi, properties.get());

            // An unsent Host mutation is calibrated by the next physical connection, without Prepare.
            properties.set(Map.of("battery", "88", "network.type", "wifi", "empty", ""));
            remoteApi.commandBatches.add(Map.of("close-current", DeliveryCommand.create(
                    SERVER, ADAPTER, "platform.adapter.worker-connections.close-current",
                    System.currentTimeMillis() + 30_000, Jsons.toJson(Map.of("workerIds", List.of(WORKER_ID))),
                    "close-for-reconnect"
            )));
            awaitReport(remoteApi, "close-for-reconnect");
            awaitProperties(remoteApi, properties.get());
            awaitPropertiesPublication(remoteApi, protocol.adapterId, properties.get());
            assertThat(remoteApi.verificationCount.get()).isEqualTo(2);
            assertThat(remoteApi.prepareCount.get()).isEqualTo(1);
            assertThat(remoteApi.appendedResults.stream().flatMap(List::stream))
                    .noneMatch(report -> report.messageType().equals("platform.worker.properties.updated")
                            || report.messageType().equals("platform.worker.properties.replaced"));
            worker.stop();
            assertThat(worker.reportProperties()).isFalse();
        }
    }

    private void awaitPropertiesPublication(TestRemoteApi remoteApi, String adapterId,
                                            Map<String, String> expected) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        do {
            if (remoteApi.appendedResults.stream().flatMap(List::stream).anyMatch(report ->
                    report.src() == ADAPTER && report.sourceId().equals(adapterId)
                            && report.dst() == SYSTEM && report.diagnosticCode().isEmpty()
                            && report.forward().isEmpty()
                            && report.messageType().equals("platform.adapter.worker-properties.observed")
                            && Jsons.parseObject(report.payload()).equals(Map.of(
                                    "workerId", WORKER_ID, "properties", expected)))) {
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Complete Properties observation was not published");
    }

    private void awaitProperties(TestRemoteApi remoteApi, Map<String, String> expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        Map<?, ?> actual = null;
        int attempt = 0;
        do {
            String forward = "properties-observe-" + System.nanoTime() + "-" + attempt++;
            remoteApi.commandBatches.add(Map.of("properties-query", DeliveryCommand.create(
                    SERVER, ADAPTER, "platform.adapter.worker-properties.snapshot",
                    System.currentTimeMillis() + 30_000,
                    Jsons.toJson(Map.of("workerIds", List.of(WORKER_ID))), forward
            )));
            var result = awaitReport(remoteApi, forward);
            Map<?, ?> byWorker = (Map<?, ?>) Jsons.parseObject(result.payload()).get("propertiesByWorkerId");
            actual = (Map<?, ?>) ((Map<?, ?>) byWorker.get(WORKER_ID)).get("properties");
            if (expected.equals(actual)) {
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        assertThat(actual).isEqualTo(expected);
    }

    @ParameterizedTest
    @EnumSource(Protocol.class)
    void routeRejectionFlushesTerminalCommandBeforeClose(
            Protocol protocol
    ) throws Exception {
        TestRemoteApi remoteApi = new TestRemoteApi();
        remoteApi.verificationStatus = 409;
        int port = availablePort();
        WorkerDeliveryAdapter adapter = adapter(
                protocol,
                port,
                remoteApi
        );
        adapter.start();

        try (WorkerPeer worker = connect(protocol, port)) {
            worker.send(identity());

            DeliveryCommand close = codec.decodeDeliveryCommand(
                    worker.receive()
            );
            assertThat(close.src()).isEqualTo(ADAPTER);
            assertThat(close.dst()).isEqualTo(WORKER);
            assertThat(close.messageType())
                    .isEqualTo(WORKER_CONNECTION_CLOSE_EVENT_CODE);
            assertThat(close.payload()).isEqualTo("null");
            assertThat(close.forward()).isEmpty();
            assertThat(worker.awaitClosed()).isTrue();
            assertThat(remoteApi.appendedResults).isEmpty();
        } finally {
            adapter.close();
        }
    }

    @Test
    void gatewayIdentityIsBoundToOnePhysicalUpgradeAndOfferedWithItsFirstWorkerId() throws Exception {
        var remote = new TestRemoteApi();
        int port = availablePort();
        var observed = new CopyOnWriteArrayList<String>();
        var verifier = new WorkerRouteVerifier() {
            @Override public CompletionStage<Decision> verify(String adapterId, String workerId) {
                return CompletableFuture.completedFuture(Decision.REJECTED);
            }
            @Override public CompletionStage<Decision> verify(String adapterId, String workerId, String provider) {
                observed.add(workerId + ":" + provider);
                return CompletableFuture.completedFuture("1002".equals(provider) ? Decision.VERIFIED : Decision.REJECTED);
            }
        };
        try (var adapter = adapter(Protocol.WEBSOCKET, port, remote, verifier)) {
            adapter.start();
            try (var first = WebSocketPeer.connect(port, "1002")) {
                first.send(identity());
                assertBaselineRequest(first);
            }
            try (var next = WebSocketPeer.connect(port)) {
                next.send(identity());
                assertThat(codec.decodeDeliveryCommand(next.receive()).messageType()).isEqualTo(WORKER_CONNECTION_CLOSE_EVENT_CODE);
            }
            assertThat(observed).containsExactly(WORKER_ID + ":1002", WORKER_ID + ":null");
        }
    }

    private WorkerDeliveryAdapter adapter(
            Protocol protocol,
            int port,
            TestRemoteApi remoteApi
    ) {
        return adapter(protocol, port, remoteApi, remoteApi::verifyRoute);
    }

    private WorkerDeliveryAdapter adapter(Protocol protocol, int port, TestRemoteApi remoteApi,
                                         WorkerRouteVerifier verifier) {
        NettyWorkerDeliveryAdapterFactory factory =
                new NettyWorkerDeliveryAdapterFactory(
                        remoteApi.server.baseUri(),
                        Duration.ofSeconds(2),
                        verifier
                );
        return factory.create(
                protocol.adapterId,
                new NettyWorkerDeliveryAdapterConfig(
                        switch (protocol) {
                            case WEBSOCKET -> NettyWorkerDeliveryAdapterConfig
                                    .Type.WEBSOCKET;
                            case SOCKET -> NettyWorkerDeliveryAdapterConfig
                                    .Type.SOCKET;
                        },
                        "127.0.0.1",
                        port,
                        Duration.ofMillis(10),
                        Duration.ZERO,
                        Duration.ofMillis(10),
                        100,
                        1000,
                        Duration.ofMillis(10),
                        1000,
                        Duration.ofMinutes(10),
                        100_000L,
                        64L * 1024L * 1024L,
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(1)
                )
        );
    }

    private void assertBaselineRequest(WorkerPeer worker) throws Exception {
        DeliveryCommand command = codec.decodeDeliveryCommand(worker.receive());
        assertThat(command.src()).isEqualTo(ADAPTER);
        assertThat(command.dst()).isEqualTo(WORKER);
        assertThat(command.messageType()).isEqualTo("platform.worker.properties.snapshot");
        assertThat(command.payload()).isEqualTo("null");
        assertThat(command.forward()).isEmpty();
    }

    private static WorkerPeer connect(
            Protocol protocol,
            int port
    ) throws Exception {
        return switch (protocol) {
            case WEBSOCKET -> WebSocketPeer.connect(port);
            case SOCKET -> SocketPeer.connect(port);
        };
    }

    private String identity() {
        return codec.encodeDeliveryReport(DeliveryReport.create(
                WORKER,
                WORKER_ID,
                ADAPTER,
                WORKER_CONNECTION_IDENTIFY_EVENT_CODE,
                "",
                "null",
                ""
        ));
    }

    private static void awaitResult(
            TestRemoteApi remoteApi,
            DeliveryReport expected
    ) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (remoteApi.appendedResults.stream()
                    .flatMap(List::stream)
                    .anyMatch(expected::equals)) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("Expected DeliveryReport was not appended");
    }

    private DeliveryReport awaitReport(
            TestRemoteApi remoteApi,
            String forward
    ) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            DeliveryReport found = remoteApi.appendedResults.stream()
                    .flatMap(List::stream)
                    .filter(report -> forward.equals(report.forward()))
                    .findFirst()
                    .orElse(null);
            if (found != null) {
                return found;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError(
                "Expected DeliveryReport forward=" + forward
        );
    }

    private static void awaitVerified(TestRemoteApi remoteApi) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (remoteApi.verifiedWorkerIds.contains(WORKER_ID)) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("Expected Worker route verification");
    }

    private static DeliveryCommand taskCommand(String marker) {
        return DeliveryCommand.create(
                TASK,
                WORKER,
                "extension.worker.test.observe",
                System.currentTimeMillis() + 60_000,
                "{\"marker\":\"" + marker + "\"}",
                "test-forward"
        );
    }

    private static int availablePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException error) {
            throw new IllegalStateException(
                    "Could not reserve an Adapter test port",
                    error
            );
        }
    }

    private enum Protocol {
        WEBSOCKET("contract-websocket"),
        SOCKET("contract-socket");

        private final String adapterId;

        Protocol(String adapterId) {
            this.adapterId = adapterId;
        }
    }

    private interface WorkerPeer extends AutoCloseable {

        void send(String message) throws Exception;

        String receive() throws Exception;

        boolean awaitClosed() throws Exception;

        @Override
        void close();
    }

    private static final class WebSocketPeer
            implements WorkerPeer, WebSocket.Listener {

        private final BlockingQueue<String> messages =
                new LinkedBlockingQueue<>();
        private final CountDownLatch opened = new CountDownLatch(1);
        private final CountDownLatch closed = new CountDownLatch(1);
        private final StringBuilder fragments = new StringBuilder();
        private volatile WebSocket socket;

        private static WebSocketPeer connect(int port) throws Exception {
            return connect(port, null);
        }

        private static WebSocketPeer connect(int port, String provider) throws Exception {
            WebSocketPeer peer = new WebSocketPeer();
            var builder = HttpClient.newHttpClient().newWebSocketBuilder().connectTimeout(Duration.ofSeconds(2));
            if (provider != null) builder.header("X-XA-Provider-User", provider);
            peer.socket = builder.buildAsync(
                            URI.create(
                                    "ws://127.0.0.1:" + port
                                            + "/api/v1/worker-delivery/"
                                            + "websocket"
                            ),
                            peer
                    )
                    .get(2, TimeUnit.SECONDS);
            if (!peer.opened.await(2, TimeUnit.SECONDS)) {
                throw new AssertionError("WebSocket did not open");
            }
            return peer;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            opened.countDown();
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(
                WebSocket webSocket,
                CharSequence data,
                boolean last
        ) {
            fragments.append(data);
            if (last) {
                messages.add(fragments.toString());
                fragments.setLength(0);
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(
                WebSocket webSocket,
                int statusCode,
                String reason
        ) {
            closed.countDown();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed.countDown();
        }

        @Override
        public void send(String message) throws Exception {
            socket.sendText(message, true).get(2, TimeUnit.SECONDS);
        }

        @Override
        public String receive() throws Exception {
            String message = messages.poll(
                    WAIT.toMillis(),
                    TimeUnit.MILLISECONDS
            );
            if (message == null) {
                throw new AssertionError("Expected a WebSocket message");
            }
            return message;
        }

        @Override
        public boolean awaitClosed() throws InterruptedException {
            return closed.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() {
            WebSocket current = socket;
            if (current != null) {
                current.abort();
            }
        }
    }

    private static final class SocketPeer implements WorkerPeer {

        private final Socket socket;
        private final BufferedReader reader;
        private final BufferedWriter writer;

        private SocketPeer(Socket socket) throws IOException {
            this.socket = socket;
            reader = new BufferedReader(new InputStreamReader(
                    socket.getInputStream(),
                    StandardCharsets.UTF_8
            ));
            writer = new BufferedWriter(new OutputStreamWriter(
                    socket.getOutputStream(),
                    StandardCharsets.UTF_8
            ));
        }

        private static SocketPeer connect(int port) throws IOException {
            Socket socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout((int) WAIT.toMillis());
            return new SocketPeer(socket);
        }

        @Override
        public void send(String message) throws IOException {
            writer.write(message);
            writer.write('\n');
            writer.flush();
        }

        @Override
        public String receive() throws IOException {
            String message = reader.readLine();
            if (message == null) {
                throw new AssertionError("Expected a Socket message");
            }
            return message;
        }

        @Override
        public boolean awaitClosed() throws IOException {
            return reader.readLine() == null;
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Test cleanup only.
            }
        }
    }

    private final class TestRemoteApi {

        private final ConcurrentLinkedQueue<Map<String, DeliveryCommand>>
                commandBatches = new ConcurrentLinkedQueue<>();
        private final List<List<DeliveryReport>> appendedResults =
                new CopyOnWriteArrayList<>();
        private final List<String> verifiedWorkerIds =
                new CopyOnWriteArrayList<>();
        private final AtomicInteger verificationCount = new AtomicInteger();
        private final ScriptedHttpServer server = new ScriptedHttpServer(
                this::handle
        );
        private volatile int verificationStatus = 204;
        private String preparedEndpoint;
        private String preparedTransport;
        private final AtomicInteger prepareCount = new AtomicInteger();

        private TestRemoteApi() {
            httpServers.add(server);
        }

        private Response handle(ScriptedHttpServer.Request request) {
            if (request.rawPath().endsWith("/workers:prepare")) {
                prepareCount.incrementAndGet();
                return new Response(200, Jsons.toJson(Map.of(
                        "status", "prepared",
                        "workerId", WORKER_ID, "transportType", preparedTransport,
                        "endpointUri", preparedEndpoint
                )));
            }
            if (request.rawPath().endsWith("/commands:consume")) {
                return commandResponse(commandBatches.poll());
            }
            if (request.rawPath().endsWith("/results:append")) {
                List<DeliveryReport> results = Jsons.parseArray(request.body())
                        .stream()
                        .map(this::decodeReport)
                        .toList();
                appendedResults.add(List.copyOf(results));
                return new Response(202, Jsons.toJson(Map.of(
                        "acceptedCount",
                        results.size(),
                        "rejectedCount",
                        0
                )));
            }
            return new Response(404, "{}");
        }

        private DeliveryReport decodeReport(Object value) {
            if (!(value instanceof Map<?, ?> fields)) {
                throw new IllegalArgumentException(
                        "Report request item must be an object"
                );
            }
            Map<String, Object> copied = new java.util.LinkedHashMap<>();
            fields.forEach((name, field) -> copied.put(
                    String.valueOf(name),
                    field
            ));
            DeliveryReport report = codec.decodeDeliveryReport(copied);
            if (report == null) {
                throw new IllegalArgumentException("Report is invalid");
            }
            return report;
        }

        private CompletionStage<Decision> verifyRoute(
                String adapterId,
                String workerId
        ) {
            verificationCount.incrementAndGet();
            verifiedWorkerIds.add(workerId);
            return CompletableFuture.completedFuture(
                    verificationStatus == 204
                            ? Decision.VERIFIED
                            : Decision.REJECTED
            );
        }

        private Response commandResponse(
                Map<String, DeliveryCommand> commands
        ) {
            Map<String, Object> encoded = new LinkedHashMap<>();
            if (commands != null) {
                commands.forEach((target, command) -> encoded.put(
                        target,
                        Jsons.parseObject(codec.encodeDeliveryCommand(
                                command
                        ))
                ));
            }
            return new Response(200, Jsons.toJson(encoded));
        }

    }
}
