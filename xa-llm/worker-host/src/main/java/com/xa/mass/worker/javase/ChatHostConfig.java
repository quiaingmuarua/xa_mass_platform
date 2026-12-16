package com.xa.mass.worker.javase;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerGatewayCredential;
import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Capture one Runtime identity before expanding replicas. Model credentials stay upstream-local. */
record ChatHostConfig(String hostKey, URI runtime, Path status, String authenticationMode,
                      WorkerGatewayCredential credential, List<Replica> replicas) {
    // Same inventory ceiling as the Java Simulator. Validate before expanding replica objects.
    static final int MAX_REPLICAS = 15_000;
    record Replica(String provider, int ordinal, String clientKey, URI health, MessagesProvider upstream) {}

    static ChatHostConfig read(Path file) throws IOException {
        file = file.toAbsolutePath().normalize();
        var config = object(Files.readString(file));
        fields(config, "hostKey", "runtimeApiBaseUrl", "statusFile", "gatewayCredentialFile",
                "providerAccessKeyFile", "providers");
        String host = text(config.get("hostKey"));
        if (host.contains("/")) throw invalid("hostKey");
        URI runtime;
        try { runtime = URI.create(text(config.get("runtimeApiBaseUrl"))); }
        catch (IllegalArgumentException ignored) { throw invalid("runtimeApiBaseUrl"); }
        var status = file.resolveSibling(text(config.get("statusFile"))).normalize();
        if (sameFile(file, status) || Files.isDirectory(status)) throw invalid("statusFile");
        WorkerGatewayCredential credential = null;
        Path runtimeSecret = null;
        boolean basic = config.containsKey("gatewayCredentialFile");
        boolean provider = config.containsKey("providerAccessKeyFile");
        if (basic && provider) throw invalid("conflicting Runtime credentials");
        if (basic || provider) {
            var path = text(config.get(basic ? "gatewayCredentialFile" : "providerAccessKeyFile"));
            Path source = file.resolveSibling(path).normalize();
            if (sameFile(source, status) || sameFile(source, file)) throw invalid("credential path conflict");
            runtimeSecret = source;
            credential = basic ? ChatWorker.readGatewayCredential(file, path) : providerCredential(source);
        }
        validateRuntime(runtime, credential);
        if (!(config.get("providers") instanceof Map<?, ?> providers) || providers.isEmpty()) throw invalid("providers");
        var replicas = new ArrayList<Replica>();
        var keys = new HashSet<String>();
        for (var entry : providers.entrySet()) {
            String id = text(entry.getKey());
            if (!(entry.getValue() instanceof Map<?, ?> p)) throw invalid("provider");
            if (p.containsKey("model")) throw invalid("replace model with a nonempty models array");
            var models = models(p.get("models"));
            if (p.containsKey("protocol")) throw invalid("remove protocol and configure the native /v1/messages endpoint");
            fields(p, "endpoint", "models", "sourceId", "maxParallel", "awaitHealth", "clientWorkerKeys",
                    "apiKeys", "apiKeyFile", "authentication");
            if (!id.matches("[a-zA-Z0-9_-]{1,64}"))
                throw invalid("Messages provider");
            String sourceId = p.containsKey("sourceId") ? text(p.get("sourceId")) : null;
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
                if (sameFile(file, path) || sameFile(status, path) || runtimeSecret != null && sameFile(runtimeSecret, path)
                        || !Files.isRegularFile(path) || Files.size(path) > 4096) throw invalid("apiKeyFile");
                token = Files.readString(path).replaceFirst("\\r?\\n\\z", "");
                if (token.isEmpty() || !token.chars().allMatch(c -> c > 32 && c < 127)) throw invalid("apiKeyFile");
            }
            if (!(p.get("maxParallel") instanceof Long n) || n < 1 || n > MAX_REPLICAS - replicas.size())
                throw invalid("maxParallel");
            int count = n.intValue();
            if (p.containsKey("awaitHealth") && !(p.get("awaitHealth") instanceof Boolean)) throw invalid("awaitHealth");
            URI health = Boolean.TRUE.equals(p.get("awaitHealth")) ? endpoint.resolve("/health") : null;
            for (int i = 0; i < count; i++) {
                String key = p.containsKey("clientWorkerKeys") ? indexed(p.get("clientWorkerKeys"), i, count)
                        : host + "/" + id + "/" + (i + 1);
                if (!keys.add(key)) throw invalid("duplicate clientWorkerKey");
                String secret = token;
                if (p.containsKey("apiKeys")) {
                    secret = p.get("apiKeys") instanceof String shared ? text(shared) : indexed(p.get("apiKeys"), i, count);
                    if (!secret.chars().allMatch(c -> c >= 32 && c <= 126)) throw invalid("Provider credential");
                }
                replicas.add(new Replica(id, i + 1, key, health,
                        new MessagesProvider(models, endpoint, authentication, secret, sourceId)));
            }
        }
        return new ChatHostConfig(host, runtime, status, provider ? "provider" : basic ? "basic" : "local",
                credential, List.copyOf(replicas));
    }

    // Use an explicit allowlist. Replica configuration contains private files and upstream secrets.
    Map<String, Object> summary() {
        var providers = new LinkedHashMap<String, Object>();
        for (var r : replicas) {
            var summary = new LinkedHashMap<String, Object>();
            summary.put("models", r.upstream().models());
            summary.put("authentication", r.upstream().authenticationMode());
            summary.put("maxParallel", r.ordinal());
            if (r.upstream().sourceId() != null) summary.put("sourceId", r.upstream().sourceId());
            providers.put(r.provider(), summary);
        }
        return Map.of("hostKey", hostKey, "authenticationMode", authenticationMode,
                "workers", replicas.size(), "providers", providers);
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

    static void validateRuntime(URI runtime, WorkerGatewayCredential credential) {
        if (credential != null) credential.validateRuntimeUri(runtime);
        else if (!"http".equals(runtime.getScheme())
                || !Set.of("127.0.0.1", "localhost", "[::1]").contains(Objects.toString(runtime.getHost(), ""))) {
            throw invalid("non-loopback Runtime requires a trusted HTTPS gateway");
        }
        if (runtime.getUserInfo() != null || runtime.getQuery() != null || runtime.getFragment() != null
                || !Set.of("", "/").contains(runtime.getPath()) || runtime.getPort() == 0 || runtime.getPort() > 65535)
            throw invalid("runtimeApiBaseUrl");
    }

    private static WorkerGatewayCredential providerCredential(Path source) {
        try {
            if (!Files.isRegularFile(source) || Files.size(source) > 134) throw invalid("providerAccessKeyFile");
            String key = Files.readString(source).replaceFirst("\\r?\\n\\z", "");
            return WorkerConnectionOptions.defaults().withProviderAccessKey(key).gatewayCredential();
        } catch (IOException | RuntimeException failure) {
            throw invalid("providerAccessKeyFile");
        }
    }

    private static boolean sameFile(Path a, Path b) throws IOException {
        return a.equals(b) || (Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b));
    }
    private static String indexed(Object value, int index, int count) {
        if (!(value instanceof List<?> list) || list.size() != count) throw invalid("replica list length");
        return text(list.get(index));
    }
    private static String text(Object value) {
        if (!(value instanceof String s) || s.isBlank() || s.chars().anyMatch(Character::isISOControl)) throw invalid("string");
        return s;
    }
    private static void fields(Map<?, ?> input, String... names) {
        if (!Set.of(names).containsAll(input.keySet())) throw invalid("unknown field");
    }
    private static IllegalArgumentException invalid(String field) {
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
