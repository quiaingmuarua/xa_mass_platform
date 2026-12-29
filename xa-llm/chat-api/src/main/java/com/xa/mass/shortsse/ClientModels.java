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

    static ChatResources.Model resolve(Consumption.Scope scope, Map<String, String> desktop, String name) {
        if (desktop == null) return scope.catalog().names().get(name);
        var id = desktop.get(name);
        if (id == null) return null;
        var model = scope.catalog().names().get(id);
        return model != null && id.equals(model.modelId()) ? model : null;
    }

    static boolean allows(ChatResources.Model model, boolean coding, Consumption.Scope scope) {
        return model != null && denial(model, coding, scope) == null;
    }

    // Explain the existing checks, using the same snapshot as model discovery.
    static String denial(ChatResources.Model model, boolean coding, Consumption.Scope scope) {
        if (scope == null) return "key_required";
        var definition = scope.directory().actualModels().get(model.modelId());
        if (definition != null && definition.video()) return "model_not_granted";
        if (scope.group() == null) return "group_required";
        if (!scope.group().enabled()) return "group_disabled";
        if (scope.channel(model.modelId()) == null) {
            var maker = scope.maker(model.modelId());
            return maker != null && !scope.key().assignments().containsKey(maker)
                    ? "channel_required" : "model_not_granted";
        }
        return model.codingOnly() && !coding ? "coding_only" : null;
    }
}
