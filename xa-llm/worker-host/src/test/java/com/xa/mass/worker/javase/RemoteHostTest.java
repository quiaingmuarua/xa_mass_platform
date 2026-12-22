package com.xa.mass.worker.javase;

import com.xa.mass.workerdelivery.json.Jsons;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RemoteHostTest {
    @TempDir Path directory;

    private Path config(Map<String, Object> p) throws Exception {
        Files.writeString(directory.resolve("runtime.key"), "xak_fixture_access");
        Files.writeString(directory.resolve("private.key"), "private-test-upstream");
        var file = directory.resolve("worker.json");
        var channel = Map.of("endpoint","https://private.example.test/v1/messages",
                "authentication","bearer","modelMapping", Map.of("flash","upstream/flash","pro","upstream/pro"));
        var input = Map.of("runtimeApiBaseUrl","https://worker.example","hostKey","lab","statusFile","state.json",
                "providerAccessKeyFile","runtime.key","management", Map.of("enabled",true,"revision",1),
                "apiProviders", Map.of("relay",channel),"providers", p.isEmpty()?Map.of():Map.of("first",p));
        Files.writeString(file, Jsons.toJson(input));
        return file;
    }

    private Map<String,Object> instance() {
        return new HashMap<>(Map.of("apiProvider","relay","apiKeyFile","private.key","maxParallel",1,
                "enabled",false,"models",List.of("flash")));
    }

    private Map<String,Object> read(RemoteHost host) {
        String response = host.handle(Map.of("schemaVersion",1L,"operation","DESCRIBE","hostKey","lab","offset",0L));
        for (String marker:List.of("private.example","private-test","private.key","runtime.key","xak_fixture","state.json"))
            assertFalse(response.contains(marker));
        return Jsons.parseObject(response);
    }

    private Map<String,Object> change(RemoteHost host) {
        return new HashMap<>(Map.of("schemaVersion",1L,"operation","CONFIGURE","hostKey","lab","providerId","first",
                "bootId",read(host).get("bootId"),"operationId",UUID.randomUUID().toString(),
                "expectedRevision",1L,"models",List.of("pro"),"maxParallel",3L));
    }

    @Test void lostReceiptCannotRepeatAnEditOrOverruleRestart() throws Exception {
        var file = config(instance());
        Map<String,Object> request;
        try (var host = new RemoteHost(file)) {
            request = change(host);
            assertFalse(host.handle(request).contains("error"));
            var saved = Files.readString(file);
            assertEquals(2L,read(host).get("revision"));
            assertFalse(host.handle(request).contains("error"));
            assertEquals(saved,Files.readString(file));
            var different = new HashMap<>(request);
            different.put("maxParallel",2L);
            assertTrue(host.handle(different).contains("operation_conflict"));
            assertEquals(saved,Files.readString(file));
            assertTrue(saved.contains("private.key"));
            assertFalse(saved.contains("private-test"));
        }
        try (var host = new RemoteHost(file)) {
            assertTrue(host.handle(request).contains("identity_changed"));
            assertEquals(2L,read(host).get("revision"));
            var config = ChatHostConfig.read(file);
            assertEquals(3,config.replicas().size());
            assertEquals(List.of("pro"),config.supply().providers().get("first").models());
            assertEquals("lab/first/3",config.replicas().getLast().clientKey());
        }
    }

    @Test void outsideChangesAndUnapprovedFieldsNeverReachDisk() throws Exception {
        var file = config(instance());
        try (var host = new RemoteHost(file)) {
            String prior = Files.readString(file);
            var request = change(host);
            request.put("apiKeyFile","other.key");
            assertTrue(host.handle(request).contains("invalid_configuration"));
            request.remove("apiKeyFile");
            request.put("models",List.of("not-mapped"));
            assertTrue(host.handle(request).contains("invalid_configuration"));
            assertEquals(prior, Files.readString(file));
            Files.writeString(file,prior + "\n");
            assertTrue(host.handle(change(host)).contains("source_changed"));
            assertEquals(prior+"\n",Files.readString(file));
        }
    }

    @Test void emptyHostAndNonEditableDeclarationsAreObservable() throws Exception {
        try (var host = new RemoteHost(config(Map.of()))) {
            assertEquals(Map.of(),read(host).get("providers"));
        }
        var custom = instance();
        custom.put("clientWorkerKeys",List.of("private-coordinate"));
        try (var host = new RemoteHost(config(custom))) {
            assertFalse(read(host).toString().contains("private-coordinate"));
            assertTrue(host.handle(change(host)).contains("custom_identity"));
        }
        var inline = Map.<String,Object>of("endpoint","http://127.0.0.1:18119/v1/messages","models",List.of("flash"),
                "apiKeys", List.of("private-test-upstream"),"authentication","bearer","maxParallel",1);
        try (var host = new RemoteHost(config(inline))) {
            assertTrue(host.handle(change(host)).contains("inline_credentials"));
        }
        assertFalse(Files.exists(directory.resolve("state.json")));
    }
}
