package com.xa.mass.worker.javase;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static com.xa.mass.worker.javase.ProviderConfig.*;

/** Optional presentation facts. Missing, true and false are distinct. No admission or billing decisions. */
@JsonInclude(NON_NULL)
public record ModelProfile(String family, String releasedAt, List<String> inputModalities, List<String> outputModalities,
                           ProfileSpecifications specifications, ProfileCapabilities capabilities, ProfileSource source) {
    private static final Pattern RESOLUTION = Pattern.compile("[1-9][0-9]{1,4}p|[1-9][0-9]?[kK]");
    private static final Pattern ASPECT_RATIO = Pattern.compile("[1-9][0-9]{0,3}:[1-9][0-9]{0,3}");

    @JsonInclude(NON_NULL)
    public record ProfileSpecifications(Integer contextWindow, Integer maxInputTokens, Integer maxOutputTokens,
                                 List<String> resolutions, Integer minDurationSeconds, Integer maxDurationSeconds,
                                 List<String> aspectRatios) {
        public ProfileSpecifications {
            resolutions = values(resolutions, 16, RESOLUTION);
            aspectRatios = values(aspectRatios, 16, ASPECT_RATIO);
            bounded(contextWindow, Integer.MAX_VALUE);
            bounded(maxInputTokens, Integer.MAX_VALUE);
            bounded(maxOutputTokens, Integer.MAX_VALUE);
            bounded(minDurationSeconds, 86400);
            bounded(maxDurationSeconds, 86400);
            if (minDurationSeconds != null && maxDurationSeconds != null && minDurationSeconds > maxDurationSeconds)
                throw invalid("duration");
        }
    }

    @JsonInclude(NON_NULL)
    public record ProfileCapabilities(Boolean reasoning, Boolean toolCalling, Boolean structuredOutput, Boolean audioGeneration) {}

    @JsonInclude(NON_NULL)
    public record ProfileSource(String url, String asOf) {
        public ProfileSource {
            var uri = URI.create(safe(url, 512));
            String host = uri.getHost();
            // Citations are inert. No requests, credentials, signed links or private IP literals.
            if (!"https".equals(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || uri.getPort() != -1 || host == null
                    || !host.matches("(?i)[a-z0-9.-]+[.][a-z]{2,}") || host.matches("(?i).*\\.(local|localhost|internal|lan)"))
                throw invalid("source.url");
            date(asOf);
        }
    }

    private static final Pattern MODALITY = Pattern.compile("text|image|video|audio");
    private static final Pattern SECRET = Pattern.compile("(?i)(xak_|xllm_|sk-[a-z0-9_-]{12,}|bearer\\s|://[^/]*@)");

    public ModelProfile {
        if (family != null) safe(family, 80);
        date(releasedAt);
        inputModalities = values(inputModalities, 4, MODALITY);
        outputModalities = values(outputModalities, 4, MODALITY);
    }

    static String safe(Object raw, int limit) {
        var s = text(raw);
        if (s.length() > limit || !s.equals(s.strip()) || SECRET.matcher(s).find()) throw invalid("model text");
        return s;
    }

    private static void bounded(Integer value, int max) {
        if (value != null && (value < 1 || value > max)) throw invalid("limit");
    }

    private static void date(String value) {
        if (value == null) return;
        try {
            if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) throw invalid("date");
            LocalDate.parse(value);
        } catch (DateTimeParseException e) { throw invalid("date"); }
    }

    private static List<String> values(List<String> list, int max, Pattern pattern) {
        if (list == null) return null;
        if (list.isEmpty() || list.size() > max || new HashSet<>(list).size() != list.size()
                || list.stream().anyMatch(v -> v == null || !pattern.matcher(v).matches())) throw invalid("list");
        return List.copyOf(list);
    }

    void validateKind(boolean video) {
        if (outputModalities != null && (!outputModalities.contains(video ? "video" : "text")
                || !video && outputModalities.contains("video"))) throw invalid("outputModalities");
        if (!video && capabilities != null && capabilities.audioGeneration != null) throw invalid("audioGeneration");
        if (specifications == null) return;
        var s = specifications;
        if (video ? (s.contextWindow != null || s.maxInputTokens != null || s.maxOutputTokens != null)
                : (s.resolutions != null || s.minDurationSeconds != null || s.maxDurationSeconds != null || s.aspectRatios != null))
            throw invalid("specifications");
    }

    /** Only management requests use merge semantics. Omitted values survive, null removes a local value. */
    static ModelProfile patch(ModelProfile prior, Object raw) {
        if (raw == null) return null;
        var p = objectFields(raw, "family", "releasedAt", "inputModalities", "outputModalities", "specifications", "capabilities", "source");
        for (var name : List.of("family","releasedAt")) check(p, name, String.class);
        for (var name : List.of("inputModalities","outputModalities")) checkList(p, name);
        if (p.get("specifications") != null) {
            var s = objectFields(p.get("specifications"), "contextWindow","maxInputTokens","maxOutputTokens",
                    "resolutions","minDurationSeconds","maxDurationSeconds","aspectRatios");
            for (var name : List.of("contextWindow","maxInputTokens","maxOutputTokens","minDurationSeconds","maxDurationSeconds"))
                check(s, name, Long.class);
            checkList(s, "resolutions");
            checkList(s, "aspectRatios");
        }
        if (p.get("capabilities") != null) {
            var c = objectFields(p.get("capabilities"), "reasoning","toolCalling","structuredOutput","audioGeneration");
            c.keySet().forEach(name -> check(c, name, Boolean.class));
        }
        if (p.get("source") != null) {
            var s = objectFields(p.get("source"), "url","asOf");
            if (!(s.get("url") instanceof String)) throw invalid("source.url");
            check(s, "asOf", String.class);
        }
        var merged = prior == null ? new com.google.gson.JsonObject() : DefinitionRows.JSON.toJsonTree(prior).getAsJsonObject();
        merge(merged,p);
        if (merged.isEmpty()) return null;
        try { return DefinitionRows.JSON.fromJson(merged, ModelProfile.class); }
        catch (RuntimeException invalid) { throw invalid("profile"); }
    }

    private static void merge(com.google.gson.JsonObject target, Map<?,?> patch) {
        patch.forEach((key, value) -> {
            String name = (String)key;
            if (value == null) target.remove(name);
            else if (value instanceof Map<?,?> nested) {
                var child = target.has(name) ? target.getAsJsonObject(name) : new com.google.gson.JsonObject();
                merge(child, nested);
                if (child.isEmpty()) target.remove(name);
                else target.add(name,child);
            } else target.add(name,DefinitionRows.JSON.toJsonTree(value));
        });
    }

    static Map<?,?> objectFields(Object raw, String... names) {
        if (!(raw instanceof Map<?,?> map)) throw invalid("object");
        fields(map, names);
        return map;
    }

    private static void check(Map<?,?> map, Object name, Class<?> type) {
        var value = map.get(name);
        if (value != null && (!type.isInstance(value) || value instanceof Long n && (n < 1 || n > Integer.MAX_VALUE)))
            throw invalid("value");
    }

    private static void checkList(Map<?,?> map, String name) {
        var value = map.get(name);
        if (value != null && (!(value instanceof List<?> list) || list.stream().anyMatch(v -> !(v instanceof String))))
            throw invalid(name);
    }
}
