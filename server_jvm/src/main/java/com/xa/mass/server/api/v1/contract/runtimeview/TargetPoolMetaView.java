package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

public record TargetPoolMetaView(
        List<DimensionView> dimensions,
        WorkerGroupBindings.@Nullable TargetPoolWindow fixedWindow,
        @Nullable String cooldownUntilProperty,
        @Nullable QualityThresholdView quality
) {
    public record DimensionView(String name, String source, String propertyKey, boolean required, boolean multiValue) {}

    public TargetPoolMetaView(
            List<DimensionView> dimensions,
            WorkerGroupBindings.@Nullable TargetPoolWindow fixedWindow,
            @Nullable String cooldownUntilProperty
    ) {
        this(dimensions, fixedWindow, cooldownUntilProperty, null);
    }

    public TargetPoolMetaView {
        dimensions = List.copyOf(dimensions);
    }

    public static @Nullable TargetPoolMetaView from(
            WorkerMatchingCatalog.@Nullable TargetPoolMeta meta,
            WorkerGroupBindings.@Nullable TargetPoolView bindingView
    ) {
        if (meta == null && bindingView == null) {
            return null;
        }
        List<DimensionView> dims = meta != null
                ? meta.dimensions().stream()
                        .map(d -> new DimensionView(
                                d.name(), d.source().name().toLowerCase(Locale.ROOT), d.propertyKey(), d.required(), d.multiValue()))
                        .toList()
                : bindingView.dimensions().stream()
                        .map(d -> new DimensionView(d.name(), d.source(), d.propertyKey(), d.required(), d.multiValue()))
                        .toList();
        String cooldown = meta != null ? meta.cooldownUntilProperty() : bindingView.cooldownUntilProperty();
        WorkerGroupBindings.TargetPoolWindow window = bindingView == null ? null : bindingView.fixedWindow();
        QualityThresholdView quality = meta == null ? null : QualityThresholdView.from(meta.quality());
        return new TargetPoolMetaView(dims, window, cooldown, quality);
    }
}
