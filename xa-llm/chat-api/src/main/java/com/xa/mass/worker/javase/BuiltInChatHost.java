package com.xa.mass.worker.javase;

import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkers;
import com.xa.mass.shortsse.ChatResources;
import java.util.LinkedHashMap;
import java.util.Map;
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
        var config = BuiltInHostConfig.read(path);
        var providers = config.providers();
        var supply = config.supply();
        beans.registerBean(SupplySummary.class, spec -> spec.supplier(ctx -> supply));
        var name = beans.registerBean(Host.class, spec -> spec.supplier(ctx ->
                new Host(ctx.bean(ChatResources.class).workerGroupId(), supply.hostKey(), providers)));
        providers.keySet().forEach(id -> beans.registerBean(BuiltInWorkers.class,
                spec -> spec.supplier(ctx -> ctx.bean(name, Host.class).workers.get(id))));
    }

    static final class Host implements AutoCloseable {
        final Map<String, BuiltInWorkers> workers = new LinkedHashMap<>();
        final Map<String, OkHttpClient> clients = new LinkedHashMap<>();

        Host(String workerGroupId, String host, Map<String, ProviderConfig> providers) {
            try {
                providers.forEach((id, p) -> {
                    var http = MessagesProvider.http();
                    clients.put(id, http);
                    var handler = new ChatStreamingHandler(p.upstream(), http, new ChatStreamingHandler.Calls());
                    String prefix = host + "/" + id;
                    workers.put(id, BuiltInWorkers.streaming("xa-llm/" + prefix, workerGroupId, p.count(),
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
