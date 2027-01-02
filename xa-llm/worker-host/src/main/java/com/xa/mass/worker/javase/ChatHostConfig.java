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
                      WorkerGatewayCredential credential, List<Replica> replicas, SupplySummary supply, boolean managed) {
    record Replica(String provider, int ordinal, String clientKey, URI health, MessagesProvider upstream) {
        @Override public String toString() { return "Replica[provider=" + provider + ", ordinal=" + ordinal + "]"; }
    }

    @Override public String toString() { return "ChatHostConfig[replicas=" + replicas.size() + "]"; }

    static ChatHostConfig read(Path file) throws IOException {
        return read(file, true);
    }

    static ChatHostConfig launch(Path file) throws IOException {
        file = file.toAbsolutePath().normalize();
        var config = object(Files.readString(file));
        if (!Boolean.TRUE.equals(config.get("requireQualifiedChannels")))
            throw invalid("review channel bindings before launch");
        return parse(file, config, true);
    }

    static ChatHostConfig read(Path file, boolean expand) throws IOException {
        file = file.toAbsolutePath().normalize();
        return parse(file, object(Files.readString(file)), expand);
    }

    static ChatHostConfig parse(Path file, Map<String, Object> config, boolean expand) throws IOException {
        return parse(file, config, expand, null);
    }

    static Map<String, Object> review(Path file) throws IOException {
        file = file.toAbsolutePath().normalize();
        var reviews = new TreeMap<String, ChannelReview>();
        var host = parse(file, object(Files.readString(file)), false, reviews);
        return Map.of("schemaVersion", 1, "hostKey", host.hostKey, "authenticationMode", host.authenticationMode,
                "apiProviders", reviews, "providers", host.supply.providers());
    }

    private static ChatHostConfig parse(Path file, Map<String,Object> config, boolean expand,
                                        Map<String, ChannelReview> reviews) throws IOException {
        boolean strict = Boolean.TRUE.equals(config.get("requireQualifiedChannels"));
        if (config.containsKey("requireQualifiedChannels") && !(config.get("requireQualifiedChannels") instanceof Boolean))
            throw invalid("requireQualifiedChannels");
        boolean managed = config.containsKey("management") && RemoteFile.enabled(config.get("management"));
        fields(config, "hostKey", "runtimeApiBaseUrl", "statusFile", "gatewayCredentialFile",
                "providerAccessKeyFile", "apiProviders", "providers", "management", "requireQualifiedChannels");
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
        if (reviews != null && !strict) throw invalid("channel review requires requireQualifiedChannels");
        if (strict && (!provider || host.length() > 128)) throw invalid("qualified channels require Provider Access Key and valid hostKey");
        if (managed && (!provider || host.length() > 128)) throw invalid("management requires Provider Access Key and valid hostKey");
        if (basic && provider) throw invalid("conflicting Runtime credentials");
        if (basic || provider) {
            var path = text(config.get(basic ? "gatewayCredentialFile" : "providerAccessKeyFile"));
            Path source = file.resolveSibling(path).normalize();
            if (sameFile(source, status) || sameFile(source, file)) throw invalid("credential path conflict");
            runtimeSecret = source;
            credential = basic ? ChatWorker.readGatewayCredential(file, path) : providerCredential(source);
        }
        validateRuntime(runtime, credential);
        if (!(config.get("providers") instanceof Map<?, ?> providers) || (!managed && providers.isEmpty())) throw invalid("providers");
        var channels = ApiProviderConfig.read(config);
        var replicas = new ArrayList<Replica>();
        var instances = new LinkedHashMap<String, SupplySummary.SupplyInstance>();
        int total = 0;
        var keys = new HashSet<String>();
        for (var entry : providers.entrySet()) {
            String id = text(entry.getKey());
            if (!(entry.getValue() instanceof Map<?, ?> p)) throw invalid("provider");
            if (p.containsKey("model")) throw invalid("replace model with a nonempty models array");
            if (p.containsKey("protocol")) throw invalid("remove protocol from the instance and configure protocols on the referenced channel");
            fields(p, "apiProvider", "usageType", "endpoint", "models", "modelsByProtocol", "maxParallel", "awaitHealth", "clientWorkerKeys",
                    "apiKeys", "apiKeyFile", "authentication", "enabled");
            if (p.containsKey("enabled") && (!config.containsKey("management") || !(p.get("enabled") instanceof Boolean)))
                throw invalid("enabled");
            if (!managed && Boolean.FALSE.equals(p.get("enabled"))) throw invalid("disabled instance requires management");
            if (strict && p.containsKey("apiKeys")) throw invalid("use one credential file per instance");
            var settings = ProviderConfig.read(file, host, id, p, channels, total, status, runtimeSecret);
            var channel = settings.upstream().channel;
            if (strict && channel.review == null) throw invalid("unbound channel");
            if (reviews != null && channel.review != null) reviews.put(channel.id, channel.review);
            int count = settings.count();
            total += count;
            if (p.containsKey("awaitHealth") && !(p.get("awaitHealth") instanceof Boolean)) throw invalid("awaitHealth");
            URI health = null;
            if (Boolean.TRUE.equals(p.get("awaitHealth"))) {
                var targets = settings.upstream().modelsByProtocol.keySet().stream()
                        .map(name -> channel.protocols.get(name).endpoint().resolve("/health")).distinct().toList();
                if (targets.size() != 1) throw invalid("awaitHealth requires one health endpoint");
                health = targets.getFirst();
            }
            for (int i = 0; i < count; i++) {
                String key = p.containsKey("clientWorkerKeys") ? indexed(p.get("clientWorkerKeys"), i, count)
                        : host + "/" + id + "/" + (i + 1);
                if (!keys.add(key)) throw invalid("duplicate clientWorkerKey");
                var upstream = settings.upstream();
                if (p.containsKey("apiKeys")) {
                    String secret = p.get("apiKeys") instanceof String shared ? text(shared) : indexed(p.get("apiKeys"), i, count);
                    if (!secret.chars().allMatch(c -> c >= 32 && c <= 126)) throw invalid("Provider credential");
                    if (expand || i == 0) upstream = upstream.withKey(secret);
                }
                if (i == 0) instances.put(id, upstream.declaration(count));
                if (expand) replicas.add(new Replica(id, i + 1, key, health, upstream));
            }
        }
        return new ChatHostConfig(host, runtime, status, provider ? "provider" : basic ? "basic" : "local",
                credential, List.copyOf(replicas), SupplySummary.capture(host, "remote", channels, instances), managed);
    }

    // Use an explicit allowlist. Replica configuration contains private files and upstream secrets.
    Map<String, Object> summary() {
        return supply.basic(authenticationMode);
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
