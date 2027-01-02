package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.SupplyDefinitions.ApiProvider;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SeedanceProtocolTest {
    private static final String DRAFT_MODEL = "doubao-seedance-2-5-260628";
    private static ApiProvider provider(String prefix, String upstream) {
        return new ApiProvider("Video", Map.of("seedance", new com.xa.mass.worker.javase.ApiProviderConfig.Route(
                "fixed", java.net.URI.create("https://video.example.org" + prefix + "/api/v3/contents/generations/tasks"),
                "bearer", Map.of("real", upstream))), 1);
    }

    private SeedanceProtocol.Input read(String raw) {
        return SeedanceProtocol.read(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Test void expandedAliasMustFitTheOriginalInputBudgetBeforeTakingAWorker() throws Exception {
        String raw = """
            {"model":"s","content":[{"type":"text","text":"模型 s, keep me intact"}]}
            """;
        byte[] body = raw.getBytes(StandardCharsets.UTF_8);
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setContent(body);
        var inputs = new MessageInputs(body.length + 3, body.length + 3);
        try (var admission = inputs.new Admission()) {
            var input = SeedanceProtocol.read(admission.read(request));
            var ark = provider("", DRAFT_MODEL);
            assertThat(input.resolve("s", ark, admission)).isSameAs(input.raw());
            assertThatThrownBy(() -> input.resolve("longer", ark, admission))
                    .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode().value()).isEqualTo(413));
            assertThat(inputs.used()).isEqualTo(body.length);
            assertThat(input.resolve("real", ark, admission)).isEqualTo(raw.replace("\"s\"", "\"real\""));
            assertThat(inputs.used()).isEqualTo(body.length + 3);
        }
        assertThat(inputs.used()).isZero();
    }

    @Test void onlyTheRelayDropsUnsetSdkOptionsAndRecountsTheResolvedBody() throws Exception {
        String raw = """
            {"model":"s","content":[{"type":"text","text":"中文 null s"}],
             "callback_url":null,"service_tier":null,"draft":null,"watermark":false,"seed":0,
             "generate_audio":false,"return_last_frame":true}
            """;
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setContent(raw.getBytes(StandardCharsets.UTF_8));
        var inputs = new MessageInputs(4096, 4096);
        try (var admission = inputs.new Admission()) {
            var input = SeedanceProtocol.read(admission.read(request));
            assertThat(input.resolve("s", provider("", DRAFT_MODEL), admission)).isEqualTo(raw);
            String body = input.resolve("real", provider("/doubao", DRAFT_MODEL), admission);
            assertThat(inputs.used()).isEqualTo(body.getBytes(StandardCharsets.UTF_8).length);
            var expected = Map.of("model", "real", "content", java.util.List.of(Map.of("type","text","text","中文 null s")),
                    "watermark", false, "seed", 0, "generate_audio", false, "return_last_frame", true);
            assertThat((Object)SeedanceProtocol.JSON.readValue(body, Map.class)).isEqualTo(expected);
            assertThat(input.toString()).doesNotContain("中文");
        }
        assertThat(inputs.used()).isZero();
    }

    @Test void draftIsBoundToTheMappedModelAndConfirmedOnlyByTheReceipt() {
        String raw = """
            {"model":"alias","content":[{"type":"text","text":"example"}],"resolution":"480p","draft":true}
            """;
        var input = read(raw);
        try (var admission = new MessageInputs(4096, 4096).new Admission()) {
            for (var wrong : java.util.List.of(provider("", DRAFT_MODEL),
                    provider("/doubao", "doubao-seedance-2-5-flash-261115"), provider("/doubao", "fast")))
                assertThatThrownBy(() -> input.resolve("real", wrong, admission))
                        .isInstanceOfSatisfying(Failure.class, e -> assertThat(e.reason).isEqualTo("video_draft_unsupported"));
            assertThat(input.resolve("real", provider("/doubao", DRAFT_MODEL), admission))
                    .isEqualTo(raw.replace("alias","real"));
        }
        assertThat(input.details()).doesNotContainKey("draft");
        assertThatThrownBy(() -> read(raw.replace("480p", "1080p"))).isInstanceOf(Failure.class);
        assertThatThrownBy(() -> read(raw.replace("true", "\"true\""))).isInstanceOf(Failure.class);
        assertThatThrownBy(() -> read("""
            {"model":"alias","content":[{"type":"draft_task","draft_task":{"id":"foreign"}}],"resolution":"1080p"}
            """)).isInstanceOf(Failure.class);
        var result = SeedanceProtocol.results("""
            {"id":"sample","status":"succeeded","draft":true,"draft_task_id":"private","resolution":"480p",
             "content":{"last_frame_url":"https://assets.example.org/frame.jpg"}}
            """, false, Set.of("sample"), ignored -> {}).get("sample");
        assertThat(result.details()).isEqualTo(Map.of("draft", true, "resolution", "480p"));
        assertThat(result.links()).containsOnlyKeys("last_frame_url");
    }

    @Test void preservesNativeMediaAndParametersButOnlyStoresRecognizedGenerationFacts() {
        String raw = """
            {"model":"sample","content":[{"type":"text","text":"my prompt"},
            {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,YQ=="},"role":"first_frame"},
            {"type":"image_url","image_url":{"url":"https://example.com/end"},"role":"last_frame"},
            {"type":"video_url","video_url":{"url":"https://example.com/movie"},"role":"reference_video"},
            {"type":"audio_url","audio_url":{"url":"https://example.com/audio"},"role":"reference_audio"}],
            "duration":5,"generate_audio":false,"ratio":"16:9","callback_url":null,"resolution":"480p",
            "tools":[{"type":"web_search"}],"safety_identifier":"private"}
            """;
        var request = read(raw);
        assertThat(request.raw()).isEqualTo(raw);
        assertThat(request.toString()).doesNotContain("prompt","private");
        assertThat(request.details()).isEqualTo(Map.of("duration",5,"generate_audio",false,"ratio","16:9","resolution","480p"));
    }

    @Test void failsClosedOnAmbiguousOrCrossAccountReferences() {
        String text = "{\"model\":\"m\",\"content\":[{\"type\":\"text\",\"text\":\"p\"}]";
        for (String end : new String[]{",\"callback_url\":\"https://example.com\"}",",\"model\":\"n\"}",
                ",\"draft_task\":{\"id\":\"foreign\"}}",",\"draft\":true}",",\"input_id\":\"foreign\"}", "} {}"})
            assertThatThrownBy(() -> read(text+end)).isInstanceOf(Failure.class);
        for (String media : new String[]{"asset://outside", "http://localhost/demo", "data:video/mp4;base64,YQ==",
                "https://key@demo.org/test", "javascript:bad"})
            assertThatThrownBy(() -> read("""
                {"model":"m","content":[{"type":"image_url","image_url":{"url":"%s"}}]}
                """.formatted(media))).isInstanceOf(Failure.class);
        assertThatThrownBy(() -> SeedanceProtocol.accepted("{\"id\":\"../foreign\"}")).isInstanceOf(Failure.class);
    }

    @Test void batchMustMatchExactUnambiguousIdentitiesAndProjectOnlySafeFacts() {
        var incoming = """
            {"total":4,"items":[{"id":"unrelated","status":"succeeded"},
            {"id":"x","status":"succeeded","content":{"video_url":"https://example.com/movie?signed=one",
            "file_url":"file:///bad"},"ratio":"secret","resolution":"private","prompt":"secret",
            "usage":{"completion_tokens":0,"total_tokens":200}},
            {"id":"y","status":"running"},{"id":"y","status":"failed"}]}
            """;
        var ignored = new java.util.concurrent.atomic.AtomicInteger();
        var rows = SeedanceProtocol.results(incoming,true,Set.of("x","y","z"),ignored::addAndGet);
        assertThat(ignored.get()).isEqualTo(3);
        assertThat(rows).containsOnlyKeys("x");
        assertThat(rows.get("x").links()).containsOnlyKeys("video_url");
        assertThat(rows.get("x").details()).isEmpty();
        assertThat(rows.get("x").completion()).isZero();
        assertThat(rows.get("x").total()).isEqualTo(200);
        assertThat(rows.get("x").toString()).doesNotContain("signed","secret");
        assertThat(SeedanceProtocol.results("""
            {"id":"y","status":"failed","error":{"code":"Secret","message":"customer text"}}
            """,false,Set.of("y"),ignored::addAndGet).get("y").error()).isEqualTo("video_generation_failed");
    }
}
