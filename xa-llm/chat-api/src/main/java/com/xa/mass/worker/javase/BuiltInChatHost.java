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
                new Host(ctx.bean(ChatResources.class).workerGroupId(), supply.hostKey(), providers, ctx.beanProvider(Consumption.class).getIfAvailable(),
                        ctx.beanProvider(OfficialQuotas.class).getIfAvailable())));
        providers.keySet().forEach(id -> beans.registerBean(BuiltInWorkers.class,
                spec -> spec.supplier(ctx -> ctx.bean(name, Host.class).workers.get(id))));
    }

    static BuiltInWorkers workers(String group, String host, String id, ProviderConfig p, OkHttpClient http,
                                  Consumption consumption) {
        boolean eligible = consumption == null || consumption.trusted(p.upstream());
        if (!eligible && consumption.strict())
            throw new ManagedBuiltInChatHost.Failure(409, "channel_unqualified");
        var handler = new ChatStreamingHandler(p.upstream(), http, new ChatStreamingHandler.Calls());
        String prefix = host + "/" + id;
        return BuiltInWorkers.streaming("xa-llm/" + prefix, group, p.count(),
                ordinal -> {
                    var facts = p.upstream().properties(prefix + "/" + ordinal, ordinal);
                    if (eligible) return facts;
                    var restricted = new LinkedHashMap<>(facts);
                    restricted.remove("llm.definitionId");
                    restricted.remove("llm.definitionRevision");
                    return restricted;
                }, handler.definition());
    }

    static final class Host implements AutoCloseable {
        final Map<String, BuiltInWorkers> workers = new LinkedHashMap<>();
        final Map<String, OkHttpClient> clients = new LinkedHashMap<>();

        Host(String workerGroupId, String host, Map<String, ProviderConfig> providers, Consumption consumption, OfficialQuotas quotas) {
            try {
                if (quotas != null) {
                    providers.forEach((id, p) -> quotas.validate(host, id, p.quota()));
                    quotas.install(host, providers, id -> true);
                }
                providers.forEach((id, p) -> {
                    var http = MessagesProvider.http();
                    clients.put(id, http);
                    workers.put(id, workers(workerGroupId, host, id, p, http, consumption));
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
