package com.xa.mass.scenario.batchchecks;

import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectWorkerRequirements;
import com.xa.mass.server.project.ProjectWorkerRequirementsVerifier;
import com.xa.mass.server.project.ProjectTaskQueryService;
import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.task.TaskCreationService;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.task.result.TaskResultsExportService;
import com.xa.mass.workerdelivery.json.Jsons;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import com.xa.mass.server.assembly.controlplane.RuntimeDatabase;
import java.time.Clock;
import java.util.*;

@Configuration(proxyBeanMethods = false)
@Import({BatchCheckController.class, BatchCheckHistoryController.class})
@EnableConfigurationProperties(BatchCheckConfigurationProperties.class)
public class BatchCheckScenarioConfiguration {
    @Bean BatchCheckContract registrationContract() { return BatchCheckContracts.registration(); }
    @Bean BatchCheckContract simulatedRegistrationContract() { return BatchCheckContracts.simulatedRegistration(); }
    @Bean BatchCheckContract originalCarrierContract() { return BatchCheckContracts.originalCarrier(); }
    @Bean BatchCheckContract uint32PrimeContract() { return BatchCheckContracts.uint32Prime(); }
    @Bean BatchCheckContract md5PrefixContract() { return BatchCheckContracts.md5Prefix(); }
    @Bean BatchCheckContract stringDigestMd5PrefixContract() { return BatchCheckContracts.stringDigestMd5Prefix(); }
    @Bean BatchCheckContract originalCarrierBatchContract() { return BatchCheckContracts.originalCarrierBatch(); }
    @Bean BatchCheckContract md5PrefixBatchContract() { return BatchCheckContracts.md5PrefixBatch(); }
    @Bean BatchCheckContracts batchCheckContracts(List<BatchCheckContract> definitions) { return new BatchCheckContracts(definitions); }

    @Bean
    BatchCheckConfigurationStore batchCheckConfigurationStore(RuntimeDatabase database, BatchCheckContracts contracts)
            throws java.sql.SQLException {
        return new BatchCheckConfigurationStore(database, contracts);
    }

    public static void initialize(java.sql.Connection connection, String document) throws java.sql.SQLException {
        BatchCheckConfigurationStore.initialize(connection, document, standardContracts());
    }

    public static void migratePrices(java.sql.Connection connection) throws java.sql.SQLException {
        BatchCheckConfigurationStore.migratePrices(connection,standardContracts());
    }

    public static void transfer(java.sql.Connection connection, String document, boolean verify)
            throws java.sql.SQLException {
        BatchCheckConfigurationStore.transfer(connection, document, standardContracts(), verify);
    }

    private static BatchCheckContracts standardContracts() {
        var standard = new BatchCheckScenarioConfiguration();
        return new BatchCheckContracts(List.of(
                standard.registrationContract(), standard.simulatedRegistrationContract(),
                standard.originalCarrierContract(), standard.uint32PrimeContract(), standard.md5PrefixContract(),
                standard.stringDigestMd5PrefixContract(), standard.originalCarrierBatchContract(),
                standard.md5PrefixBatchContract()));
    }

    @Bean
    BatchCheckConfigurationStore.Snapshot batchCheckEffectiveConfiguration(BatchCheckConfigurationStore store) {
        return store.effective();
    }

    @Bean
    ProjectDefinition batchCheckProject(BatchCheckConfigurationStore.Snapshot config) {
        return projectDefinitionFor(config.configuration());
    }

    static ProjectDefinition projectDefinitionFor(BatchCheckSettings settings) {
        var groupsByPool = new LinkedHashMap<String, LinkedHashSet<String>>();
        var targetedFunctionsByGroup = new LinkedHashMap<String, LinkedHashSet<String>>();
        for (var app : settings.checks().values()) {
            var refill = app.execution().refill();
            if (refill.isEmpty()) {
                targetedFunctionsByGroup
                        .computeIfAbsent(app.workerGroupId(), ignored -> new LinkedHashSet<>())
                        .add(app.execution().workerSelector().executorName());
            } else {
                for (var target : refill) {
                    groupsByPool
                            .computeIfAbsent(target.poolName(), ignored -> new LinkedHashSet<>())
                            .add(app.workerGroupId());
                }
            }
        }
        var poolBindings = groupsByPool.entrySet().stream()
                .map(entry -> ProjectDefinition.PoolBinding.forGroups(entry.getKey(), List.copyOf(entry.getValue())))
                .toList();
        var targetedBindings = targetedFunctionsByGroup.entrySet().stream()
                .map(entry -> ProjectDefinition.TargetedBinding.of(List.of(entry.getKey()), List.copyOf(entry.getValue())))
                .toList();
        return new ProjectDefinition(BatchCheckTaskService.PROJECT, poolBindings, targetedBindings, BatchCheckTaskService.PROJECT);
    }

    @Bean
    ProjectWorkerRequirements batchCheckRequirements(BatchCheckConfigurationStore.Snapshot config) {
        return requirementsFor(config.configuration());
    }

    static ProjectWorkerRequirements requirementsFor(BatchCheckSettings settings) {
        var groups = new LinkedHashMap<String, ProjectWorkerRequirements.Resources>();
        for (var app : settings.checks().values()) {
            var pools = new LinkedHashSet<String>();
            app.execution().refill().forEach(target -> pools.add(target.poolName()));
            var events = new LinkedHashSet<>(Set.of(app.execution().eventCode()));
            var functions = new LinkedHashSet<>(Set.of(app.execution().workerSelector().executorName()));
            var existing = groups.get(app.workerGroupId());
            if (existing != null) {
                events.addAll(existing.eventCodes()); pools.addAll(existing.pools()); functions.addAll(existing.functions());
            }
            groups.put(app.workerGroupId(), new ProjectWorkerRequirements.Resources(events, pools, functions));
        }
        return new ProjectWorkerRequirements("batch-checks", groups);
    }

    @Bean
    BatchCheckConfigurationActivator batchCheckConfigurationActivator(
            BatchCheckConfigurationStore store,
            ProjectDirectory projects,
            ObjectProvider<ProjectWorkerRequirementsVerifier> verifierProvider,
            ObjectProvider<TargetPoolAdmissionService> targetPoolsProvider) {
        return expectedFingerprint -> store.activate(expectedFingerprint, settings -> {
            var verifier = verifierProvider.getIfAvailable();
            if (verifier == null) {
                throw BatchCheckConfigurationException.unavailable("activate",
                        new IllegalStateException("ProjectWorkerRequirementsVerifier unavailable"));
            }
            verifier.verify(requirementsFor(settings));
            var targetPools = targetPoolsProvider.getIfAvailable();
            if (targetPools != null) {
                for (var entry : settings.checks().entrySet()) {
                    String checkId = entry.getKey();
                    var check = entry.getValue();
                    try {
                        targetPools.normalizeRefill(check.workerGroupId(), check.execution().refill());
                        var normalizedSelector = targetPools.normalizeQuery(
                                check.workerGroupId(), check.execution().workerSelector());
                        if (Jsons.toJson(BatchCheckSettings.selectorMap(normalizedSelector)).length() > 4096) {
                            throw new IllegalArgumentException("workerSelector 超出 Task metadata 4096 字符限制");
                        }
                    } catch (IllegalArgumentException invalid) {
                        throw new IllegalArgumentException("检查项 " + checkId + " 宿主准入校验失败：" + invalid.getMessage(), invalid);
                    }
                }
            }
        }, settings -> {
            var definition = projectDefinitionFor(settings);
            projects.replaceProjectBindings(
                    BatchCheckTaskService.PROJECT,
                    BatchCheckTaskService.PROJECT,
                    definition.poolBindings(),
                    definition.targetedBindings());
        });
    }

    @Bean
    BatchChargeStore batchCharges(RuntimeDatabase database, com.xa.mass.server.credits.UsdCredits credits) {
        return new BatchChargeStore(database, credits);
    }

    @Bean
    com.xa.mass.server.task.credit.TaskCreditService checkPayments(
            com.xa.mass.server.task.credit.TaskCreditStartStore starts, BatchChargeStore charges,
            com.xa.mass.server.user.UserDirectory users) {
        return new com.xa.mass.server.task.credit.TaskCreditService(starts,charges,users);
    }

    @Bean
    BatchCheckCredits batchCheckCredits(TaskDataService data, com.xa.mass.server.task.credit.TaskCreditService starts,
            com.xa.mass.server.credits.UsdCredits accounts, ProjectTaskQueryService queries,
            OperationGuard operations, BatchCheckContracts contracts) {
        return new BatchCheckCredits(data, starts, accounts, queries, operations, contracts);
    }

    @Bean(destroyMethod = "close")
    BatchCheckTaskService batchChecks(ProjectDirectory projects, ProjectTaskQueryService queries,
                                  TaskCreationService creation, TaskDataService data,
                                  OperationGuard operations, TaskResultsExportService exports,
                                  BatchCheckConfigurationStore store, BatchCheckContracts contracts,
                                  BatchCheckCredits credits, ObjectProvider<TargetPoolAdmissionService> targetPools) {
        return new BatchCheckTaskService(projects, queries, creation, data, operations, exports,
                () -> store.effective().configuration(), contracts, credits, targetPools.getIfAvailable(), Clock.systemUTC());
    }

    @FunctionalInterface
    interface BatchCheckConfigurationActivator {
        Map<String, Object> activate(String expectedFingerprint);
    }
}
