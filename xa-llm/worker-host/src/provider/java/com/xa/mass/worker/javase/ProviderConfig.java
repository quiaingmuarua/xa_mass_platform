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
record ProviderConfig(int count, MessagesProvider upstream, QuotaSettings quota) {
    @Override public String toString() { return "ProviderConfig[count=" + count + "]"; }

    static final int MAX_REPLICAS = 15_000;

    static ProviderConfig read(Path file, String host, String id, Map<?, ?> p,
                               Map<String, ApiProviderConfig> channels, int allocated, Path... reserved) {
        if (!ApiProviderConfig.validId(id)) throw invalid("provider ID");
        try {
            return instance(file, host, id, p, channels, allocated, reserved);
        } catch (InvalidSetting error) {
            throw invalid("providers." + id + " " + error.field);
        } catch (IOException | java.nio.file.InvalidPathException error) {
            throw invalid("providers." + id + " apiKeyFile");
        }
    }

    private static ProviderConfig instance(Path file, String host, String id, Map<?, ?> p,
            Map<String, ApiProviderConfig> channels, int allocated, Path[] reserved) throws IOException {
        String token = null;
        if (p.containsKey("apiKeyFile")) {
            var path = file.resolveSibling(text(p.get("apiKeyFile"))).normalize();
            if (sameFile(file, path) || !Files.isRegularFile(path) || Files.size(path) > 4096) throw invalid("apiKeyFile");
            for (Path other : reserved) {
                if (other != null && sameFile(other, path)) throw invalid("apiKeyFile");
            }
            token = Files.readString(path).replaceFirst("\\r?\\n\\z", "");
        }
        var result = configured(host, id, p, channels, allocated, token);
        if (result.quota.magpie()) throw invalid("quota.source");
        return result;
    }

    static ProviderConfig configured(String host, String id, Map<?, ?> p,
                                     Map<String, ApiProviderConfig> channels, int allocated, String token) {
        if (!ApiProviderConfig.validId(id)) throw invalid("provider ID");
        validateToken(token);
        ApiProviderConfig channel;
        if (p.containsKey("apiProvider")) {
            if (p.containsKey("endpoint") || p.containsKey("authentication") || p.containsKey("apiKeys"))
                throw invalid("apiProvider conflicts with inline settings or apiKeys");
            channel = channels.get(text(p.get("apiProvider")));
            if (channel == null) throw invalid("unknown apiProvider");
        } else {
            if (p.containsKey("modelsByProtocol")) throw invalid("apiProvider");
            URI endpoint = ApiProviderConfig.endpoint(p);
            channel = ApiProviderConfig.inline(models(p.get("models")), endpoint, ApiProviderConfig.authentication(p, endpoint));
        }
        var scope = scope(channel, p);
        String usage = p.containsKey("usageType") ? text(p.get("usageType")) : null;
        if (usage != null && !ApiProviderConfig.validUsageType(usage)) throw invalid("usageType");
        if (p.containsKey("apiKeys") && p.containsKey("apiKeyFile")) throw invalid("credential source");
        if (!(p.get("maxParallel") instanceof Long n) || n < 1 || n > MAX_REPLICAS - allocated)
            throw invalid("maxParallel");
        int count = n.intValue();
        var upstream = new MessagesProvider(scope, channel, token, host, id, usage);
        var quota = QuotaSettings.read(p, channel);
        if (upstream.video() && !"off".equals(quota.mode())) throw invalid("quota.video");
        return new ProviderConfig(count, upstream, quota);
    }

    static Map<String,List<String>> scope(ApiProviderConfig channel, Map<?,?> spec) {
        var scope = new TreeMap<String,List<String>>();
        if (spec.containsKey("modelsByProtocol")) {
            if (spec.containsKey("models") || !(spec.get("modelsByProtocol") instanceof Map<?,?> entries)
                    || entries.isEmpty()) throw invalid("modelsByProtocol");
            entries.forEach((name, value) -> scope.put(text(name), models(value)));
        } else if (spec.containsKey("models")) {
            if (channel.protocols.size() != 1) throw invalid("use modelsByProtocol");
            scope.put(channel.protocols.keySet().iterator().next(), models(spec.get("models")));
        } else {
            channel.protocols.forEach((name, route) ->
                    scope.put(name, route.modelMapping().keySet().stream().sorted().toList()));
        }
        // A template can include both kinds. One instance has exactly one Handler.
        ApiProviderConfig.checkInstanceScope(scope);
        var union = new HashSet<String>();
        scope.forEach((protocol, ids) -> {
            var route = channel.protocols.get(protocol);
            if (route == null || ids.isEmpty() || !route.modelMapping().keySet().containsAll(ids))
                throw invalid("models outside apiProviders." + channel.id + ".modelMapping");
            union.addAll(ids);
        });
        if (union.size() > 100) throw invalid("models");
        return Map.copyOf(scope);
    }

    static List<String> models(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty() || list.size() > 100) throw invalid("models");
        var unique = new TreeSet<String>();
        for (Object item : list) {
            if (!(item instanceof String id) || !MessagesModelToken.validName(id) || !unique.add(id)) {
                throw invalid("models must contain distinct valid model IDs");
            }
        }
        return List.copyOf(unique);
    }

    static boolean sameFile(Path a, Path b) throws IOException {
        return a.equals(b) || (Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b));
    }
    static void validateToken(String token) {
        if (token != null && (token.isEmpty() || token.length() > 4096
                || !token.chars().allMatch(c -> c > 32 && c < 127))) throw invalid("apiKeyFile");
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
        final String field;
        InvalidSetting(String field) {
            super("Invalid Chat Host configuration: " + field);
            this.field = field;
        }
    }
    static Map<String, Object> object(String source) {
        // Protocol JSON permits duplicate names. A private configuration may never silently replace a credential or replica.
        try (var reader = new JsonReader(new StringReader(source))) {
            reader.setStrictness(Strictness.STRICT);
            checkKeys(reader, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw invalid("JSON");
            return Jsons.parseObject(source);
        } catch (IOException | RuntimeException error) { throw invalid("JSON"); }
    }
    private static void checkKeys(JsonReader reader, int depth) throws IOException {
        if (depth > 32) throw invalid("JSON depth");
        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
            reader.beginObject();
            var names = new HashSet<String>();
            while (reader.hasNext()) {
                if (!names.add(reader.nextName())) throw invalid("duplicate field");
                checkKeys(reader, depth + 1);
            }
            reader.endObject();
        } else if (reader.peek() == JsonToken.BEGIN_ARRAY) {
            reader.beginArray();
            while (reader.hasNext()) checkKeys(reader, depth + 1);
            reader.endArray();
        } else reader.skipValue();
    }
}
