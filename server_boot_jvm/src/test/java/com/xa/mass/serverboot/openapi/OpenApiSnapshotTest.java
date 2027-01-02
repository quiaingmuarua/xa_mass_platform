package com.xa.mass.serverboot.openapi;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class OpenApiSnapshotTest {
    @Test
    void committedReferenceMatchesThePlatformAndChatAnnotations() throws Exception {
        String generated = OpenApiSnapshotExporter.snapshot();
        JsonNode reference = JsonMapper.builder().build().readTree(generated);
        JsonNode paths = reference.path("paths");
        assertThat(reference.at("/components/schemas/SupplySummary/type").valueStream()
                .map(JsonNode::asText).toList()).containsExactlyInAnyOrder("object", "null");
        for (String suffix : java.util.List.of("", "/observe"))
            assertThat(paths.path("/api/v1/llm/supply/cooldowns" + suffix).has("post")).isTrue();
        assertThat(reference.at("/components/schemas/LlmCooldownView/properties").propertyNames())
                .contains("matched", "cooling", "selection", "protection");
        assertThat(reference.at("/components/schemas/LlmCooldownProtection/properties").propertyNames())
                .contains("status", "targetCapacity", "quota", "unconfirmed").doesNotContain("quotaFile", "providerUserId");
        assertThat(reference.at("/components/schemas/LlmCooldownProtection/properties").propertyNames())
                .contains("mode", "source", "queryStatus", "thresholds");
        assertThat(reference.at("/components/schemas/QuotaSettings/properties").propertyNames())
                .containsExactlyInAnyOrder("mode", "referenceBalance", "currency", "source", "accountWindows");
        assertThat(reference.at("/components/schemas/LlmCooldownProtection/properties").has("magpie")).isTrue();
        assertThat(reference.at("/components/schemas/LlmMagpieDetails/properties").propertyNames())
                .contains("candidates", "readAt", "other").doesNotContain("pin", "user", "apiKey");
        var magpieDiscovery = paths.path("/api/v1/llm/supply/magpie/discover");
        assertThat(magpieDiscovery.has("post")).isTrue();
        assertThat(magpieDiscovery.has("get")).isFalse();
        assertThat(magpieDiscovery.path("post").path("responses").has("502")).isTrue();
        var refill = paths.path("/api/v1/pools/{poolName}/worker-groups/{workerGroupId}/refill-policy");
        assertThat(refill.propertyNames()).containsExactlyInAnyOrder("get", "put");
        assertThat(reference.at("/components/schemas/PoolRefillView/properties").propertyNames())
                .contains("policy", "active", "observedRevision", "otherDemand", "effectiveDemand", "coverage");
        assertThat(reference.at("/components/schemas/PoolRefillPolicy/properties").propertyNames())
                .containsExactlyInAnyOrder("revision", "enabled", "sharedCount", "targets");
        var managed = paths.path("/api/v1/llm/supply/instances").path("post");
        assertThat(managed.path("responses").propertyNames()).contains("201", "400", "401", "403", "404", "409", "503");
        for (var input : List.of("CreateInstance", "ConfigureInstance"))
            assertThat(reference.at("/components/schemas/" + input + "/properties/apiKey/writeOnly").asBoolean()).isTrue();
        assertThat(reference.at("/components/schemas/Instance/properties").propertyNames())
                .contains("enabled", "installedWorkers", "credentialConfigured").doesNotContain("apiKey", "endpoint");
        var catalog = paths.path("/api/v1/llm/catalog").path("get");
        var members = paths.path("/api/v1/llm/members").path("post");
        assertThat(members.path("responses").propertyNames()).contains("201","400","401","403","404","409","503");
        assertThat(members.at("/requestBody/content/application~1json/schema/$ref").asText())
                .isEqualTo("#/components/schemas/NewMember");
        assertThat(reference.at("/components/schemas/NewMember/properties").has("agentId")).isTrue();
        assertThat(paths.path("/api/v1/llm/agents").propertyNames()).containsExactly("get");
        assertThat(paths.path("/api/v1/llm/agents/{id}/offers").propertyNames()).containsExactlyInAnyOrder("get","post");
        for (var action : List.of("request","status","confirm","claim"))
            assertThat(paths.path("/api/v1/projects/{projectId}/enrollments/"+action).propertyNames()).containsExactly("post");
        for (var action : List.of("name","access-key","disable"))
            assertThat(paths.has("/api/v1/llm/agents/{id}/"+action)).isFalse();
        for (var action : List.of("","/statistics","/history","/export"))
            assertThat(paths.path("/api/v1/llm/customers"+action).propertyNames()).containsExactly("get");
        assertThat(paths.path("/api/v1/llm/customers/export").at("/get/responses/200/content/text~1csv/schema/format").asText())
                .isEqualTo("binary");
        assertThat(reference.at("/components/schemas/Detail/properties").propertyNames()).containsExactlyInAnyOrder(
                "userId","displayName","model","finishedAt","outcome","input","output","cacheRead","cacheWrite",
                "consumptionPricing","consumptionPoints","debitedPoints","debitStatus","service","videoTokens");
        assertThat(reference.at("/components/schemas/CustomerServices/properties").propertyNames())
                .containsExactlyInAnyOrder("messageConsumptionPoints","messageDebitedPoints","videoConsumptionPoints",
                        "videoDebitedPoints","videoTasks","videoTokens","videoUnpriced");
        assertThat(reference.at("/components/schemas/Balance/properties").propertyNames())
                .contains("availablePoints","heldPoints","reservedPoints","settledPoints","pendingPoints");
        assertThat(paths.path("/api/v1/llm/credits").has("get")).isTrue();
        assertThat(paths.path("/api/v1/credits/accounts/{userId}/adjustments").propertyNames())
                .containsExactlyInAnyOrder("get","post");
        var discovery = paths.path("/api/v1/llm/v1/models").path("get");
        assertThat(discovery.path("responses").propertyNames()).containsExactlyInAnyOrder("200", "400", "401", "403", "503");
        assertThat(discovery.at("/responses/200/content/*~1*/schema/$ref").asText())
                .isEqualTo("#/components/schemas/ModelPage");
        assertThat(paths.path("/api/v1/llm/consumption/groups").propertyNames()).contains("get", "post");
        assertThat(paths.path("/api/v1/llm/consumption/groups/review").has("post")).isTrue();
        assertThat(paths.has("/api/v1/llm/consumption/grants/{userId}")).isFalse();
        assertThat(paths.path("/api/v1/llm/supply/hosts").has("get")).isTrue();
        assertThat(paths.path("/api/v1/llm/supply/hosts/observe").has("post")).isTrue();
        assertThat(paths.path("/api/v1/llm/supply/hosts/instances").has("post")).isTrue();
        assertThat(reference.at("/components/schemas/MeteringRoute/properties").propertyNames())
                .contains("model","channel","streaming","status","reason","remainingMs","reasons","priceRevision")
                .doesNotContain("workerId","taskId","userId","keyId");
        assertThat(reference.at("/components/schemas/SettlementHealth/properties").propertyNames())
                .contains("reason","inFlight","waiting","maxOutstanding","maxWaitMs");
        assertThat(paths.path("/api/v1/llm/keys").propertyNames()).contains("get", "post");
        for (var action : List.of("enabled", "reset"))
            assertThat(paths.path("/api/v1/llm/keys/{keyId}/" + action).has("post")).isTrue();
        assertThat(reference.at("/components/schemas/KeyAccess/properties/spend/$ref").asText())
                .isEqualTo("#/components/schemas/KeySpendView");
        assertThat(reference.at("/components/schemas/KeySpendView/properties").propertyNames())
                .containsExactlyInAnyOrder("trackingSince","reportingDay","reportingZone","dailyPoints",
                        "totalPoints","reservedPoints","activeCalls","lastUsedAt","available");
        for (var endpoint : List.of("v1/messages","desktop/{modelProvider}/v1/messages","v1/responses"))
            assertThat(paths.path("/api/v1/llm/" + endpoint).at("/post/responses").propertyNames())
                    .contains("402", "403", "429", "503");
        assertThat(paths.has("/api/v1/llm/playground/messages")).isFalse();
        for (var endpoint : List.of("messages","responses"))
            assertThat(paths.path("/api/v1/llm/v1/"+endpoint).path("post").path("parameters"))
                    .extracting(node -> node.path("name").asString())
                    .contains("X-XA-Expected-Key-Id","X-XA-Expected-Channel","X-XA-Expected-Authorization");
        assertThat(reference.at("/components/schemas/PersonalKey/properties").propertyNames())
                .contains("keyId", "revision", "assignments", "unavailable").doesNotContain("hash", "token", "endpoint");
        assertThat(paths.path("/api/v1/llm/members/groups").has("get")).isTrue();
        assertThat(paths.path("/api/v1/llm/supply/definitions/channels/review").has("post")).isTrue();
        assertThat(paths.path("/api/v1/llm/desktop/{modelProvider}/v1/models").has("get")).isTrue();
        assertThat(paths.path("/api/v1/llm/desktop/{modelProvider}/v1/messages").path("post")
                .at("/responses/200/content/text~1event-stream/schema/type").asText()).isEqualTo("string");
        assertThat(paths.path("/api/v1/llm/keys/{keyId}/revoke").path("post").path("responses").has("204")).isTrue();
        assertThat(paths.path("/api/v1/llm/supply/definitions/desktop/{modelProvider}").has("post")).isTrue();
        var turn = paths.path("/api/v1/llm/v1/messages");
        assertChatResponses(paths.path("/api/v1/llm/configuration").path("get"), Set.of("200", "400", "401", "403"));
        var video = "/api/v1/llm/ark/v3/contents/generations/tasks";
        assertThat(paths.path(video).propertyNames()).contains("get", "post");
        assertThat(paths.path(video + "/{id}").propertyNames()).contains("get", "delete");
        assertThat(paths.path(video).path("post").path("security").toString()).doesNotContain("browserSession");
        assertThat(paths.path(video).path("post").at("/parameters/0/name").asText()).isEqualTo("Idempotency-Key");
        var videos="/api/v1/llm/usage/videos";
        for(var read:List.of("","/prices","/{id}","/{id}/media"))
            assertThat(paths.path(videos+read).propertyNames()).containsExactly("get");
        for(var write:List.of("/quote","/{id}/recheck","/{id}/waive"))
            assertThat(paths.path(videos+write).propertyNames()).containsExactly("post");
        assertThat(paths.path(videos+"/quote").at("/post/parameters/0/name").asText()).isEqualTo("X-XA-Consumption-Key-Id");
        assertThat(reference.at("/components/schemas/WaiveInput/properties").propertyNames())
                .containsExactlyInAnyOrder("requestId","reason");
        assertThat(reference.at("/components/schemas/VideoRow/properties").propertyNames())
                .contains("quote","receipt","billing","review","lateEvidence","submittedAt")
                .doesNotContain("content","upstreamId","prompt","apiKey","requestDigest","links");
        var usage = paths.path("/api/v1/llm/usage").path("get");
        assertChatResponses(usage, Set.of("200", "400", "401", "403"));
        assertThat(usage.path("parameters").valueStream().map(x -> x.path("name").asText()).toList())
                .containsExactlyInAnyOrder("scope", "view", "model", "outcome", "messageId", "consumptionKeyId", "apiProvider", "entrypoint", "cursor", "limit");
        assertChatResponses(catalog, Set.of("200", "401", "403"));
        assertThat(paths.has("/api/v1/chat/turns/{turnId}")).isFalse();
        assertThat(catalog.at("/responses/200/content").path("*/*").path("schema").path("$ref").asText())
                .isEqualTo("#/components/schemas/Catalog");
        assertThat(turn.path("post").at("/responses/200/content").path("text/event-stream").path("schema").path("type").asText())
                .isEqualTo("string");

        Path snapshot = Path.of(System.getProperty("xa.mass.repository.root"))
                .resolve("frontend/public/reference/openapi.json");
        assertThat(snapshot).exists();
        assertThat(Files.readString(snapshot))
                .as("Rebuild the API reference with :server_jvm:exportOpenApiSnapshot")
                .isEqualTo(generated);
    }

    private static void assertChatResponses(JsonNode operation, Set<String> codes) {
        assertThat(operation.path("tags").valueStream().map(JsonNode::asText).toList()).containsExactly("Tasks");
        JsonNode responses = operation.path("responses");
        assertThat(responses.propertyNames()).containsExactlyInAnyOrderElementsOf(codes);
        for (String code : codes) {
            if (code.startsWith("2")) continue;
            String schema = Set.of("409", "429").contains(code) ? "AdmissionError" : "ApiErrorResponse";
            assertThat(responses.path(code).path("content").path("application/json").path("schema").path("$ref").asText())
                    .isEqualTo("#/components/schemas/" + schema);
        }
    }
}
