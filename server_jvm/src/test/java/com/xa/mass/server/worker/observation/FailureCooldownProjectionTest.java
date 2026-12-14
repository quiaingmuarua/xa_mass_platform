package com.xa.mass.server.worker.observation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.xa.mass.server.assembly.runtime.FeedbackProjectionsProperties;
import com.xa.mass.server.assembly.runtime.FixedWindowBindingsProperties;
import com.xa.mass.server.assembly.runtime.TargetPoolBindingsProperties;
import com.xa.mass.workermatching.MatchingGroup;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FailureCooldownProjectionTest {

    @Test
    void triggersCooldownAtThresholdAndResetsStreakOnSuccessWithoutClearingActiveCooldown() {
        var projection = new FailureCooldownProjection(2, 30_000L, "failStreak", "cooldownUntil");

        // 1st failure: streak=1, no cooldown yet
        var p1 = projection.projectFailure(Map.of(), List.of(100_000L));
        assertThat(p1).containsExactlyInAnyOrderEntriesOf(Map.of("failStreak", 1L));

        // 2nd failure: streak=2 >= threshold -> cooldownUntil = 105_000 + 30_000 = 135_000
        var p2 = projection.projectFailure(Map.of("failStreak", 1L), List.of(105_000L));
        assertThat(p2).containsExactlyInAnyOrderEntriesOf(Map.of(
                "failStreak", 2L,
                "cooldownUntil", 135_000L
        ));

        // Older out-of-order failure must not reduce existing cooldownUntil
        var p3 = projection.projectFailure(Map.of("failStreak", 2L, "cooldownUntil", 135_000L), List.of(101_000L));
        assertThat(p3).containsExactlyInAnyOrderEntriesOf(Map.of("failStreak", 3L));

        // Success resets streak to 0 without touching cooldownUntil
        var p4 = projection.projectSuccess(Map.of("failStreak", 3L, "cooldownUntil", 135_000L), List.of(110_000L));
        assertThat(p4).containsExactlyInAnyOrderEntriesOf(Map.of("failStreak", 0L));

        // Happy-path success with streak already 0 emits empty patch (zero Redis write)
        assertThat(projection.projectSuccess(Map.of("failStreak", 0L), List.of(115_000L))).isEmpty();
        assertThat(projection.projectSuccess(Map.of(), List.of(115_000L))).isEmpty();
    }

    @Test
    void decoupledBindingsAllowMultipleProjectionsOnSameEventAndSharedReadTargetPool() {
        var targetPools = new TargetPoolBindingsProperties(
                Map.of(
                        "app-target",
                        new TargetPoolBindingsProperties.Pool(
                                "worker.app.target",
                                List.of(
                                        new TargetPoolBindingsProperties.Dimension("country", "worker", "country", true, null),
                                        new TargetPoolBindingsProperties.Dimension("device", "worker", "device", true, true)
                                ),
                                new TargetPoolBindingsProperties.FixedWindow("lastAt", "winCount", 60_000L, 5L),
                                "cooldownUntil"
                        )
                ),
                Map.of(
                        "app-a-sim",
                        new TargetPoolBindingsProperties.Group(
                                Map.of("app-target", new TargetPoolBindingsProperties.Limits(null, 8L))
                        )
                )
        );
        var feedback = new FeedbackProjectionsProperties(
                Map.of(
                        "app-a-sim",
                        new FeedbackProjectionsProperties.Group(
                                List.of(new FeedbackProjectionsProperties.AssignmentWindow(
                                        "lastAt", "winCount", 60_000L, List.of("app.check"))),
                                List.of(new FeedbackProjectionsProperties.FailureCooldown(
                                        "failStreak", "cooldownUntil", 2, 30_000L, List.of("app.check")))
                        )
                )
        );

        var bindings = new WorkerGroupBindings(
                Map.of("app-a-sim", new MatchingGroup(Set.of("any"), Set.of("worker.any"))),
                new FixedWindowBindingsProperties(null, null),
                List.of(),
                targetPools,
                feedback,
                List.of()
        );

        assertThat(bindings.matchingGroups().get("app-a-sim").pools()).containsExactlyInAnyOrder("any", "app-target");
        assertThat(bindings.matchingGroups().get("app-a-sim").functions())
                .containsExactlyInAnyOrder("worker.any", "worker.app.target");
        assertThat(bindings.targetPoolDefinitions()).hasSize(1);
        var dimensions = bindings.targetPoolDefinitions().getFirst().dimensions();
        assertThat(dimensions.getFirst().multiValue()).isFalse();
        assertThat(dimensions.getLast().multiValue()).isTrue();
        assertThat(bindings.group("app-a-sim").targetPools().getFirst().dimensions().getLast().multiValue()).isTrue();
        assertThat(bindings.targetPoolDefinitions().get(0).fixedWindow().limitsByGroup().get("app-a-sim").maxCount())
                .isEqualTo(8L);
        assertThat(bindings.projections()).extracting(WorkerPropertyProjection::observationEventName)
                .containsExactlyInAnyOrder("worker.assigned", "worker.execution.failed", "worker.execution.succeeded");
        assertThat(bindings.group("app-a-sim").targetPools()).hasSize(1);
        assertThat(bindings.group("app-a-sim").feedbackProjections()).hasSize(2);

        // Overlapping write fields across two feedback projections still fail fast at assembly
        var collidingFeedback = new FeedbackProjectionsProperties(
                Map.of(
                        "app-a-sim",
                        new FeedbackProjectionsProperties.Group(
                                List.of(new FeedbackProjectionsProperties.AssignmentWindow(
                                        "sharedField", "winCount", 60_000L, List.of("app.check"))),
                                List.of(new FeedbackProjectionsProperties.FailureCooldown(
                                        "sharedField", "cooldownUntil", 2, 30_000L, List.of("app.check")))
                        )
                )
        );
        assertThatThrownBy(() -> new WorkerGroupBindings(
                Map.of(), new FixedWindowBindingsProperties(null, null), List.of(),
                new TargetPoolBindingsProperties(null, null), collidingFeedback, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("overlapping feedback Platform Properties fields");
    }
}
