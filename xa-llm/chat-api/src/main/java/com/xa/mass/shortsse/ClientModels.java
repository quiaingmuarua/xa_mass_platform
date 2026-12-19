package com.xa.mass.shortsse;

import com.xa.mass.worker.javase.Consumption;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import java.util.Map;

/** One request uses one definitions snapshot for both name resolution and channel eligibility. */
final class ClientModels {
    private ClientModels() {}

    static Map<String, String> desktop(Consumption.Scope scope, String maker) {
        if (scope == null) throw new Failure(404, "desktop_disabled");
        var mapping = scope.directory().desktopMappings().get(maker);
        if (mapping == null || !mapping.enabled()) throw new Failure(404, "desktop_disabled");
        return mapping.models();
    }

    static ChatResources.Model resolve(ChatChannel channel, Map<String, String> desktop, String name) {
        if (desktop == null) return channel.model(name);
        var id = desktop.get(name);
        if (id == null) return null;
        var model = channel.model(id);
        // A previously published actual ID can become a Native alias after a catalog change.
        return model != null && id.equals(model.modelId()) ? model : null;
    }

    static boolean allows(ChatResources.Model model, String user, boolean coding, Consumption.Scope scope) {
        return model != null && model.allows(user) && (!model.codingOnly() || coding)
                && (scope == null || scope.channel(model.modelId()) != null);
    }
}
