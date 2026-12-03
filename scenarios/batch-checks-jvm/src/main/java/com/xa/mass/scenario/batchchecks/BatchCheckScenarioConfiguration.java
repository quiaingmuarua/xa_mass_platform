package com.xa.mass.scenario.batchchecks;

import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.project.ProjectDefinition;
import com.xa.mass.server.project.ProjectWorkerRequirements;
import com.xa.mass.server.project.ProjectTaskQueryService;
import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.task.TaskCreationService;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.task.result.TaskResultsExportService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ResourceLoader;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.io.UncheckedIOException;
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

    @Bean(destroyMethod = "close")
    BatchCheckConfigurationStore batchCheckConfigurationStore(BatchCheckConfigurationProperties properties, ResourceLoader resources, BatchCheckContracts contracts) {
        return new BatchCheckConfigurationStore(Path.of(properties.configuration().path()), () -> {
            try (var input = resources.getResource(properties.configuration().seed()).getInputStream()) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            } catch (java.io.IOException failure) { throw new UncheckedIOException(failure); }
        }, contracts);
    }

    @Bean
    BatchCheckConfigurationStore.Snapshot batchCheckEffectiveConfiguration(BatchCheckConfigurationStore store) {
        return store.effective();
    }

    @Bean
    ProjectDefinition batchCheckProject(BatchCheckConfigurationStore.Snapshot config) {
        return new ProjectDefinition("batch-checks", config.configuration().workerGroupIds(), "batch-checks");
    }

    @Bean
    ProjectWorkerRequirements batchCheckRequirements(BatchCheckConfigurationStore.Snapshot config) {
        var groups = new LinkedHashMap<String, ProjectWorkerRequirements.Resources>();
        for (var app : config.configuration().checks().values()) {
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
    BatchCheckCredits batchCheckCredits(TaskDataService data, com.xa.mass.server.task.credit.TaskCreditService starts,
            com.xa.mass.server.credits.CreditService accounts, ProjectTaskQueryService queries,
            OperationGuard operations, BatchCheckContracts contracts) {
        return new BatchCheckCredits(data, starts, accounts, queries, operations, contracts);
    }

    @Bean(destroyMethod = "close")
    BatchCheckTaskService batchChecks(ProjectDirectory projects, ProjectTaskQueryService queries,
                                  TaskCreationService creation, TaskDataService data,
                                  OperationGuard operations, TaskResultsExportService exports,
                                  BatchCheckConfigurationStore.Snapshot config, BatchCheckContracts contracts,
                                  BatchCheckCredits credits, ObjectProvider<TargetPoolAdmissionService> targetPools) {
        return new BatchCheckTaskService(projects, queries, creation, data, operations, exports,
                config.configuration(), contracts, credits, targetPools.getIfAvailable());
    }
}
