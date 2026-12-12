package com.xa.mass.worker.consumer;

import com.xa.mass.transport.client.WorkerTransportType;
import com.xa.mass.worker.error.WorkerException;
import com.xa.mass.worker.javase.JavaWorker;
import com.xa.mass.worker.runtime.WorkerGatewayCredential;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PublicPreparationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final WorkerGatewayCredential KEY = WorkerGatewayCredential.of("fixture", "private-test");

    private static JavaWorker.Preparation open(URI runtime, Map<String,String> properties, WorkerGatewayCredential credential) {
        return JavaWorker.openPreparation(runtime, "supply", "stable", properties, WorkerTransportType.WEBSOCKET,
                TIMEOUT, credential);
    }

    @Test void protectsIdentityAndPreservesCooldownAndTheCompleteSnapshot() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var uri = server.url("/").uri();
            assertThrows(IllegalArgumentException.class, () -> open(uri, Map.of("clientWorkerKey", "replacement"), null));
            assertThrows(IllegalArgumentException.class, () -> open(uri, Map.of(), KEY));
            var supplied = new HashMap<>(Map.of("capacity", "small"));
            try (var handle = open(uri, supplied, null)) {
                supplied.clear();
                assertThrows(UnsupportedOperationException.class, () -> handle.properties().clear());
                server.enqueue(new MockResponse.Builder().body("""
                        {"status":"cooldown","workerId":"id","cooldownUntilMillis":2345}
                        """).build());
                var result = handle.prepare();
                assertEquals(2345L, result.cooldownUntilMillis());
                assertNull(result.preparedWorker());
                assertEquals("id", result.workerId());
                assertEquals(Map.of("clientWorkerKey","stable","capacity","small"), handle.properties());
                assertEquals(handle.properties(), Jsons.parseObject(server.takeRequest(3, TimeUnit.SECONDS)
                        .getBody().utf8()).get("workerProperties"));
                handle.close();
                assertThrows(IllegalStateException.class, handle::prepare);
            }
        }
    }

    @Test void closeCancelsTheInFlightPrepare() throws Exception {
        try (var server = new MockWebServer(); var thread = Executors.newSingleThreadExecutor()) {
            server.start();
            try (var handle = open(server.url("/").uri(), Map.of(), null)) {
                var pending = thread.submit(handle::prepare);
                assertNotNull(server.takeRequest(3, TimeUnit.SECONDS));
                handle.close();
                var failure = assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
                assertInstanceOf(IOException.class, failure.getCause());
                server.enqueue(new MockResponse.Builder().code(503).build());
            }
        }
    }

    @Test void authenticatedPrepareRequiresAnEndpointOnTheTrustedOrigin(@TempDir Path dir) throws Exception {
        var cert = new HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build();
        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("fixture", cert.certificate());
        var path = dir.resolve("trust.p12");
        try (var out = Files.newOutputStream(path)) { store.store(out, "fixture".toCharArray()); }
        var old = System.setProperty("javax.net.ssl.trustStore", path.toString());
        var pass = System.setProperty("javax.net.ssl.trustStorePassword", "fixture");
        try (var server = new MockWebServer()) {
            server.useHttps(new HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory());
            server.start();
            try (var handle = open(server.url("/").uri(), Map.of(), KEY)) {
                server.enqueue(new MockResponse.Builder().body("""
                        {"status":"prepared","workerId":"id","transportType":"WEBSOCKET","endpointUri":"wss://foreign.invalid/ws"}
                        """).build());
                assertThrows(WorkerException.class, handle::prepare);
                assertEquals(KEY.authorizationHeader(), server.takeRequest(3, TimeUnit.SECONDS).getHeaders().get("Authorization"));
            }
        } finally {
            restore("javax.net.ssl.trustStore", old);
            restore("javax.net.ssl.trustStorePassword", pass);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key); else System.setProperty(key, value);
    }
}
