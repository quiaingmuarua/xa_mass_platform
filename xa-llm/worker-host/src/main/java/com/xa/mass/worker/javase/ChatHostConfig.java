package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.xa.mass.worker.runtime.WorkerConnectionOptions;
import com.xa.mass.worker.runtime.WorkerGatewayCredential;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Capture one Runtime identity before expanding replicas. Model credentials stay upstream-local. */
record ChatHostConfig(String hostKey, URI runtime, Path status, String authenticationMode,
                      WorkerGatewayCredential credential, List<Replica> replicas) {
    record Replica(String provider, int ordinal, String clientKey, URI health, MessagesProvider upstream) {
        @Override public String toString() { return "Replica[provider=" + provider + ", ordinal=" + ordinal + "]"; }
    }

    @Override public String toString() { return "ChatHostConfig[replicas=" + replicas.size() + "]"; }

    static ChatHostConfig read(Path file) throws IOException {
        file = file.toAbsolutePath().normalize();
        var config = object(Files.readString(file));
        fields(config, "hostKey", "runtimeApiBaseUrl", "statusFile", "gatewayCredentialFile",
                "providerAccessKeyFile", "apiProviders", "providers");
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
        var channels = ApiProviderConfig.read(config);
        var replicas = new ArrayList<Replica>();
        var keys = new HashSet<String>();
        for (var entry : providers.entrySet()) {
            String id = text(entry.getKey());
            if (!(entry.getValue() instanceof Map<?, ?> p)) throw invalid("provider");
            if (p.containsKey("model")) throw invalid("replace model with a nonempty models array");
            if (p.containsKey("protocol")) throw invalid("remove protocol and configure the native /v1/messages endpoint");
            fields(p, "apiProvider", "usageType", "endpoint", "models", "maxParallel", "awaitHealth", "clientWorkerKeys",
                    "apiKeys", "apiKeyFile", "authentication");
            var settings = ProviderConfig.read(file, host, id, p, channels, replicas.size(), status, runtimeSecret);
            int count = settings.count();
            if (p.containsKey("awaitHealth") && !(p.get("awaitHealth") instanceof Boolean)) throw invalid("awaitHealth");
            URI health = Boolean.TRUE.equals(p.get("awaitHealth")) ? settings.endpoint().resolve("/health") : null;
            for (int i = 0; i < count; i++) {
                String key = p.containsKey("clientWorkerKeys") ? indexed(p.get("clientWorkerKeys"), i, count)
                        : host + "/" + id + "/" + (i + 1);
                if (!keys.add(key)) throw invalid("duplicate clientWorkerKey");
                var upstream = settings.upstream();
                if (p.containsKey("apiKeys")) {
                    String secret = p.get("apiKeys") instanceof String shared ? text(shared) : indexed(p.get("apiKeys"), i, count);
                    if (!secret.chars().allMatch(c -> c >= 32 && c <= 126)) throw invalid("Provider credential");
                    upstream = upstream.withKey(secret);
                }
                replicas.add(new Replica(id, i + 1, key, health, upstream));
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
            providers.put(r.provider(), summary);
        }
        return Map.of("hostKey", hostKey, "authenticationMode", authenticationMode,
                "workers", replicas.size(), "providers", providers);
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

    private static String indexed(Object value, int index, int count) {
        if (!(value instanceof List<?> list) || list.size() != count) throw invalid("replica list length");
        return text(list.get(index));
    }
}
