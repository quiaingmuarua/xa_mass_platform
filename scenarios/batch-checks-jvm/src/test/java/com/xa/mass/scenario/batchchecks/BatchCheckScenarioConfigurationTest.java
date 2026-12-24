package com.xa.mass.scenario.batchchecks;

import com.xa.mass.server.api.v1.contract.task.TaskCreateResponse;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.project.ProjectAssemblyProperties;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.project.ProjectTaskQueryService;
import com.xa.mass.server.project.ProjectWorkerRequirementsVerifier;
import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.task.TaskCreationService;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.task.result.TaskResultsExportService;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class BatchCheckScenarioConfigurationTest {
    @TempDir Path tempDir;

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

    @Test @SuppressWarnings("unchecked")
    void hotActivationUpdatesProjectGroupsCatalogAndTaskCreationWithoutRestart() throws Exception {
        var configuration = new BatchCheckScenarioConfiguration();
        var contracts = BatchCheckTestSettings.contracts();
        try (var db = com.xa.mass.server.assembly.controlplane.PgFixture.open(tempDir)) {
            var store = BatchCheckConfigurationStoreTest.initialized(db);
            var projects = new ProjectDirectory(new ProjectAssemblyProperties(List.of()),
                    List.of(configuration.batchCheckProject(store.effective())));
            var verifier = mock(ProjectWorkerRequirementsVerifier.class);
            var targetPools = mock(TargetPoolAdmissionService.class);
            when(targetPools.normalizeRefill(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
            when(targetPools.normalizeQuery(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
            when(targetPools.targetPoolForFunction(anyString(), anyString())).thenReturn(Optional.empty());

            ObjectProvider<ProjectWorkerRequirementsVerifier> verifierProvider = mock(ObjectProvider.class);
            when(verifierProvider.getIfAvailable()).thenReturn(verifier);
            ObjectProvider<TargetPoolAdmissionService> targetPoolsProvider = mock(ObjectProvider.class);
            when(targetPoolsProvider.getIfAvailable()).thenReturn(targetPools);

            var activator = configuration.batchCheckConfigurationActivator(store, projects, verifierProvider, targetPoolsProvider);
            var creation = mock(TaskCreationService.class);
            when(creation.createForRequest(any(), eq("batch-checks"), any(), anyString()))
                    .thenReturn(new TaskCreateResponse("hot-task-1"));
            var service = configuration.batchChecks(projects, mock(ProjectTaskQueryService.class), creation,
                    mock(TaskDataService.class), new OperationGuard(), mock(TaskResultsExportService.class),
                    store, contracts, mock(BatchCheckCredits.class), targetPoolsProvider);
            service.start();

            var initial = store.effective().configuration();
            var nextChecks = new LinkedHashMap<>(initial.checks());
            nextChecks.put("hot-extra-check", BatchCheckTestSettings.simulated("热激活新增", "extra-host-group"));
            var nextSettings = new BatchCheckSettings(initial.typeDefaults(), nextChecks);
            var saved = store.save(store.effective().fingerprint(), nextSettings.toMap());
            String newFp = (String) ((Map<?, ?>) saved.get("saved")).get("fingerprint");

            // Before activation: catalog & ProjectDirectory do not include hot-extra-check or extra-host-group
            assertThat((List<Map<String, Object>>) service.catalog().get("checks"))
                    .extracting(row -> row.get("checkId")).doesNotContain("hot-extra-check");
            assertThat(projects.require("batch-checks").workerGroupIds()).doesNotContain("extra-host-group");

            // Activate without restart
            var activated = activator.activate(newFp);
            assertThat(activated).containsEntry("restartRequired", false);
            assertThat(projects.require("batch-checks").workerGroupIds()).contains("extra-host-group");
            assertThat((List<Map<String, Object>>) service.catalog().get("checks"))
                    .extracting(row -> row.get("checkId")).contains("hot-extra-check");

            var caller = com.xa.mass.server.testing.TaskCallers.caller("admin1", "admin");
            var response = service.create(caller, Map.of(
                    "requestId", "hot-req-1", "checkId", "hot-extra-check", "country", "CN"));
            assertThat(response.taskId()).isEqualTo("hot-task-1");

            // Invalid TargetPool query rejected with 400 and leaves ProjectDirectory & catalog untouched
            when(targetPools.normalizeQuery(eq("bad-group"), any()))
                    .thenThrow(new IllegalArgumentException("unknown target dimension"));
            var badChecks = new LinkedHashMap<>(nextChecks);
            badChecks.put("bad-check", BatchCheckTestSettings.simulated("非法维度", "bad-group"));
            var badSaved = store.save(newFp, new BatchCheckSettings(initial.typeDefaults(), badChecks).toMap());
            String badFp = (String) ((Map<?, ?>) badSaved.get("saved")).get("fingerprint");
            assertThatThrownBy(() -> activator.activate(badFp))
                    .isInstanceOfSatisfying(BatchCheckConfigurationException.class, failure -> {
                        assertThat(failure.status).isEqualTo(400);
                        assertThat(failure.code).isEqualTo(BatchCheckConfigurationException.Code.ACTIVATION_DEPENDENCY_UNSATISFIED);
                    });
            assertThat(projects.require("batch-checks").workerGroupIds()).doesNotContain("bad-group");
            assertThat((List<Map<String, Object>>) service.catalog().get("checks"))
                    .extracting(row -> row.get("checkId")).doesNotContain("bad-check");
            service.close();
        }
    }
}
