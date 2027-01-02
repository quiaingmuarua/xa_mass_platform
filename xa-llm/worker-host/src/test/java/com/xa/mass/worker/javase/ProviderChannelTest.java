package com.xa.mass.worker.javase;

import static org.junit.jupiter.api.Assertions.*;

import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProviderChannelTest {
    @TempDir Path directory;
    private static final String CONFIG = """
            {"hostKey":"test","runtimeApiBaseUrl":"http://127.0.0.1:18500","statusFile":"status.json",
            "apiProviders":{"shared":{"endpoint":"https://private.example/tenant/v1/messages",
            "authentication":"x-api-key","modelMapping":{"real":"vendor/real","b":"b"}}},
            "providers":{
            "one":{"apiProvider":"shared","models":["real","b"],"usageType":"subscription","maxParallel":2,
                   "apiKeyFile":"one.key","awaitHealth":true},
            "two":{"apiProvider":"shared","models":["real"],"maxParallel":1,"apiKeyFile":"two.key"},
            "old":{"endpoint":"http://127.0.0.1:8080/v1/messages","models":["real"],"maxParallel":1}}}
            """;

    private ChatHostConfig read(String input) throws IOException {
        Files.writeString(directory.resolve("one.key"), "key-one\n");
        Files.writeString(directory.resolve("two.key"), "key-two\n");
        return ChatHostConfig.read(Files.writeString(directory.resolve("worker.json"), input));
    }

    private static Map<String, Object> input(String body) {
        return Map.of("headers", Map.of("x-api-key", "consumer-secret"), "messagesBody", body);
    }

    @Test void oneAccountInstallsOneSetOfWorkersAndNeverCrossesProtocolOrModel() throws Exception {
        String data = """
                {"hostKey":"test","runtimeApiBaseUrl":"http://127.0.0.1:18500","statusFile":"status.json",
                 "apiProviders":{"local":{"definitionId":"direct","definitionRevision":1,"protocols":{
                 "anthropic_messages":{"endpoint":"https://one.example/v1/messages","authentication":"x-api-key",
                    "modelMapping":{"flash":"message-flash","pro":"message-pro"}},
                 "openai_responses":{"endpoint":"https://two.example/responses","authentication":"bearer",
                    "modelMapping":{"flash":"code-flash","pro":"code-pro"}}}}},
                 "providers":{"one":{"apiProvider":"local","maxParallel":100,"apiKeyFile":"one.key"%s}}}
                """;
        String subset = """
                ,"modelsByProtocol":{"anthropic_messages":["pro","flash"],"openai_responses":["flash"]}""";
        var full = read(data.formatted(""));
        assertEquals(100,full.replicas().size());
        assertEquals(List.of("flash","pro"),full.supply().providers().get("one").modelsByProtocol().get("openai_responses"));
        assertThrows(IllegalArgumentException.class, () -> read(data.formatted(",\"awaitHealth\":true")));
        var limited = read(data.formatted(subset));
        assertEquals(100,limited.replicas().stream().map(ChatHostConfig.Replica::clientKey).distinct().count());
        var provider = limited.replicas().getFirst().upstream();
        assertTrue(limited.replicas().stream().allMatch(r -> r.upstream() == provider));
        var facts = provider.properties("one",1);
        assertEquals("[\"flash\",\"pro\"]",facts.get("chat.models"));
        assertEquals(facts.get("chat.models"),facts.get("chat.messages.models"));
        assertEquals("[\"flash\"]",facts.get("chat.responses.models"));
        assertTrue(facts.get("llm.channelFingerprint").startsWith("v3:"));
        var messages = Map.<String,Object>of("protocol","anthropic_messages","messagesBody",
                "{\"model\":\"pro\",\"messages\":[],\"max_tokens\":4}");
        var sent = provider.request(messages,"m");
        assertEquals("https://one.example/v1/messages",sent.url().toString());
        assertEquals("message-pro",sent.tag(String.class));
        assertEquals("key-one",sent.header("x-api-key"));
        assertNull(sent.header("Authorization"));
        String raw = "{\"store\":false,\"stream\":true,\"model\":\"flash\",\"input\":\"flash\"}";
        var responses = Map.<String,Object>of("protocol","openai_responses","responsesBody",raw);
        var code = provider.request(responses,"r");
        assertEquals("https://two.example/responses",code.url().toString());
        assertEquals("code-flash",code.tag(String.class));
        assertEquals("Bearer key-one",code.header("Authorization"));
        assertNull(code.header("x-api-key"));
        assertThrows(IOException.class,()->provider.request(Map.of("protocol","openai_responses",
                "responsesBody",raw.replace("flash","pro")),"denied"));
        assertThrows(IOException.class,()->provider.request(Map.of("protocol","anthropic_messages",
                "messagesBody",raw),"denied"));
        assertThrows(IOException.class,()->provider.request(Map.of("protocol","openai_responses",
                "messagesBody","{}","responsesBody",raw),"denied"));
        for (var invalid : List.of(",\"models\":[\"flash\"]",subset.replace("[\"flash\"]","[]"),
                subset.replace("[\"flash\"]","[\"missing\"]"),subset.replace("openai_responses","unknown")))
            assertThrows(IllegalArgumentException.class,()->read(data.formatted(invalid)));
    }

    @Test void responsesUsesOneLinkedBearerEndpointAndOnlyRewritesTheTopLevelModel() throws Exception {
        var config = new ApiProviderConfig("local", java.net.URI.create("https://edge.example/tenant/v1/responses"),
                "bearer", Map.of("real","vendor/real"),"channel", 1L);
        assertTrue(config.review.fingerprint().startsWith("v2:"));
        var provider = new MessagesProvider(List.of("real"), config, "synthetic", "h", "p", null);
        String body = """
                {"model":"real","input":[{"type":"reasoning","encrypted_content":"opaque"},
                  {"type":"function_call_output","call_id":"id","output":"model=real"}],
                 "tools":[{"type":"namespace","tools":[{"type":"function","name":"read","parameters":{"model":"real"}}]}],
                 "parallel_tool_calls":true,"stream":true,"store":false}
                """;
        var request = provider.request(Map.of("protocol","openai_responses","responsesBody",body,
                "headers",Map.of("authorization","caller","Cookie","secret","anthropic-version","test"),"beta",true),"id");
        assertEquals(config.single().endpoint().toASCIIString(),request.url().toString());
        assertEquals("Bearer synthetic",request.header("Authorization"));
        assertNull(request.header("Cookie"));
        assertNull(request.header("anthropic-version"));
        assertTrue(request.body().isOneShot());
        var bytes=new Buffer();
        request.body().writeTo(bytes);
        assertEquals(body.replaceFirst("\"real\"","\"vendor/real\""),bytes.readUtf8());
        assertThrows(IOException.class,()->provider.request(input(body),"id"));
        var messages = new MessagesProvider(List.of("real"), java.net.URI.create("https://host.example/v1/messages"),"bearer","k");
        assertThrows(IOException.class,()->messages.request(Map.of("protocol","openai_responses","responsesBody",body),"id"));
        for (var extra : List.of("\"store\":true", "\"background\":true", "\"previous_response_id\":\"r\"",
                "\"conversation\":\"c\"", "\"service_tier\":\"priority\"",
                "\"tool_choice\":{\"type\":\"web_search\"}", "\"unknown\":1")) {
            assertThrows(IllegalArgumentException.class,()->MessagesModelToken.responses("{"+extra+","+body.substring(1)));
        }
        for (var invalid : List.of(body.replace("false","true"),body.replace(":true",":false"),
                body.replace("{\"type\":\"reasoning\",\"encrypted_content\":\"opaque\"}", "{\"role\":\"user\"}"),
                body.replace("function\"","web_search\""),body.replace("reasoning","input_file"),
                body.replace("\"model\":\"real\"","\"model\":\"real\",\"model\":\"fake\"")))
            assertThrows(IllegalArgumentException.class,()->MessagesModelToken.responses(invalid));
    }

    @Test void linkedLocalAuthenticationIsCheckedForEveryInstance() throws Exception {
        var old = CONFIG.replace("https://private.example/tenant", "http://127.0.0.1:8080")
                .replace(",\"apiKeyFile\":\"two.key\"", "");
        var legacy = read(old).supply();
        assertEquals(1, legacy.schemaVersion());
        assertTrue(legacy.providers().get("one").credentialConfigured());
        assertFalse(legacy.providers().get("two").credentialConfigured());
        String linked = old.replace("\"shared\":{", "\"shared\":{\"definitionId\":\"gateway\",\"definitionRevision\":3,");
        assertThrows(IllegalArgumentException.class, () -> read(linked));
        var none = linked.replace("x-api-key","none");
        assertThrows(IllegalArgumentException.class, () -> read(none));
        var valid = none.replace("\"apiKeyFile\":\"one.key\",", "");
        var linkedConfig = read(valid);
        var props = linkedConfig.replicas().getFirst().upstream().properties("test", 1);
        assertEquals("shared", props.get("llm.apiProvider"));
        assertEquals("gateway", props.get("llm.definitionId"));
        assertEquals("3", props.get("llm.definitionRevision"));
        assertFalse(props.containsKey("llm.qualifiedApiProvider"));
        assertEquals(List.of("b", "real"), MessagesProvider.advertisedModels(props.get("chat.models")));
        assertThrows(IllegalArgumentException.class, () -> MessagesProvider.advertisedModels("[\"real\",\"real\"]"));
        var summary = linkedConfig.supply();
        assertEquals(2, summary.schemaVersion());
        assertEquals("none", summary.apiProviders().get("shared").authentication());
        assertEquals(3L, summary.apiProviders().get("shared").definitionRevision());
        assertThrows(IllegalArgumentException.class, () -> read(valid.replace("http://127.0.0.1:8080", "https://example.com")));
        assertThrows(IllegalArgumentException.class, () -> read(valid.replace("\"definitionRevision\":3,", "")));
        assertThrows(IllegalArgumentException.class, () -> read(valid.replace("none", "bearer")));
    }

    @Test void sameChannelKeepsInstanceCredentialsAndModelSubsetsSeparate() throws Exception {
        var config = read(CONFIG);
        assertEquals(List.of("test/one/1", "test/one/2", "test/two/1", "test/old/1"),
                config.replicas().stream().map(ChatHostConfig.Replica::clientKey).toList());
        var first = config.replicas().getFirst().upstream();
        var second = config.replicas().get(2).upstream();
        var props = first.properties("test", 1);
        assertEquals("shared", props.get("llm.apiProvider"));
        assertEquals("subscription", props.get("llm.usageType"));
        assertFalse(props.containsKey("llm.definitionId"));
        assertEquals("[\"b\",\"real\"]", props.get("chat.models"));
        assertFalse(second.properties("test", 1).containsKey("llm.usageType"));
        assertFalse(config.replicas().getLast().upstream().properties("test", 1).containsKey("llm.apiProvider"));
        var body = input("{\"model\":\"real\"}");
        assertEquals("key-one", first.request(body, "a").header("x-api-key"));
        assertEquals("key-two", second.request(body, "b").header("x-api-key"));
        assertThrows(IOException.class, () -> second.request(input("{\"model\":\"b\"}"), "s"));
        String privateData = config.toString() + config.replicas() + Jsons.toJson(config.summary()) + props;
        for (String hidden : List.of("private.example", "one.key", "key-one", "key-two", "vendor/real"))
            assertFalse(privateData.contains(hidden));
    }

    @Test void offlineDeclarationsKeepUnusedRoutesAndNeverExposeFilesOrReplicaKeys() throws Exception {
        String input = CONFIG.replace("\"shared\":{", """
                "unused":{"endpoint":"https://private.example/v1/messages","authentication":"bearer",
                "modelMapping":{"future":"vendor/future"}},"shared":{
                """).replace("Parallel\":2", "Parallel\":200");
        read(input);
        var file = directory.resolve("worker.json");
        var checked = ChatHostConfig.read(file, false);
        assertTrue(checked.replicas().isEmpty());
        var summary = checked.supply();
        assertEquals(200, summary.providers().get("one").maxParallel());
        assertEquals(3, summary.providers().size());
        assertEquals("vendor/future", summary.apiProviders().get("unused").modelMapping().get("future"));
        assertNull(summary.providers().get("old").apiProvider());
        assertFalse(summary.providers().get("old").credentialConfigured());
        assertTrue(summary.providers().get("two").credentialConfigured());
        assertThrows(UnsupportedOperationException.class, () -> summary.providers().clear());
        assertFalse(Jsons.toJson(checked.summary()).contains("vendor/"));
        var builtIn = input.replaceFirst(",\"runtimeApiBaseUrl\".*?,\"statusFile\":\"status.json\"", "")
                .replace(",\"awaitHealth\":true", "");
        var localFile = Files.writeString(directory.resolve("builtin.json"), builtIn);
        var local = BuiltInHostConfig.read(localFile.toString()).supply();
        assertEquals(summary.apiProviders(), local.apiProviders());
        assertEquals(summary.providers(), local.providers());
        for (String hidden : List.of("private.example", "one.key", "key-one", "key-two", "127.0.0.1", "status.json"))
            assertFalse((ChatWorkerHost.supplyJson(summary) + ChatWorkerHost.supplyJson(local)).contains(hidden));
        assertFalse(Files.exists(directory.resolve("status.json")));
        for (String option : List.of("--supply-summary", "--built-in"))
            assertThrows(IllegalArgumentException.class, () -> ChatWorkerHost.main(
                    new String[]{"--config", file.toString(), option}));
    }

    @Test void onlyTheTopLevelTokenChangesAndSameNameUsesTheOriginalText() throws Exception {
        var provider = read(CONFIG).replicas().getFirst().upstream();
        String extra = "\"tools\":[{\"model\":\"real\",\"k\":1.2300e+2,\"n\":1234567890123456789012345678}],"
                + "\"messages\":[{\"text\":\"😀中文 real\",\"signature\":\"real\"}],\"stream\":true";
        String model = "\"mo\\u0064el\" : \"re\\u0061l\"";
        for (String raw : List.of("{"+model+",\n"+extra+"}", "{"+extra+", "+model+"}",
                "{ \"other\":9, "+model+", "+extra+"}")) {
            var request = provider.request(input(raw), "s");
            var buffer = new Buffer();
            request.body().writeTo(buffer);
            assertArrayEquals(raw.replace("\"re\\u0061l\"", "\"vendor/real\"").getBytes(StandardCharsets.UTF_8),
                    buffer.readByteArray());
            assertEquals("text/event-stream", request.header("Accept"));
            assertEquals("vendor/real", request.tag(String.class));
        }
        String raw = "{\"model\":\"\\u0062\",\"text\":\"" + "b".repeat(2_097_122) + "\"}";
        assertSame(raw, MessagesModelToken.read(raw).replace(raw, "b"));
        var buffer = new Buffer();
        provider.request(input(raw), "s").body().writeTo(buffer);
        assertEquals(raw, buffer.readUtf8());
        for (String malformed : List.of("[]", "{}", "bad", "{\"model\":null}",
                "{\"model\":\"real\",\"mo\\u0064el\":\"b\"}", "{\"model\":\"real\"} {}", "{\"model\":\"missing\"}"))
            assertThrows(IOException.class, () -> provider.request(input(malformed), "s"));
    }

    @Test void badChannelsFailBeforeAnyRegistrationWithoutSecretText() {
        for (String bad : List.of(
                CONFIG.replace("\"modelMapping\"", "\"unknown\""),
                CONFIG.replace("{\"real\":\"vendor/real\",\"b\":\"b\"}", "{}"),
                CONFIG.replace("\"vendor/real\"", "\"../bad\""),
                CONFIG.replace("\"vendor/real\"", "\"bad:name\""),
                CONFIG.replace("\"vendor/real\"", "\"b\"").replace("\"b\":\"b\"", "\"b\":\"next\""),
                CONFIG.replace("\"real\":\"vendor/real\"", "\"*\":\"vendor/real\""),
                CONFIG.replace("\"real\":\"vendor/real\"", "\"real\":\"real\",\"real\":\"vendor/real\""),
                CONFIG.replace("\"real\",\"b\"", "\"real\",\"no-mapping\""),
                CONFIG.replace("\"apiProvider\":\"shared\"", "\"apiProvider\":\"unknown\""),
                CONFIG.replace("\"apiProvider\":\"shared\"", "\"apiProvider\":\"shared\",\"authentication\":\"bearer\""),
                CONFIG.replace("\"apiProvider\":\"shared\"", "\"apiProvider\":\"shared\",\"endpoint\":\"secret\""),
                CONFIG.replace("\"apiProvider\":\"shared\"", "\"apiProvider\":\"shared\",\"apiKeys\":[\"key-one\"]"),
                CONFIG.replace("\"subscription\"", "\"untrusted\""),
                CONFIG.replace(",\"apiKeyFile\":\"two.key\"", ""),
                CONFIG.replace("\"two.key\"", "\"status.json\""),
                CONFIG.replace("\"x-api-key\"", "\"untrusted\""),
                CONFIG.replace("https://", "http://"))) {
            var ex = assertThrows(IllegalArgumentException.class, () -> read(bad));
            assertFalse(ex.getMessage().contains("private.example") || ex.getMessage().contains("key-one"));
        }
    }
}
