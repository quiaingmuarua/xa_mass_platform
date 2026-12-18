package com.xa.mass.worker.javase;

import static org.assertj.core.api.Assertions.assertThat;

import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkers;
import com.xa.mass.shortsse.ChatResources;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

class BuiltInChatHostTest {
    @Configuration(proxyBeanMethods = false)
    @Import(BuiltInChatHost.class)
    static class Enabled {}

    @TempDir Path home;
    private static final String FILE = "xa.mass.scenarios.llm.built-in-host-file=";
    private static final String LOCAL = """
            {"models":["a","b"],"maxParallel":1,"endpoint":"http://127.0.0.1:1/v1/messages"}
            """.trim();
    private static final String REMOTE = """
            {"models":["b"],"maxParallel":1,"endpoint":"https://private.example/v1/messages",
             "authentication":"x-api-key","apiKeyFile":"key"}
            """.trim();

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Enabled.class)
            .withBean(ChatResources.class, () -> ChatResources.declare("a", List.of(
                    new ChatResources.Declaration("a", null, false, List.of("alias")),
                    new ChatResources.Declaration("b", null, false, null)), 32, 64, 5000));

    private ApplicationContextRunner config(String providers) throws Exception {
        var path = home.resolve("builtin.json");
        Files.writeString(path, "{\"hostKey\":\"one\",\"providers\":{" + providers + "}}");
        return runner.withPropertyValues(FILE + path);
    }

    @Test void sharedChannelChecksItsOwnMappingIndependentlyOfTheCatalog() throws Exception {
        Files.writeString(home.resolve("key"), "private-fixture");
        String config = """
                {"hostKey":"here","apiProviders":{"route":{"endpoint":"https://private.example/v1/messages",
                "authentication":"bearer","modelMapping":{"a":"vendor/a","future":"vendor/future"}}},
                "providers":{"inline":%s,"one":{"apiProvider":"route","models":["a","future"],"maxParallel":2,
                "apiKeyFile":"key","usageType":"subscription"}}}
                """.formatted(LOCAL);
        var file = home.resolve("mixed.json");
        Files.writeString(file, config);
        runner.withPropertyValues(FILE + file).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(BuiltInChatHost.Host.class).clients).containsOnlyKeys("inline", "one");
        });
        for (String bad : List.of(config.replace("vendor/future", "bad:name"),
                config.replace("[\"a\",\"future\"]", "[\"b\"]"),
                config.replace("[\"a\",\"future\"]", "[\"alias\"]"),
                config.replace("\"apiProvider\":\"route\"", "\"apiProvider\":\"missing\""),
                config.replace("\"subscription\"", "\"private-fixture\""))) {
            Files.writeString(file, bad);
            runner.withPropertyValues(FILE + file).run(ctx -> {
                assertThat(ctx).hasFailed();
                assertThat(ctx.getStartupFailure()).hasStackTraceContaining("built-in-host-file");
                assertThat(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(ctx.getStartupFailure())
                        .getMessage()).doesNotContain("private.example", "private-fixture");
            });
        }
    }

    @Test void inlineSupplySurvivesCatalogChangesWithoutPublishingItsModels() throws Exception {
        config("\"future\":" + LOCAL.replace("[\"a\",\"b\"]", "[\"future\"]")).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(BuiltInChatHost.Host.class).clients).containsOnlyKeys("future");
            assertThat(ctx.getBean(ChatResources.class).models()).extracting(ChatResources.Model::modelId)
                    .containsExactly("a", "b");
        });
    }

    @Test void optionalAndStrict() throws Exception {
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(BuiltInWorkers.class));
        for (String file : List.of("", "missing.json"))
            runner.withPropertyValues(FILE + file).run(ctx -> assertThat(ctx).hasFailed());
        for (String invalid : List.of("oops", "{\"hostKey\":\"h\",\"providers\":{}}",
                "{\"hostKey\":\"h\",\"providers\":{},\"runtimeApiBaseUrl\":\"secret\"}")) {
            var file = Files.writeString(home.resolve("invalid.json"), invalid);
            runner.withPropertyValues(FILE + file).run(ctx -> assertThat(ctx).hasFailed());
        }
    }

    @ParameterizedTest @ValueSource(ints = {1, 16, 200})
    void oneDefinitionAndClientPerProviderWithoutOpeningConnections(int count) throws Exception {
        Files.writeString(home.resolve("key"), "fixture_private_key\n");
        var clients = new java.util.ArrayList<okhttp3.OkHttpClient>();
        config("\"first\":" + LOCAL.replace(":1,", ":" + count + ",") + ",\"other\":" + REMOTE).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var host = ctx.getBean(BuiltInChatHost.Host.class);
            assertThat(host.clients).hasSize(2);
            clients.addAll(host.clients.values());
            assertThat(clients).doesNotHaveDuplicates();
            assertThat(ctx.getBeansOfType(BuiltInWorkers.class).values())
                    .containsExactlyInAnyOrderElementsOf(host.workers.values()).hasSize(2)
                    .allMatch(d -> d.streams("chat-workers", "extension.worker.chat.turn"));
            assertThat(clients).allMatch(http -> http.connectionPool().connectionCount() == 0);
        });
        assertThat(clients).allMatch(http -> http.dispatcher().executorService().isShutdown());
    }

    @Test void rejectMalformedSecondProviderWithoutDisclosingPrivateData() throws Exception {
        Files.writeString(home.resolve("key"), "fixture_private_key");
        for (String bad : List.of(REMOTE.replace("https:", "http:"), REMOTE.replace("v1/messages", "v1/chat/completions"),
                REMOTE.replace("apiKeyFile", "apiKeys"), REMOTE.replace("x-api-key", "unsupported"),
                REMOTE.replace("\"key\"", "\"missing\""), REMOTE.replace("\"key\"", "\"builtin.json\""),
                REMOTE.replace("\"b\"", "\"bad:name\""), REMOTE.replace("\"b\"", "\"../other\""),
                LOCAL.replace(":1,", ":0,"), LOCAL.replace(":1,", ":15000,"), LOCAL.replace(":1,", ":1.5,"),
                LOCAL.replace("\"b\"", "\"a\""), LOCAL.replace("{", "{\"maxParallel\":2,"),
                LOCAL.replace("{", "{\"apiKeys\":\"fixture_private_key\","))) {
            config("\"first\":" + LOCAL + ",\"other\":" + bad).run(ctx -> {
                assertThat(ctx).hasFailed();
                assertThat(ctx.getStartupFailure()).hasStackTraceContaining("built-in-host-file");
                assertThat(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(ctx.getStartupFailure())
                        .getMessage()).doesNotContain("private.example", "fixture_private_key");
            });
        }
        config("\"first\":" + LOCAL + ",\"first\":" + LOCAL).run(ctx -> assertThat(ctx).hasFailed());
    }
}
