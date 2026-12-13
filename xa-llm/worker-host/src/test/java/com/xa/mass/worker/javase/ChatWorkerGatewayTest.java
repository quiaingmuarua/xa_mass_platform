package com.xa.mass.worker.javase;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ChatWorkerGatewayTest {
    @TempDir Path directory;

    @Test
    void credentialFileIsRelativeAndAuthorizationStaysOnTheGateway() throws Exception {
        var config = directory.resolve("alpha.json");
        Files.writeString(directory.resolve("gateway.json"), "{\"keyId\":\"chat\",\"secret\":\"synthetic\"}");
        var credential = ChatWorker.readGatewayCredential(config, "gateway.json");
        var runtime = URI.create("https://worker.example");
        credential.validateEndpointUri(runtime, URI.create("wss://worker.example/api/v1/worker-delivery/websocket"));
        assertTrue(credential.authorizationHeader().startsWith("Basic "));
        assertThrows(IllegalArgumentException.class, () ->
                credential.validateEndpointUri(runtime, URI.create("wss://other.example/socket")));
        assertThrows(IllegalArgumentException.class, () ->
                credential.validateEndpointUri(runtime, URI.create("ws://worker.example/socket")));
    }

    @Test
    void localWorkerAndInvalidPrivateConfiguration() throws Exception {
        var config = directory.resolve("alpha.json");
        ChatHostConfig.validateRuntime(URI.create("http://127.0.0.1:18182"), null);
        assertThrows(IllegalArgumentException.class, () ->
                ChatHostConfig.validateRuntime(URI.create("http://remote.example"), null));
        Files.writeString(directory.resolve("bad.json"), "{\"keyId\":\"chat\",\"unexpected\":\"do-not-echo\"}");
        var error = assertThrows(IllegalArgumentException.class, () -> ChatWorker.readGatewayCredential(config, "bad.json"));
        assertNull(error.getCause());
        assertFalse(error.getMessage().contains("do-not-echo"));
    }
}
