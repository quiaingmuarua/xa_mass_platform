package com.xa.mass.worker.javase;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Shared upstream settings. The Host owns its separate transport and replica options. */
record ProviderConfig(int count, URI endpoint, MessagesProvider upstream) {
    @Override public String toString() { return "ProviderConfig[count=" + count + "]"; }

    static final int MAX_REPLICAS = 15_000;

    static ProviderConfig read(Path file, String host, String id, Map<?, ?> p, int allocated,
                               Path... reserved) throws IOException {
        var models = models(p.get("models"));
        if (!id.matches("[a-zA-Z0-9_-]{1,64}"))
            throw invalid("Messages provider");
        URI endpoint;
        try { endpoint = URI.create(text(p.get("endpoint"))); }
        catch (IllegalArgumentException invalidUri) { throw invalid("provider endpoint"); }
        boolean remote = "https".equals(endpoint.getScheme());
        if (remote && (!p.containsKey("apiKeyFile") || !p.containsKey("authentication"))
                || p.containsKey("apiKeys") && p.containsKey("apiKeyFile")) throw invalid("credential source");
        String authentication = p.containsKey("authentication") ? text(p.get("authentication")) : "bearer";
        String token = null;
        if (p.containsKey("apiKeyFile")) {
            var path = file.resolveSibling(text(p.get("apiKeyFile"))).normalize();
            if (sameFile(file, path) || !Files.isRegularFile(path) || Files.size(path) > 4096) throw invalid("apiKeyFile");
            for (Path other : reserved) {
                if (other != null && sameFile(other, path)) throw invalid("apiKeyFile");
            }
            token = Files.readString(path).replaceFirst("\\r?\\n\\z", "");
            if (token.isEmpty() || !token.chars().allMatch(c -> c > 32 && c < 127)) throw invalid("apiKeyFile");
        }
        if (!(p.get("maxParallel") instanceof Long n) || n < 1 || n > MAX_REPLICAS - allocated)
            throw invalid("maxParallel");
        int count = n.intValue();
        return new ProviderConfig(count, endpoint,
                new MessagesProvider(models, endpoint, authentication, token, host, id));
    }

    static List<String> models(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty() || list.size() > 100) throw invalid("models");
        var unique = new TreeSet<String>();
        for (Object item : list) {
            if (!(item instanceof String id) || !id.matches("(?=.{1,128}$)(?![.]{1,2}(?:/|$))[a-zA-Z0-9_.-]+(?:/(?![.]{1,2}(?:/|$))[a-zA-Z0-9_.-]+)*") || !unique.add(id)) {
                throw invalid("models must contain distinct valid model IDs");
            }
        }
        return List.copyOf(unique);
    }

    static boolean sameFile(Path a, Path b) throws IOException {
        return a.equals(b) || (Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b));
    }
    static String text(Object value) {
        if (!(value instanceof String s) || s.isBlank() || s.chars().anyMatch(Character::isISOControl)) throw invalid("string");
        return s;
    }
    static void fields(Map<?, ?> input, String... names) {
        if (!Set.of(names).containsAll(input.keySet())) throw invalid("unknown field");
    }
    static IllegalArgumentException invalid(String field) {
        return new InvalidSetting(field);
    }

    static final class InvalidSetting extends IllegalArgumentException {
        InvalidSetting(String field) { super("Invalid Chat Host configuration: " + field); }
    }
    static Map<String, Object> object(String source) {
        // Protocol JSON permits duplicate names. A private configuration may never silently replace a credential or replica.
        try (var reader = new JsonReader(new StringReader(source))) {
            reader.setStrictness(Strictness.STRICT);
            checkKeys(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw invalid("JSON");
            return Jsons.parseObject(source);
        } catch (IOException | RuntimeException error) { throw invalid("JSON"); }
    }
    private static void checkKeys(JsonReader reader) throws IOException {
        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
            reader.beginObject();
            var names = new HashSet<String>();
            while (reader.hasNext()) {
                if (!names.add(reader.nextName())) throw invalid("duplicate field");
                checkKeys(reader);
            }
            reader.endObject();
        } else if (reader.peek() == JsonToken.BEGIN_ARRAY) {
            reader.beginArray();
            while (reader.hasNext()) checkKeys(reader);
            reader.endArray();
        } else reader.skipValue();
    }
}
