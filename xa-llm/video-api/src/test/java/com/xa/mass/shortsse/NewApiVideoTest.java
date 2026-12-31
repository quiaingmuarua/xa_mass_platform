package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class NewApiVideoTest {
    private static final String BASE = """
            {"model":"alias","content":[{"type":"text","text":"a 水面 alias"}%s]%s}
            """;
    private static final String FRAME = """
            ,{"type":"image_url","image_url":{"url":"https://media.example.org/%s.png"}%s}
            """;

    private Map<?,?> convert(String extra, String options, int limit) throws Exception {
        var request = new MockHttpServletRequest();
        request.setContent(BASE.formatted(extra, options).getBytes(StandardCharsets.UTF_8));
        var inputs = new MessageInputs(limit, limit);
        try (var admission = inputs.new Admission()) {
            var body = NewApiVideo.create(SeedanceProtocol.read(admission.read(request)), "actual", NewApiVideo.MODEL, admission);
            assertThat(inputs.used()).isEqualTo(body.getBytes(StandardCharsets.UTF_8).length + NewApiVideo.MODEL.length() - 6);
            return SeedanceProtocol.object(body);
        } finally { assertThat(inputs.used()).isZero(); }
    }

    @Test void onlyNestedSettingsControlTheUpstreamTierAndAudio() throws Exception {
        var body = convert("", ",\"resolution\":\"480p\",\"duration\":4,\"generate_audio\":false", 8192);
        assertThat(body.keySet().stream().map(Object::toString)).containsExactlyInAnyOrder("model","prompt","metadata");
        assertThat(body.get("prompt")).isEqualTo("a 水面 alias");
        assertThat(body.get("model")).isEqualTo("actual");
        assertThat(body.get("metadata")).isEqualTo(Map.of("content",List.of(Map.of("type","text","text",body.get("prompt"))),
                "ratio","16:9","generate_audio",false,"duration",4,"resolution","480p","watermark",false));
        assertThatThrownBy(() -> convert("", "", 146)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(413));
    }

    @Test void preservesFrameRolesAndRejectsLossyChanges() throws Exception {
        String single = FRAME.formatted("a","");
        String first = FRAME.formatted("a",",\"role\":\"first_frame\"");
        String last = FRAME.formatted("b",",\"role\":\"last_frame\"");
        for (String frames : List.of(first, single, last + first)) {
            var fields = (Map<?,?>) convert(frames, "", 8192).get("metadata");
            assertThat(fields.get("resolution")).isEqualTo("720p");
            var parts = (List<?>) fields.get("content");
            assertThat(parts.get(1)).isEqualTo(Map.of("type","image_url","role","first_frame",
                    "image_url",Map.of("url","https://media.example.org/a.png")));
            if (frames.contains("last_frame"))
                assertThat(parts.get(2)).isEqualTo(Map.of("type","image_url","role","last_frame",
                        "image_url",Map.of("url","https://media.example.org/b.png")));
        }
        for (var frames : List.of(single + last, last, first + first, first.replace("first_frame","reference_image"),
                single.replace("https://media.example.org/a.png","data:image/jpeg;base64,YQ=="),
                ",{\"type\":\"text\",\"text\":\"second\"}"))
            assertThatThrownBy(() -> convert(frames, "", 8192)).isInstanceOf(Failure.class);
        for (var opt : List.of("\"duration\":5","\"duration\":4.0","\"resolution\":\"1080p\"",
                "\"generate_audio\":true","\"seed\":0","\"watermark\":true","\"ratio\":\"1:1\""))
            assertThatThrownBy(() -> convert("", "," + opt, 8192)).isInstanceOfSatisfying(Failure.class,
                    e -> assertThat(e.reason).isEqualTo("unsupported_video_option"));
    }

    @Test void exactWrapperIdentityControlsStateAndOnlyWhitelistedReceiptFieldsSurvive() {
        String data = """
                {"code":"success","data":{"id":9,"task_id":"local","status":"SUCCESS",
                  "result_url":"https://media.example.com/movie.mp4?signed=private","properties":{"input":"hidden"},
                  "data":{"id":"foreign","resolution":"480p","duration":4,"generate_audio":false,
                     "usage":{"completion_tokens":0,"total_tokens":25},"metadata":{"usage":{"total_tokens":18}}}}}
                """;
        assertThat(NewApiVideo.result(data, "foreign")).isNull();
        assertThat(NewApiVideo.result(data.replace("SUCCESS","UNKNOWN"), "local")).isNull();
        var pending = NewApiVideo.result(data.replace("SUCCESS","IN_PROGRESS").replace("\"id\":9","\"completed_at\":9"), "local");
        assertThat(pending.state()).isEqualTo("running");
        assertThat(pending.links()).isEmpty();
        var ok = NewApiVideo.result(data,"local");
        assertThat(ok.state()).isEqualTo("succeeded");
        assertThat(ok.details()).isEqualTo(Map.of("duration",4,"generate_audio",false,"resolution","480p"));
        assertThat(ok.completion()).isNull();
        assertThat(ok.total()).isEqualTo(18);
        assertThat(ok.links()).containsOnlyKeys("video_url");
        assertThat(ok.toString()).doesNotContain("signed","private","hidden");
        var proxy = NewApiVideo.result(data.replace("movie.mp4?signed=private","v1/videos/local/content")
                .replace("metadata","other"),"local");
        assertThat(proxy.links()).isEmpty();
        assertThat(proxy.completion()).isZero();
        assertThat(proxy.total()).isEqualTo(25);
        assertThatThrownBy(() -> NewApiVideo.accepted("{\"id\":\"one\",\"task_id\":\"two\"}")).isInstanceOf(Failure.class);
    }
}
