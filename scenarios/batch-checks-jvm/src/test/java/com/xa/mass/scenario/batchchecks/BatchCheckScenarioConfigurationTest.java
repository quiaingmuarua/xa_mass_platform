package com.xa.mass.scenario.batchchecks;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class BatchCheckScenarioConfigurationTest {
    @Test void sharedGroupUnionsOnlyTheChecksRequiredResources() {
        var original = BatchCheckTestSettings.settings();
        var checks = new java.util.LinkedHashMap<>(original.checks());
        var first = original.requireCheck("app-a-registration");
        checks.put("same-event", first);
        var carrier = original.requireCheck("original-carrier");
        checks.put("shared-carrier", new BatchCheckSettings.Check(carrier.label(), first.workerGroupId(), carrier.execution(), carrier.checkType(), carrier.parameters(), 1L));
        checks.put("second-window-event", new BatchCheckSettings.Check("Other registration", first.workerGroupId(),
                new BatchCheckSettings.Execution("extension.worker.other.registration", first.execution().refill(), first.execution().workerSelector(), 1),
                first.checkType(), first.parameters(), 1L));
        var settings = new BatchCheckSettings(original.typeDefaults(), checks);
        var configuration = new BatchCheckScenarioConfiguration();
        var snapshot = new BatchCheckConfigurationStore.Snapshot(settings);
        var resources = configuration.batchCheckRequirements(snapshot).requirementsByGroup().get("app-a-sim");
        assertThat(resources.eventCodes()).containsExactlyInAnyOrder("extension.worker.app.registration.check",
                "extension.worker.phonenumber.original-carrier.batch", "extension.worker.other.registration");
        assertThat(resources.pools()).containsExactlyInAnyOrder("any", "batch-check-target");
        assertThat(resources.functions()).containsExactlyInAnyOrder("worker.any", "worker.batch-check.target");
    }
}
