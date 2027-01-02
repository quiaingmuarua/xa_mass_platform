package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** The offline check and Boot parse exactly the same file before creating any execution resources. */
record BuiltInHostConfig(SupplySummary supply, Map<String, ProviderConfig> providers) {
    static BuiltInHostConfig read(String path) {
        String location = "xa.mass.scenarios.llm.built-in-host-file";
        try {
            Path file = Path.of(text(path)).toAbsolutePath().normalize();
            var config = object(Files.readString(file));
            fields(config, "hostKey", "apiProviders", "providers", "requireQualifiedChannels");
            if (config.containsKey("requireQualifiedChannels") && !(config.get("requireQualifiedChannels") instanceof Boolean)) throw invalid("requireQualifiedChannels");
            String host = text(config.get("hostKey"));
            if (host.length() > 128 || host.contains("/")) throw invalid("hostKey");
            if (!(config.get("providers") instanceof Map<?, ?> declarations) || declarations.isEmpty())
                throw invalid("providers");
            var channels = ApiProviderConfig.read(config);
            var providers = new LinkedHashMap<String, ProviderConfig>();
            var instances = new LinkedHashMap<String, SupplySummary.SupplyInstance>();
            int total = 0;
            for (var entry : declarations.entrySet()) {
                String id = text(entry.getKey());
                if (!(entry.getValue() instanceof Map<?, ?> p)) throw invalid("providers");
                fields(p, "apiProvider", "usageType", "endpoint", "models", "modelsByProtocol", "maxParallel", "apiKeyFile", "authentication", "quota");
                var provider = ProviderConfig.read(file, host, id, p, channels, total);
                if (Boolean.TRUE.equals(config.get("requireQualifiedChannels")) && provider.upstream().channel.review == null)
                    throw invalid("unbound channel");
                total += provider.count();
                providers.put(id, provider);
                instances.put(id, provider.upstream().declaration(provider.count()));
            }
            return new BuiltInHostConfig(SupplySummary.capture(host, "built-in", channels, instances),
                    java.util.Collections.unmodifiableMap(providers));
        } catch (InvalidSetting invalid) {
            throw new IllegalArgumentException(location + ": " + invalid.getMessage());
        } catch (IOException | RuntimeException privateFailure) {
            throw new IllegalArgumentException(location + ": check JSON, endpoint, authentication and credential files");
        }
    }
}
