package com.xa.mass.serverboot.openapi;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class OpenApiSnapshotTest {
    @Test
    void committedReferenceMatchesThePlatformAndChatAnnotations() throws Exception {
        String generated = OpenApiSnapshotExporter.snapshot();
        JsonNode paths = JsonMapper.builder().build().readTree(generated).path("paths");
        var catalog = paths.path("/api/v1/chat/catalog").path("get");
        var turn = paths.path("/api/v1/chat/turns/{turnId}");
        assertChatResponses(paths.path("/api/v1/chat/configuration").path("get"), Set.of("200", "401", "403"));
        assertChatResponses(catalog, Set.of("200", "401", "403"));
        assertChatResponses(turn.path("post"), Set.of("200", "400", "401", "403", "409", "429", "503"));
        assertChatResponses(turn.path("delete"), Set.of("204", "401", "403"));
        assertThat(catalog.at("/responses/200/content").path("*/*").path("schema").path("$ref").asText())
                .isEqualTo("#/components/schemas/Catalog");
        assertThat(turn.path("post").at("/responses/200/content").path("text/event-stream").path("schema").path("type").asText())
                .isEqualTo("string");
        assertThat(turn.path("delete").at("/responses/204").has("content")).isFalse();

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
