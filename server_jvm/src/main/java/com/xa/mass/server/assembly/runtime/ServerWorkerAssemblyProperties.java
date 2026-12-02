package com.xa.mass.server.assembly.runtime;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(
        prefix = "xa.mass.worker-assembly",
        ignoreUnknownFields = false
)
public record ServerWorkerAssemblyProperties(
        @DefaultValue("{}") String groupConfigJson,
        FixedWindowBindingsProperties fixedWindow,
        TargetPoolBindingsProperties targetPools,
        FeedbackProjectionsProperties feedbackProjections
) {

    public ServerWorkerAssemblyProperties(String groupConfigJson, FixedWindowBindingsProperties fixedWindow) {
        this(groupConfigJson, fixedWindow, null, null);
    }

    @ConstructorBinding
    public ServerWorkerAssemblyProperties {
        requireJsonObjectText(groupConfigJson, "group-config-json");
        fixedWindow = fixedWindow == null ? new FixedWindowBindingsProperties(null, null) : fixedWindow;
        targetPools = targetPools == null ? new TargetPoolBindingsProperties(null, null) : targetPools;
        feedbackProjections = feedbackProjections == null ? new FeedbackProjectionsProperties(null) : feedbackProjections;
    }

    private static void requireJsonObjectText(
            String value,
            String name
    ) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    name + " must contain a JSON object"
            );
        }
    }
}
