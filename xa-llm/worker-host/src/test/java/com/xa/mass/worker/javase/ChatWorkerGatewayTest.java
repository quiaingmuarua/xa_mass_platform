package com.xa.mass.worker.javase;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ChatWorkerGatewayTest {
    @TempDir Path directory;

    @Test
    void credentialFileIsRelativeAndAuthorizationStaysOnTheGateway() throws Exception {
        var config = directory.resolve("alpha.json");
        Files.writeString(directory.resolve("gateway.json"), "{\"keyId\":\"chat\",\"secret\":\"synthetic\"}");
        var worker = new ChatWorker(config, settings("gateway.json"));
        var runtime = URI.create("https://worker.example");
        var socket = URI.create("wss://worker.example/api/v1/worker-delivery/websocket");
        var request = StreamingWorker.socketRequest(runtime, socket, worker.gatewayCredential());
        assertEquals(worker.gatewayCredential().authorizationHeader(), request.header("Authorization"));
        assertThrows(IllegalArgumentException.class, () -> StreamingWorker.socketRequest(
                runtime, URI.create("wss://other.example/socket"), worker.gatewayCredential()));
        assertThrows(IllegalArgumentException.class, () -> StreamingWorker.socketRequest(
                runtime, URI.create("ws://worker.example/socket"), worker.gatewayCredential()));
    }

    @Test
    void localWorkerAndInvalidPrivateConfiguration() throws Exception {
        var config = directory.resolve("alpha.json");
        var worker = new ChatWorker(config, settings(null));
        assertNull(StreamingWorker.socketRequest(URI.create("http://127.0.0.1:18182"),
                URI.create("ws://127.0.0.1:18183/socket"), worker.gatewayCredential()).header("Authorization"));
        Files.writeString(directory.resolve("bad.json"), "{\"keyId\":\"chat\",\"unexpected\":\"do-not-echo\"}");
        var error = assertThrows(IllegalArgumentException.class, () -> new ChatWorker(config, settings("bad.json")));
        assertNull(error.getCause());
        assertFalse(error.getMessage().contains("do-not-echo"));
    }

    private static Map<String, Object> settings(String file) {
        var config = new HashMap<String, Object>();
        config.put("endpoint", "http://127.0.0.1:8080/v1/chat/completions");
        config.put("model", "qwen3-0.6b");
        config.put("apiKey", "local");
        if (file != null) config.put("gatewayCredentialFile", file);
        return config;
    }
}
