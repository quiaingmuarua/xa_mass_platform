package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SeedanceProtocolTest {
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
            assertThat(input.resolve("s", admission)).isSameAs(input.raw());
            assertThatThrownBy(() -> input.resolve("longer", admission))
                    .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode().value()).isEqualTo(413));
            assertThat(inputs.used()).isEqualTo(body.length);
            assertThat(input.resolve("real", admission)).isEqualTo(raw.replace("\"s\"", "\"real\""));
            assertThat(inputs.used()).isEqualTo(body.length + 3);
        }
        assertThat(inputs.used()).isZero();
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
