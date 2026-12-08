package com.xa.mass.server.api.v1.contract.runtimeview;

import com.xa.mass.workermatching.QualityThreshold;
import java.math.BigDecimal;
import org.jspecify.annotations.Nullable;

public record QualityThresholdView(
        String scoreProperty,
        BigDecimal minScore,
        @Nullable BigDecimal maxScore
) {
    public static @Nullable QualityThresholdView from(@Nullable QualityThreshold threshold) {
        if (threshold == null) {
            return null;
        }
        return new QualityThresholdView(threshold.scoreProperty(), threshold.minScore(), threshold.maxScore());
    }
}
