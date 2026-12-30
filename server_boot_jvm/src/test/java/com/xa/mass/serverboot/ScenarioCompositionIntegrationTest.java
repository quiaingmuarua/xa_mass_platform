package com.xa.mass.serverboot;

import com.xa.mass.scenario.messages.MessageCampaignsScenarioConfiguration;
import com.xa.mass.scenario.messages.MessageTaskService;
import com.xa.mass.scenario.batchchecks.BatchCheckTaskService;
import com.xa.mass.server.worker.observation.WorkerPropertyProjection;
import com.xa.mass.kernel.task.TaskRuntime;
import com.xa.mass.kernel.task.TaskResourceCatalog;
import com.xa.mass.kernel.worker.WorkerResourceCatalog;
import com.xa.mass.kernel.score.WorkerScoreCore;
import com.xa.mass.kernel.pacer.KernelPacerRuntime;
import com.xa.mass.workerdelivery.adapter.application.WorkerDeliveryAdapterManager;
import io.lettuce.core.RedisClient;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.SpringApplication;
import static org.assertj.core.api.Assertions.*;

@Tag("scenario-composition")
@Tag("preview-delivery")
class ScenarioCompositionIntegrationTest {
    private static final com.xa.mass.server.task.access.TaskCaller CALLER = com.xa.mass.server.testing.TaskCallers.caller("proof", "admin");
    private static final String TARGET = "--xa.mass.worker-assembly.target-pools.";
    private static final String POOL = TARGET + "pools.chat-model-target.";

    private static List<String> dimensions(String property, String... extra) {
        var args = new ArrayList<String>();
        args.add(POOL + "dimensions[0].name=model");
        args.add(POOL + "dimensions[0].source=worker");
        args.add(POOL + "dimensions[0].property-key=" + property);
        args.add(POOL + "dimensions[0].multi-value=true");
        for (int i = 0; i < extra.length; i += 2) {
            String field = POOL + "dimensions[" + (1 + i / 2) + "].";
            args.add(field + "name=" + extra[i]);
            args.add(field + "source=worker");
            args.add(field + "property-key=" + extra[i + 1]);
        }
        return args;
    }

    @ParameterizedTest @MethodSource("incompatibleTargets") @Timeout(90)
    void incompatibleLlmTargetFailsStartup(String expected, List<String> overrides) {
        assertThatThrownBy(() -> checkComposition(true, false, overrides))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasStackTraceContaining("XA LLM group=chat-workers").hasStackTraceContaining("worker.chat.model")
                .hasStackTraceContaining("chat-model-target").hasStackTraceContaining(expected);
    }

    static Stream<Arguments> incompatibleTargets() {
        return Stream.of(
                Arguments.of("chat.models", dimensions("chat.model")),
                Arguments.of("$order", dimensions("chat.models", "$order", "region")),
                Arguments.of("other-target", List.of(
                        POOL + "function-name=worker.other.model",
                        TARGET + "pools.other-target.function-name=worker.chat.model",
                        TARGET + "pools.other-target.fixed-window.timestamp-property=startMillis",
                        TARGET + "pools.other-target.fixed-window.count-property=used",
                        TARGET + "pools.other-target.fixed-window.max-count=10",
                        TARGET + "pools.other-target.fixed-window.window-millis=60000",
                        TARGET + "groups.chat-workers.pools.other-target.max-count=10")));
    }

    @ParameterizedTest @CsvSource({"false,false", "true,false", "true,true"}) @Timeout(90)
    void platformAndPreviewShareOnePlatform(boolean preview, boolean chatReference) throws Exception {
        checkComposition(preview, chatReference, List.of());
    }

    private void checkComposition(boolean preview, boolean chatReference, List<String> overrides) throws Exception {
        boolean messages = preview;
        String scope = "test_products_" + UUID.randomUUID().toString().replace("-", "");
        String redisUrl = System.getenv().getOrDefault("XA_MASS_REDIS_URL", "redis://127.0.0.1:6379/15");
        var ports = ScenarioPorts.allocate();
        URI base = URI.create("http://127.0.0.1:" + ports.http());
        var application = new SpringApplication(ServerBootConfiguration.class);
        application.setRegisterShutdownHook(false);
        String profiles = preview ? "preview" : "default";
        var arguments = new ArrayList<>(List.of("--spring.profiles.active=" + profiles, "--server.port=" + ports.http(),
                "--xa.test.users=classpath:users/proof-directory.json", "--xa.mass.redis.url=" + redisUrl, "--xa.mass.redis.scope=" + scope,
                    "--xa.test.database=" + scope,
                "--spring.web.resources.static-locations=" + Path.of(System.getProperty("xa.mass.test.frontend")).toUri(),
                "--logging.level.root=ERROR"));
        if (preview) arguments.add("--xa-local-preview-port=" + ports.http());
        if (preview && chatReference) {
            arguments.addAll(dimensions("chat.models", "provider", "llm.providerId",
                    "region", "region", "host", "llm.hostKey"));
            arguments.addAll(List.of("--xa.mass.scenarios.llm.preview-models[0].id=qwen3-0.6b",
                    "--xa.mass.scenarios.llm.preview-models[1].id=qwen3-1.7b"));
        }
        var storage = BatchCheckConfigurationFixture.properties(10);
        storage.forEach((key, value) -> {
            if (preview || key.startsWith("xa.mass.scenarios.batch-checks.")) arguments.add("--" + key + "=" + value);
        });
        if (preview) arguments.addAll(List.of(
                "--xa.mass.worker-delivery.adapter.remote-base-url=" + base,
                "--xa.mass.worker-delivery.adapter.instances.products-websocket.listen-port=" + ports.adapter(),
                "--xa.mass.worker-endpoints.endpoints.products-websocket.public-uri=ws://127.0.0.1:" + ports.adapter() + "/api/v1/worker-delivery/websocket"));
        arguments.addAll(overrides);
        try (var context = application.run(arguments.toArray(String[]::new));
             var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            if (!overrides.isEmpty()) return; // Invalid declarations must fail before any HTTP request.
            for (Class<?> owner : List.of(KernelPacerRuntime.class, WorkerDeliveryAdapterManager.class, RedisClient.class,
                    TaskRuntime.class, TaskResourceCatalog.class, WorkerResourceCatalog.class, WorkerScoreCore.class))
                assertThat(context.getBeansOfType(owner)).as("one shared %s", owner.getSimpleName()).hasSize(1);
            var directoryHttp = get(client, base, "/api/v1/projects");
            assertThat(directoryHttp.statusCode()).isEqualTo(200);
            if (preview) {
                assertThat(directoryHttp.body())
                        .contains("\"projectId\":\"messages\"", "\"projectId\":\"batch-checks\"", "\"projectId\":\"chat\"")
                        .doesNotContain("\"projectId\":\"default\"");
                var capabilityHttp = get(client, base, "/api/v1/projects/batch-checks/worker-groups");
                assertThat(capabilityHttp.statusCode()).isEqualTo(200);
                assertThat(capabilityHttp.body())
                        .contains("demo-sim", "app-a-sim", "app-b-sim", "worker.batch-check.target", "worker.any")
                        .doesNotContain("worker.country", "workerId");
            } else assertThat(directoryHttp.body()).isEqualTo("[]");
            assertThat(context.getBeansOfType(MessageTaskService.class)).hasSize(messages ? 1 : 0);
            assertThat(context.getBeansOfType(BatchCheckTaskService.class)).hasSize(preview ? 1 : 0);
            assertThat(context.getBeansOfType(WorkerPropertyProjection.class)).isEmpty();
            assertThat(context.getBean(com.xa.mass.server.worker.observation.WorkerGroupBindings.class).projections()).hasSize(preview ? 3 : 0);
            assertThat(context.getBeansOfType(javax.sql.DataSource.class)).isEmpty();
            assertThat(BatchCheckConfigurationFixture.saved(context) != null).isEqualTo(preview);
            assertThat(Path.of(storage.get("xa.test.batch-identity").toString())).doesNotExist();
            assertThat(Path.of(storage.get("xa.test.batch-identity") + ".lock")).doesNotExist();
            assertThat(context.getBeansOfType(com.xa.mass.workermatching.QualifiedCountryDefinition.class)).hasSize(preview ? 1 : 0);
            assertThat(context.getBeansOfType(com.xa.mass.server.project.ProjectDefinition.class)).hasSize(preview ? 3 : 0);
            assertThat(context.getBeansOfType(com.xa.mass.server.project.ProjectWorkerRequirements.class)).hasSize(preview ? 3 : 0);
            if (preview) {
                assertThat(context.getBean(com.xa.mass.server.project.ProjectAssemblyProperties.class).projects())
                        .isEmpty();
                assertThat(context.getBeansOfType(com.xa.mass.server.project.ProjectDefinition.class).values())
                        .extracting(com.xa.mass.server.project.ProjectDefinition::projectId).containsExactlyInAnyOrder("messages", "batch-checks", "chat");
                var chat = context.getBean(com.xa.mass.server.project.ProjectDirectory.class).require("chat");
                assertThat(chat.workerGroupIds()).containsExactly("chat-workers");
                var messageSupply = context.getBean(com.xa.mass.workermatching.QualifiedCountryDefinition.class);
                assertThat(messageSupply).isEqualTo(new com.xa.mass.workermatching.QualifiedCountryDefinition(
                        "messaging", "worker.messaging.available", "worker.messaging.phone", "messaging.enabled", "true", "country"));
                var matching = context.getBean(com.xa.mass.server.worker.observation.WorkerGroupBindings.class);
                for (String group : List.of("app-a-sim", "app-b-sim")) {
                    var definition = matching.targetPoolDefinitions().getFirst();
                    assertThat(definition.poolName()).isEqualTo("batch-check-target");
                    assertThat(definition.fixedWindow().limitsByGroup().get(group).windowMillis()).isEqualTo(60_000);
                    assertThat(definition.fixedWindow().limitsByGroup().get(group).maxCount()).isEqualTo(10);
                    assertThat(definition.cooldownUntilProperty()).isEqualTo("batchCheckCooldownUntil");
                    assertThat(matching.matchingGroups().get(group).functions()).contains("worker.batch-check.target", "worker.any");
                    assertThat(matching.matchingGroups().get(group).pools()).contains("batch-check-target", "any");
                }
                assertThat(context.getBean(BatchCheckTaskService.class).isRunning()).isTrue();
                var groups = context.getBean(WorkerResourceCatalog.class).getWorkerGroupDescriptors(List.of("app-a-sim", "app-b-sim"));
                assertThat(groups.values()).doesNotContainNull();
                assertThat(context.getBean(com.xa.mass.server.project.ProjectDirectory.class).require("batch-checks").workerGroupIds())
                        .containsExactly("app-a-sim", "app-b-sim", "demo-sim");
                assertThat(context.getBean(com.xa.mass.server.project.ProjectTaskQueryService.class).list(CALLER, "batch-checks", 100, null).tasks()).isEmpty();
            }
            assertThat(context.getBean(com.xa.mass.server.delivery.adapter.ServerWorkerDeliveryAdapterProperties.class)
                    .instances()).hasSize(preview ? 1 : 0);
            if (messages) assertThat(context.getBean(MessageTaskService.class).isRunning()).isTrue();
            var group = context.getBean(WorkerResourceCatalog.class).getWorkerGroupDescriptors(List.of("demo-sim")).get("demo-sim");
            if (messages) {
                assertThat(group).isNotNull();
                if (messages) assertThat(context.getBean(MessageTaskService.class).catalog().get("applications").toString())
                        .contains("workerGroupId=demo-sim");
                var tasks = context.getBean(com.xa.mass.server.project.ProjectTaskQueryService.class);
                assertThat(tasks.list(CALLER, "messages", 100, null).tasks()).isEmpty();
                for (String project : List.of("batch-checks", "messages")) {
                    var projectResponse = get(client, base, "/api/v1/projects/" + project);
                    assertThat(projectResponse.statusCode()).isEqualTo(200);
                    assertThat(projectResponse.body()).contains("workerGroupIds", "demo-sim").doesNotContain("managedTaskIds");
                    var listResponse = get(client, base, "/api/v1/projects/" + project + "/tasks?limit=1");
                    assertThat(listResponse.statusCode()).isEqualTo(200);
                    assertThat(listResponse.body()).contains("\"projectId\":\"" + project + "\"", "\"truncated\":false");
                    assertThat(listResponse.body()).contains("\"tasks\":[]");
                }
                var rpc = context.getBean(com.xa.mass.server.task.call.TaskRpcPreparationService.class);
                String id = rpc.ensureRawChannel(CALLER, new com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest(
                        "messages", "demo-sim", null, Map.of(), List.of())).taskId();
                assertThat(get(client, base, "/api/v1/projects/messages/tasks/" + id).statusCode()).isEqualTo(200);
                assertThat(get(client, base, "/api/v1/projects/batch-checks/tasks/" + id).statusCode()).isEqualTo(400);
            } else assertThat(group).isNull();
            assertThat(get(client, base, "/api/v1/sms/catalog").statusCode()).isEqualTo(404);
            assertThat(get(client, base, "/api/v1/messages/catalog").statusCode()).isEqualTo(messages ? 200 : 404);
            assertThat(get(client, base, "/api/v1/batch-checks/catalog").statusCode()).isEqualTo(preview ? 200 : 404);
            var config = get(client, base, "/api/v1/llm/configuration");
            assertThat(config.statusCode()).isEqualTo(preview ? 200 : 404);
            if (preview) {
                assertThat(config.body()).doesNotContain("builtInSupply");
                var detail = get(client, base, "/api/v1/llm/configuration?include=supply");
                assertThat(detail.statusCode()).isEqualTo(200);
                assertThat(detail.body()).contains("\"builtInSupply\":null");
                assertThat(detail.headers().firstValue("Cache-Control")).contains("no-store");
                for (String value : List.of("bad", "", "supply&include=supply"))
                    assertThat(get(client, base, "/api/v1/llm/configuration?include=" + value).statusCode()).isEqualTo(400);
                assertThat(config.body()).contains("\"providerAffinity\":" + chatReference)
                        .contains("worker.chat.model", "candidateCount", "\"maxActiveSessions\":64")
                        .doesNotContain("allowedUserIds")
                        .contains(chatReference ? "chat-model-target" : "preview-chat");
            }
            var chatCatalog = get(client, base, "/api/v1/llm/catalog");
            assertThat(chatCatalog.statusCode()).isEqualTo(preview ? 200 : 404);
            if (preview) {
                assertThat(get(client, base, "/actuator/health/readiness").statusCode()).isEqualTo(200);
                assertThat(context.getBean(com.xa.mass.server.project.ProjectTaskQueryService.class)
                        .list(CALLER, "chat", 100, null).tasks()).isEmpty();
                assertThat(com.xa.mass.workerdelivery.json.Jsons.parseObject(chatCatalog.body())).containsEntry("enabled", true)
                        .containsEntry("models", chatReference ? List.of("qwen3-0.6b", "qwen3-1.7b") : List.of("preview-chat"))
                        .containsEntry("defaultModel", chatReference ? "qwen3-0.6b" : "preview-chat");
            }
            String openapi = DocumentationDelivery.openApi(client, base, CALLER);
            assertThat(openapi).doesNotContain("/api/v1/sms/");
            assertThat(openapi.contains("/api/v1/messages/catalog")).isEqualTo(preview);
            assertThat(openapi.contains("/api/v1/batch-checks/catalog")).isEqualTo(preview);
            assertThat(openapi.contains("/api/v1/llm/v1/messages")).isEqualTo(preview);
            String index = currentPage(client, base, "/");
            DocumentationDelivery.verify(client, base);
            String llm = currentPage(client, base, "/llm/");
            assertThat(llm).contains("XA LLM", "/static/js/").isNotEqualTo(index);
            for (String page : List.of("/llm", "/llm/index.html", "/llm?view=chat", "/chat", "/chat/", "/llm/login", "/llm/guide", "/llm/keys",
                    "/llm/members", "/llm/agents", "/llm/customers", "/llm/usage", "/llm/playground",
                    "/llm/providers", "/llm/scheduling", "/llm/configuration")) {
                assertThat(currentPage(client, base, page)).as(page).isEqualTo(llm);
            }
            for (String page : List.of("/index.html", "/runtime/projects", "/runtime/tasks", "/runtime/workers",
                    "/storage/tasks", "/api-reference", "/reference/error-codes", "/messages", "/messages/",
                    "/messages/tasks/example", "/messages/tasks/example/", "/batch-checks", "/batch-checks/",
                    "/batch-checks/tasks/example", "/batch-checks/tasks/example/")) {
                assertThat(currentPage(client, base, page)).as(page).isEqualTo(index);
            }
            for (String path : List.of("/docs/", "/docs/doc/guide/first-task.html", "/reference/openapi.json")) {
                currentPage(client, base, path);
            }
            var assets = java.util.regex.Pattern.compile("(?:src|href)=\"(/static/(?:js|css)/[^\"?#]+)\"");
            for (String html : List.of(index, llm)) {
                var paths = assets.matcher(html).results().map(m -> m.group(1)).toList();
                assertThat(paths).anyMatch(p -> p.endsWith(".js")).anyMatch(p -> p.endsWith(".css"));
                for (String path : paths) {
                    var asset = get(client, base, path);
                    assertThat(asset.statusCode()).as(path).isEqualTo(200);
                    assertThat(asset.headers().firstValue("Cache-Control").orElse("")).as(path)
                            .contains("max-age=31536000", "immutable").doesNotContain("no-store");
                }
            }
            for (String unknown : List.of("/llm/unknown", "/chat/unknown", "/api/v1/llm/unknown", "/messages/unknown", "/messages/assets/missing.js", "/messages/campaigns/id/extra",
                    "/api/v1/messages/unknown", "/api/v1/sms/unknown", "/static/missing.js",
                    "/batch-checks/unknown", "/batch-checks/tasks/example/extra", "/batch-checks/assets/missing.js", "/api/v1/batch-checks/unknown"))
                assertThat(get(client, base, unknown).statusCode()).as(unknown).isEqualTo(404);
        } finally {
            if (!scope.matches("test_products_[0-9a-f]{32}")) throw new IllegalArgumentException("Unsafe scope");
            var client = RedisClient.create(redisUrl);
            try (var connection = client.connect()) {
                ScanCursor cursor = ScanCursor.INITIAL;
                do {
                    var page = connection.sync().scan(cursor, ScanArgs.Builder.matches("xa_mass:" + scope + ":*").limit(1000));
                    if (!page.getKeys().isEmpty()) connection.sync().unlink(page.getKeys().toArray(String[]::new));
                    cursor = page;
                } while (!cursor.isFinished());
            } finally { client.shutdown(Duration.ZERO, Duration.ofSeconds(3)); }
        }
    }

    private static String currentPage(HttpClient client, URI base, String path) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5))
                .header("If-Modified-Since", "Fri, 01 Feb 1980 00:00:00 GMT").build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path).isEqualTo(200);
        assertThat(response.headers().firstValue("Last-Modified")).as(path).isEmpty();
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).as(path).contains("no-store");
        assertThat(response.body()).as(path).isNotEmpty();
        return response.body();
    }

    private static HttpResponse<String> get(HttpClient client, URI base, String path) throws Exception {
        return client.send(TaskObservations.request(base, path, CALLER).timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
