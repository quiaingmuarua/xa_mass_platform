package com.xa.mass.worker.javase;

import com.xa.mass.server.delivery.adapter.builtin.BuiltInWorkers;
import okhttp3.OkHttpClient;

/** Worker registration coordinates are independent of the storage backend. */
final class BuiltInChatHost {
    private BuiltInChatHost() {}

    static BuiltInWorkers workers(String group, String host, String id, ProviderConfig p, OkHttpClient http,
                                  Consumption consumption) {
        boolean eligible = consumption == null || consumption.trusted(p.upstream());
        if (!eligible)
            throw new ManagedBuiltInChatHost.Failure(409, "channel_unqualified");
        var definition = p.upstream().channel.video()
                ? new SeedanceHandler(p.upstream(), http).definition()
                : new ChatStreamingHandler(p.upstream(), http, new ChatStreamingHandler.Calls()).definition();
        String prefix = host + "/" + id;
        return BuiltInWorkers.streaming("xa-llm/" + prefix, group, p.count(),
                ordinal -> p.upstream().properties(prefix + "/" + ordinal, ordinal), definition);
    }
}
