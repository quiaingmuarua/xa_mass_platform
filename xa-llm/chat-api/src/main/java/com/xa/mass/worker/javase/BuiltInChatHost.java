package com.xa.mass.worker.javase;

import static com.xa.mass.worker.javase.ProviderConfig.*;

import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkers;
import com.xa.mass.shortsse.ChatResources;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.BeanRegistrar;
import org.springframework.beans.factory.BeanRegistry;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/** Imported only by the enabled XA LLM Boot configuration. One declaration per Provider. */
public final class BuiltInChatHost implements BeanRegistrar {
    private static final String FILE = "xa.mass.scenarios.llm.built-in-host-file";

    @Override public void register(BeanRegistry beans, Environment environment) {
        String path = Binder.get(environment).bind(FILE, String.class).orElse(null);
        if (path == null) return;
        String host;
        var providers = new LinkedHashMap<String, ProviderConfig>();
        String location = FILE;
        try {
            Path file = Path.of(text(path)).toAbsolutePath().normalize();
            var config = object(Files.readString(file));
            fields(config, "hostKey", "apiProviders", "providers");
            host = text(config.get("hostKey"));
            if (host.length() > 128 || host.contains("/")) throw invalid("hostKey");
            if (!(config.get("providers") instanceof Map<?, ?> declarations) || declarations.isEmpty())
                throw invalid("providers");
            var channels = ApiProviderConfig.read(config);
            int total = 0;
            for (var entry : declarations.entrySet()) {
                String id = text(entry.getKey());
                if (!(entry.getValue() instanceof Map<?, ?> p)) throw invalid("providers");
                location = FILE + " provider #" + (providers.size() + 1);
                fields(p, "apiProvider", "usageType", "endpoint", "models", "maxParallel", "apiKeyFile", "authentication");
                var provider = ProviderConfig.read(file, host, id, p, channels, total);
                total += provider.count();
                providers.put(id, provider);
            }
        } catch (InvalidSetting invalid) {
            throw new IllegalArgumentException(location + ": " + invalid.getMessage());
        } catch (IOException | RuntimeException privateFailure) {
            throw new IllegalArgumentException(location + ": check JSON, endpoint, authentication and credential files");
        }
        var name = beans.registerBean(Host.class, spec -> spec.supplier(ctx ->
                new Host(ctx.bean(ChatResources.class), host, providers)));
        providers.keySet().forEach(id -> beans.registerBean(BuiltInWorkers.class,
                spec -> spec.supplier(ctx -> ctx.bean(name, Host.class).workers.get(id))));
    }

    static final class Host implements AutoCloseable {
        final Map<String, BuiltInWorkers> workers = new LinkedHashMap<>();
        final Map<String, OkHttpClient> clients = new LinkedHashMap<>();

        Host(ChatResources resources, String host, Map<String, ProviderConfig> providers) {
            var models = resources.models().stream().map(ChatResources.Model::modelId).collect(Collectors.toSet());
            providers.forEach((id, p) -> {
                if (!models.containsAll(p.upstream().models()))
                    throw new IllegalArgumentException(FILE + " provider " + id + " requires declared model IDs in models");
            });
            try {
                providers.forEach((id, p) -> {
                    var http = MessagesProvider.http();
                    clients.put(id, http);
                    var handler = new ChatStreamingHandler(p.upstream(), http, new ChatStreamingHandler.Calls());
                    String prefix = host + "/" + id;
                    workers.put(id, BuiltInWorkers.streaming("xa-llm/" + prefix, resources.workerGroupId(), p.count(),
                            ordinal -> p.upstream().properties(prefix + "/" + ordinal, ordinal), handler.definition()));
                });
            } catch (RuntimeException failure) {
                close();
                throw failure;
            }
        }

        @Override public void close() {
            clients.values().forEach(MessagesProvider::close);
        }
    }
}
