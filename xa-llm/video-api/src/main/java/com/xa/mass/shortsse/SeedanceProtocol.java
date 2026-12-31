package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import com.xa.mass.worker.javase.MessagesModelToken;
import com.xa.mass.worker.javase.SupplyDefinitions.ApiProvider;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Native Ark wire data. The durable projection is an explicit allow-list, including for successful calls. */
final class SeedanceProtocol {
    private SeedanceProtocol() {}
    static final Set<String> STATES = Set.of("queued", "running", "succeeded", "failed", "expired", "cancelled");
    static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    record Input(String model, String raw, int bytes, Map<?, ?> fields) {
        Map<String, Object> details() {
            return SeedanceProtocol.details(fields, false);
        }

        String resolve(String actual, ApiProvider provider, MessageInputs.Admission admission) {
            if (Boolean.TRUE.equals(fields.get("draft")) && !provider.supportsVideoDraft(actual))
                throw new Failure(400, "video_draft_unsupported");
            // The Ark SDK writes unset options (including callback_url) as null.
            // Some relay routes validate the presence of the key, even for a null value.
            if (provider.doubaoVideo() && fields.containsValue(null)) {
                var clean = new LinkedHashMap<String, Object>();
                fields.forEach((k, v) -> { if (v != null) clean.put((String) k, v); });
                clean.put("model", actual);
                byte[] encoded = JSON.writeValueAsBytes(clean);
                admission.resize(encoded.length);
                return new String(encoded, StandardCharsets.UTF_8);
            }
            if (model.equals(actual)) return raw;
            var token = MessagesModelToken.read(raw);
            admission.resize(bytes + token.byteDelta(actual));
            return token.replace(raw, actual);
        }

        @Override public String toString() { return "VideoInput[redacted]"; }
    }
    record Status(String state, long created, long updated, Map<String, Object> details, Long completion,
                  Long total, String error, Map<String,String> links) {
        @Override public String toString() { return "VideoStatus[" + state + "]"; }
    }

    private static final Set<String> OPTIONS = Set.of("model", "content", "safety_identifier", "return_last_frame",
            "service_tier", "execution_expires_after", "priority", "generate_audio", "camera_fixed", "watermark",
            "seed", "resolution", "ratio", "duration", "frames", "tools", "output_format", "omni_reference_task_type");

    static Input read(byte[] bytes) {
        try {
            String raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var data = JSON.readValue(raw, Map.class);
            if (data == null || !(data.get("model") instanceof String model) || !MessagesModelToken.validName(model)
                    || !(data.get("content") instanceof List<?> content) || content.isEmpty() || content.size() > 64)
                throw invalid();
            for (Object name : data.keySet()) {
                Object value = data.get(name);
                if (value == null) continue;
                if ("draft".equals(name)) {
                    if (!(value instanceof Boolean enabled)) throw invalid();
                    if (enabled && !"480p".equals(data.get("resolution")))
                        throw new Failure(400, "video_draft_unsupported");
                    continue;
                }
                if (!OPTIONS.contains(name)) throw new Failure(400, "unsupported_video_option");
                if ("tools".equals(name)) {
                    if (!(value instanceof List<?> tools) || tools.stream().anyMatch(tool ->
                            !(tool instanceof Map<?,?> t) || !t.keySet().equals(Set.of("type"))
                                    || !(t.get("type") instanceof String))) throw invalid();
                } else if (!"content".equals(name) && (value instanceof Map || value instanceof List)) throw invalid();
            }
            for (var item : content) {
                if (!(item instanceof Map<?,?> part) || !(part.get("type") instanceof String type)) throw invalid();
                if ("text".equals(type)) {
                    if (!(part.get("text") instanceof String text) || text.isBlank()
                            || !part.keySet().equals(Set.of("type","text"))) throw invalid();
                } else {
                    if (!Set.of("image_url", "video_url", "audio_url").contains(type)
                            || !Set.of("type", "role", type).containsAll(part.keySet())
                            || part.get("role") != null && !(part.get("role") instanceof String)
                            || !(part.get(type) instanceof Map<?,?> media) || !media.keySet().equals(Set.of("url"))
                            || !(media.get("url") instanceof String url)) throw invalid();
                    int comma = url.indexOf(',');
                    if (url.startsWith("data:")) {
                        if (comma < 1 || comma > 96 || comma + 1 >= url.length()
                                || !url.substring(0,comma).matches("data:" + type.split("_")[0] + "/[A-Za-z0-9.+-]+;base64"))
                            throw invalid();
                    } else if (!https(url)) throw invalid();
                }
            }
            return new Input(model, raw, bytes.length, data);
        } catch (JacksonException | java.nio.charset.CharacterCodingException error) {
            throw invalid();
        }
    }

    private static Failure invalid() { return new Failure(400, "invalid_video_request"); }

    private static boolean https(String url) {
        if (url.length() > 16384) return false;
        try {
            URI uri = URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getFragment() == null;
        } catch (IllegalArgumentException e) { return false; }
    }

    // Neither caller nor provider may smuggle text, file references or signed URLs through a detail field.
    private static Map<String,Object> details(Map<?,?> input, boolean reported) {
        var fields = new LinkedHashMap<String,Object>();
        for (var name : List.of("duration", "frames", "framespersecond", "seed", "execution_expires_after", "priority")) {
            Object n = input.get(name);
            if (n instanceof Integer || n instanceof Long) fields.put(name, n);
        }
        for (var name : List.of("generate_audio", "camera_fixed", "watermark", "return_last_frame"))
            if (input.get(name) instanceof Boolean b) fields.put(name, b);
        // Only a supplier receipt can confirm that an output is a draft.
        if (reported && input.get("draft") instanceof Boolean draft) fields.put("draft", draft);
        if (input.get("ratio") instanceof String r && r.matches("[0-9]{1,4}:[0-9]{1,4}|adaptive"))
            fields.put("ratio", r);
        if (input.get("resolution") instanceof String r && r.matches("[0-9]{2,5}[pP]|[1248][kK]"))
            fields.put("resolution", r);
        if (input.get("service_tier") instanceof String t && t.matches("default|flex|standard"))
            fields.put("service_tier", t);
        return Map.copyOf(fields);
    }

    static String accepted(String body) {
        if (!(object(body).get("id") instanceof String id) || !id.matches("[a-zA-Z0-9_-]{1,160}"))
            throw new Failure(502, "video_response");
        return id;
    }

    private static Map<?,?> object(String body) {
        try {
            var map = JSON.readValue(body, Map.class);
            if (map != null) return map;
        } catch (JacksonException ignored) { /* malformed upstream */ }
        throw new Failure(502, "video_response");
    }

    /** Missing and ambiguous identities need a separate, exact read. Never assume list order or ownership. */
    static Map<String, Status> results(String body, boolean batch, Set<String> expected,
                                       java.util.function.IntConsumer ignored) {
        var data = object(body);
        var rows = batch ? data.get("items") : List.of(data);
        if (!(rows instanceof List<?> items)) throw new Failure(502, "video_response");
        var results = new HashMap<String,Status>();
        var seen = new HashSet<String>();
        for (var row : items) {
            if (!(row instanceof Map<?,?> fields) || !(fields.get("id") instanceof String id) || !expected.contains(id))
                continue;
            if (!seen.add(id)) { results.remove(id); continue; }
            if (!(fields.get("status") instanceof String state) || !STATES.contains(state)) continue;
            var links = new HashMap<String,String>();
            if (state.equals("succeeded") && fields.get("content") instanceof Map<?,?> content) {
                for (var name : List.of("video_url", "last_frame_url", "file_url"))
                    if (content.get(name) instanceof String value && https(value)) links.put(name, value);
            }
            var usage = fields.get("usage") instanceof Map<?,?> u ? u : Map.of();
            Long created = integer(fields.get("created_at")), updated = integer(fields.get("updated_at"));
            String error = "failed".equals(state) ? "video_generation_failed" : null;
            if (error != null && fields.get("error") instanceof Map<?,?> err && err.get("code") instanceof String code) {
                if (code.startsWith("ContentRisk") || code.contains("SensitiveContent")) error = "video_content_rejected";
                else if (code.startsWith("InvalidParameter")) error = "video_parameter_rejected";
            }
            results.put(id, new Status(state, created == null ? 0 : created, updated == null ? 0 : updated,
                    details(fields, true), integer(usage.get("completion_tokens")), integer(usage.get("total_tokens")),
                    error, Map.copyOf(links)));
        }
        // Retain only a count. A foreign task ID or link must never become diagnostic content.
        if (items.size() != results.size()) ignored.accept(items.size() - results.size());
        return results;
    }

    private static Long integer(Object value) {
        if (!(value instanceof Integer || value instanceof Long)) return null;
        long n = ((Number) value).longValue();
        return n < 0 ? null : n;
    }
}
