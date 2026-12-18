package com.xa.mass.kernel.pacer.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xa.mass.kernel.pacer.KernelPacerRuntime.PolicyPreset;
import java.util.List;
import org.junit.jupiter.api.Test;

class DispatchConvergenceRuntimeTest {

    @Test
    void keepsFiniteAssignmentPresetValuesInsideTheDispatchPackage() {
        assertAssignment(PolicyPreset.DEFAULT, 100, 50);
        assertAssignment(PolicyPreset.SERVICEABILITY_DEFAULT, 100, 50);
        assertAssignment(PolicyPreset.SCENARIO_LAB, 20, 20);
        assertAssignment(PolicyPreset.RUNTIME_BOUNDARY_PROOF, 100, 50);
    }

    @Test
    void runtimeBoundaryFixesTheMinimumAgeWhileOtherPresetsAllowTheFullRange() {
        assertEquals(1_000, DispatchConvergenceRuntime
                .maxCandidateAgeMillisForPreset(PolicyPreset.RUNTIME_BOUNDARY_PROOF));
        for (PolicyPreset preset : List.of(PolicyPreset.DEFAULT,
                PolicyPreset.SERVICEABILITY_DEFAULT, PolicyPreset.SCENARIO_LAB)) {
            assertEquals(30_000, DispatchConvergenceRuntime
                    .maxCandidateAgeMillisForPreset(preset));
        }
    }

    @Test
    void keepsFiniteServiceabilityPresetValuesInsideTheDispatchPackage() {
        WorkerServiceabilityDispatchConfig recoveryOnly =
                DispatchConvergenceRuntime.serviceabilityConfigForPreset(
                        PolicyPreset.DEFAULT,
                        0
                );
        assertFalse(recoveryOnly.hotProbeEnabled());
        assertEquals(0, recoveryOnly.hotEligibilityFloorMillis());
        assertEquals(1_000, recoveryOnly.intervalMillis());
        assertEquals(15_000, recoveryOnly.recheckDelayMillis());
        assertThrows(IllegalArgumentException.class, () ->
                DispatchConvergenceRuntime.serviceabilityConfigForPreset(
                        PolicyPreset.DEFAULT,
                        1
                ));

        assertServiceability(PolicyPreset.SERVICEABILITY_DEFAULT, 15_000, 60_000);
        assertServiceability(PolicyPreset.SCENARIO_LAB, 15_000, 60_000);
        assertServiceability(PolicyPreset.RUNTIME_BOUNDARY_PROOF, 10, 10);
    }

    private static void assertAssignment(
            PolicyPreset preset,
            long expectedInterval,
            long expectedDispatchInterval
    ) {
        AssignmentDispatchConfig config =
                DispatchConvergenceRuntime.assignmentConfigForPreset(preset);
        assertEquals(
                expectedInterval,
                config.taskInitializationIntervalMillis()
        );
        assertEquals(
                expectedDispatchInterval,
                config.taskDispatchIntervalMillis()
        );
    }

    private static void assertServiceability(
            PolicyPreset preset,
            long expectedRecheckDelay,
            long expectedHotStaleAfter
    ) {
        WorkerServiceabilityDispatchConfig config =
                DispatchConvergenceRuntime.serviceabilityConfigForPreset(
                        preset,
                        12_300
                );
        assertTrue(config.hotProbeEnabled());
        assertEquals(12_300, config.hotEligibilityFloorMillis());
        assertEquals(1_000, config.intervalMillis());
        assertEquals(
                expectedRecheckDelay,
                config.recheckDelayMillis()
        );
        assertEquals(expectedHotStaleAfter, config.hotProbeStaleAfterMillis());
        assertEquals(
                List.of("system-polling"),
                config.probeExcludedEndpointManagerIds()
        );
    }
}
