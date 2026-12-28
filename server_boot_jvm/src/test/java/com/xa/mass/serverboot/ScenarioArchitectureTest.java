package com.xa.mass.serverboot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ScenarioArchitectureTest {
    @Test void postgresSqlStaysWithAuthorizedOwners() throws Exception {
        Path batchChecks = Path.of("../scenarios/batch-checks-jvm");
        assertThat(Files.readString(batchChecks.resolve("build.gradle"))).doesNotContain("com.h2database", "spring-boot-starter-jdbc");
        try (var paths = Files.walk(batchChecks.resolve("src/main/java"))) {
            for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                var source = Files.readString(path);
                assertThat(source).doesNotContain("org.h2.", "jdbc:sqlite:", "platform.pools", "platform.projects", "llm.settings");
                if (!Set.of("BatchCheckConfigurationStore.java","BatchCheckScenarioConfiguration.java","BatchChargeStore.java")
                        .contains(path.getFileName().toString())) assertThat(source).doesNotContain("java.sql.");
            }
        }
        for (String module : Set.of("kernel_jvm", "kernel_pacer_jvm", "worker_matching_jvm", "server_jvm", "server_boot_jvm")) {
            Path directory = Path.of("..", module);
            assertThat(Files.readString(directory.resolve("build.gradle"))).doesNotContain("com.h2database", "spring-boot-starter-jdbc");
            try (var paths = Files.walk(directory.resolve("src/main/java"))) {
                for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String source = Files.readString(path);
                    assertThat(source).as(path.toString()).doesNotContain("org.h2.", "BatchCheckConfigurationStore");
                    String normalizedPath = path.toString().replace('\\', '/');
                    boolean allowedSqlOwner = module.equals("server_jvm")
                            && (normalizedPath.contains("/task/history/")
                                    || normalizedPath.contains("/assembly/controlplane/")
                                    || normalizedPath.endsWith("/user/UserDirectory.java")
                                    || normalizedPath.endsWith("/user/Enrollments.java")
                                    || normalizedPath.endsWith("/credits/UsdCredits.java")
                                    || normalizedPath.endsWith("/user/PostgresUserDirectoryStore.java")
                                    || normalizedPath.endsWith("/project/PostgresProjectDirectoryStore.java")
                                    || normalizedPath.endsWith("/pool/PostgresPoolDirectoryStore.java"));
                    if (!allowedSqlOwner && !normalizedPath.endsWith("/serverboot/ChatConfiguration.java"))
                        assertThat(source).as(path.toString()).doesNotContain("java.sql.");
                }
            }
        }
    }

    @Test void messageRulesAndViewsDoNotDependOnTheApplicationCoordinator() throws Exception {
        Path root = Path.of("../scenarios/message-campaigns-jvm/src/main/java/com/xa/mass/scenario/messages");
        for (String file : Set.of("MessageInputs.java", "MessageSpecification.java", "MessageRecipientFile.java",
                "MessageViews.java", "MessageError.java"))
            assertThat(Files.readString(root.resolve(file))).as(file)
                    .doesNotContain("MessageTaskService", "SmartLifecycle", "OperationGuard", "TaskCreationService",
                            "TaskLifecycleService", "org.springframework");
    }

    @Test void llmConsumesServerServicesAndSharedAssignmentInputs() throws Exception {
        Path root = Path.of("../xa-llm/chat-api/src/main/java");
        try (var paths = Files.walk(root)) {
            for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                assertThat(withoutAssignmentInputs(Files.readString(path))).as(path.toString()).doesNotContain(
                        "com.xa.mass.workermatching", "com.xa.mass.kernel", "com.xa.mass.workerdelivery",
                        "io.lettuce", "org.springframework.data.redis", "io.netty.");
            }
        }
    }

    private static String withoutAssignmentInputs(String source) {
        return source.replace("com.xa.mass.kernel.assignment.RefillTarget", "public-refill-target-contract")
                .replace("com.xa.mass.kernel.assignment.EligibilityQuery", "public-refill-query-contract")
                .replace("com.xa.mass.kernel.assignment.WorkerQuery", "public-item-query-contract");
    }

    @Test void scenariosUseOnlyTheirExistingServerApplicationCapabilities() throws Exception {
        var allowed = Map.of(
                "batch-checks-jvm", Set.of("api.TaskCallerHttpConfiguration.Capability", "assembly.controlplane.RuntimeDatabase","task.access.TaskCaller", "project.ProjectDirectory", "project.ProjectTaskQueryService", "project.ProjectDefinition", "project.ProjectWorkerRequirements",
                        "project.ProjectWorkerRequirementsVerifier", "project.TargetPoolAdmissionService",
                        "task.TaskCreationService", "task.TaskCreationUnconfirmedException", "task.TaskDataService", "task.directory.TaskUserId",
                        "task.history.TaskHistoryService", "task.result.TaskResultRecord",
                        "credits.CreditModels", "credits.CreditModels.BusinessCharge", "task.credit.TaskCreditService.Charge","task.credit.TaskCreditService.Payment","task.credit.TaskCreditStartStore.Start",
                        "credits.UsdCredits", "error.ServerErrorCode", "error.ServerException",
                        "task.FiniteTaskApprovalAdmission", "task.credit.TaskCreditConfirmation",
                        "task.credit.TaskCreditService", "task.directory.TaskAttribution",
                        "operation.OperationGuard", "operation.OperationAlreadyRunningException", "task.result.TaskResultsExportService", "api.v1.contract.ActionOutcome", "api.v1.contract.task.TaskItemResultResponse", "api.v1.contract.task.TaskCreateRequest",
                        "api.v1.contract.task.TaskCreateResponse", "api.v1.contract.task.TaskItemRequest",
                        "api.v1.contract.task.TaskItemResultStatus"),
                "message-campaigns-jvm", Set.of("api.TaskCallerHttpConfiguration.Capability", "task.access.TaskCaller", "project.ProjectDirectory",
                        "project.ProjectDefinition", "project.ProjectWorkerRequirements", "operation.OperationGuard", "error.ServerException", "api.v1.contract.ActionOutcome",
                        "project.ProjectTaskQueryService", "task.TaskCreationUnconfirmedException",
                        "task.TaskCreationService", "task.TaskDataService", "task.history.TaskHistoryService", "error.ServerErrorCode",
                        "api.v1.contract.task.TaskCreateRequest", "api.v1.contract.task.TaskItemRequest",
                        "api.v1.contract.task.TaskItemResultResponse", "api.v1.contract.task.TaskItemResultStatus"));
        var imports = Pattern.compile("import\\s+com\\.xa\\.mass\\.server\\.([\\w.*]+)\\s*;");
        for (var module : allowed.entrySet()) {
            Path directory = Path.of("../scenarios", module.getKey());
            assertThat(Files.readString(directory.resolve("build.gradle")))
                    .contains("id 'java-library'", "implementation project(':server_jvm')")
                    .doesNotContain("id 'org.springframework.boot'", "project(':server_boot_jvm')",
                            "project(':distribution:", "project(':scenarios:");
            if ("message-campaigns-jvm".equals(module.getKey()))
                assertThat(Files.readString(directory.resolve("build.gradle")))
                        .contains("implementation project(':worker_matching_jvm')");
            if (module.getKey().equals("batch-checks-jvm"))
                assertThat(Files.readString(directory.resolve("build.gradle")))
                        .doesNotContain("project(':worker_matching_jvm')");
            try (var paths = Files.walk(directory.resolve("src/main/java"))) {
                for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String source = Files.readString(path);
                    String checked = switch (module.getKey()) {
                        case "batch-checks-jvm" -> source.replace("com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor", "public-readonly-task-descriptor");
                        case "message-campaigns-jvm" -> source.replaceAll("com\\.xa\\.mass\\.workermatching\\.QualifiedCountryDefinition\\b", "public-qualified-country-contract");
                        default -> source;
                    };
                    assertThat(withoutAssignmentInputs(checked)).as(path.toString()).doesNotContain("SpringApplication", "@Profile",
                            "public static void main(", "com.xa.mass.serverboot", "io.lettuce",
                            "org.springframework.data.redis", "com.xa.mass.kernel", "com.xa.mass.workermatching",
                            "java.net.http", "RestClient", "WebClient");
                    var matcher = imports.matcher(source);
                    while (matcher.find()) assertThat(module.getValue()).as(path.toString()).contains(matcher.group(1));
                }
            }
        }
    }
}
