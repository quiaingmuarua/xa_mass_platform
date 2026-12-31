package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import static com.xa.mass.shortsse.SeedanceProtocol.*;

/** Seedance on New API's video/generations route. No credentials or free-form upstream properties in results. */
public final class NewApiVideo {
    private NewApiVideo() {}
    public static final String MODEL = "doubao-seedance-2-0-fast-260128";
    public record VideoOptions(int duration, String ratio, List<String> resolutions, List<String> frameResolutions,
                          boolean generateAudio, boolean watermark) {}
    public static final VideoOptions OPTIONS = new VideoOptions(4, "16:9", List.of("720p", "480p"), List.of("720p"), false, false);
    private static final Set<String> FIELDS = Set.of("model","content","duration","ratio","resolution","generate_audio","watermark");

    private static Failure unsupported() { return new Failure(400, "unsupported_video_option"); }

    static String create(Input input, String actual, String upstream, MessageInputs.Admission admission) {
        var fields = input.fields();
        fields.forEach((k,v) -> {
            if (v != null && !FIELDS.contains(k) && !("draft".equals(k) && Boolean.FALSE.equals(v))) throw unsupported();
        });
        if (!MODEL.equals(upstream)) throw unsupported();
        String prompt = null;
        String first = null, last = null;
        boolean implicit = false;
        for (var child : (List<?>) fields.get("content")) {
            var part = (Map<?,?>) child; // Shape and URL were checked once by SeedanceProtocol.read.
            switch ((String) part.get("type")) {
                case "text" -> {
                    if (prompt != null) throw unsupported();
                    prompt = (String) part.get("text");
                }
                case "image_url" -> {
                    String url = (String) ((Map<?,?>) part.get("image_url")).get("url");
                    if (url.startsWith("data:")) throw unsupported();
                    var role = part.get("role");
                    if (first == null && (role == null || "first_frame".equals(role))) {
                        first = url;
                        implicit = role == null;
                    } else if (last == null && "last_frame".equals(role)) last = url;
                    else throw unsupported();
                }
                default -> throw unsupported();
            }
        }
        if (prompt == null || last != null && (first == null || implicit)) throw unsupported();
        var content = new ArrayList<Map<String,Object>>();
        content.add(Map.of("type","text","text",prompt));
        if (first != null) content.add(frame("first_frame", first));
        if (last != null) content.add(frame("last_frame", last));
        var sizes = first == null ? OPTIONS.resolutions : OPTIONS.frameResolutions;
        var resolution = fields.get("resolution") == null ? sizes.getFirst() : fields.get("resolution");
        if (!sizes.contains(resolution)) throw unsupported();
        var metadata = Map.of("content",content, "resolution",resolution, "duration", OPTIONS.duration,
                "ratio",OPTIONS.ratio, "generate_audio",OPTIONS.generateAudio, "watermark",OPTIONS.watermark);
        metadata.forEach((k,v) -> {
            if (!k.equals("content") && fields.get(k) != null && !v.equals(fields.get(k))) throw unsupported();
        });
        // The built-in Handler replaces the actual ID with its approved mapping at delivery.
        var bytes = JSON.writeValueAsBytes(Map.of("model",actual,"prompt",prompt,"metadata",metadata));
        admission.resize(bytes.length + Math.max(0, upstream.length() - actual.length()));
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static Map<String,Object> frame(String role, String url) {
        return Map.of("type", "image_url", "image_url", Map.of("url", url), "role", role);
    }

    static String accepted(String body) {
        var reply = object(body);
        var id = reply.get("id");
        if (id == null) id = reply.get("task_id");
        if (!(id instanceof String task) || !task.matches("[a-zA-Z0-9_-]{1,160}")
                || reply.get("task_id") != null && !task.equals(reply.get("task_id")))
            throw new Failure(502, "video_response");
        return task;
    }

    static Status result(String body, String expected) {
        var envelope = object(body);
        // data.id is a local database number, data.data.id belongs to the final supplier.
        if (!"success".equals(envelope.get("code")) || !(envelope.get("data") instanceof Map<?,?> row)
                || !expected.equals(row.get("task_id")) || !(row.get("status") instanceof String status)) return null;
        String state = switch (status.toUpperCase(Locale.ROOT)) {
            case "NOT_START", "SUBMITTED", "QUEUED" -> "queued";
            case "IN_PROGRESS", "RUNNING" -> "running";
            case "SUCCESS", "SUCCEEDED", "COMPLETED" -> "succeeded";
            case "FAILURE", "FAILED" -> "failed";
            case "CANCELED", "CANCELLED" -> "cancelled";
            case "EXPIRED" -> "expired";
            default -> null;
        };
        if (state == null) return null;
        var nativeTask = row.get("data") instanceof Map<?,?> inner ? inner : Map.of();
        var metadata = nativeTask.get("metadata") instanceof Map<?,?> m ? m : Map.of();
        var usage = metadata.get("usage") instanceof Map<?,?> totals ? totals
                : nativeTask.get("usage") instanceof Map<?,?> totals ? totals : Map.of();
        var links = Map.<String,String>of();
        if (state.equals("succeeded")) {
            var content = nativeTask.get("content") instanceof Map<?,?> c ? c : Map.of();
            for (Object link : new Object[]{row.get("result_url"), content.get("video_url"), metadata.get("url")}) {
                if (link instanceof String url && https(url) && !URI.create(url).getPath().endsWith("/content")) {
                    links = Map.of("video_url", url);
                    break;
                }
            }
        }
        Long created = integer(row.get("created_at")), updated = integer(row.get("updated_at"));
        return new Status(state, created == null ? 0 : created, updated == null ? 0 : updated,
                details(nativeTask), integer(usage.get("completion_tokens")), integer(usage.get("total_tokens")),
                state.equals("failed") ? "video_generation_failed" : null, links);
    }
}
