package com.xa.mass.server;

import com.xa.mass.server.worker.group.WorkerGroupRegistrationService;
import com.xa.mass.server.task.call.TaskRpcPreparationService;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.api.v1.contract.ActionOutcome;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultResponse;
import com.xa.mass.server.api.v1.contract.task.TaskItemResultStatus;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ServerArchitectureBoundaryTest {

    private static final Path SERVER_SOURCE = Path.of("src/main/java");
    private static final Path KERNEL_SOURCE = Path.of(
            "../kernel_jvm/src/main/java"
    );
    private static final Path PACER_SOURCE = Path.of(
            "../kernel_pacer_jvm/src/main/java"
    );
    private static final Path SERVER_PACKAGE = SERVER_SOURCE.resolve(
            "com/xa/mass/server"
    );
    private static final Path API_V1 = SERVER_PACKAGE.resolve("api/v1");
    private static final Path CONTROLLERS = API_V1.resolve("controller");
    private static final Path CONTRACTS = API_V1.resolve("contract");
    private static final Path SHARED_REDIS = SERVER_SOURCE.resolve(
            "com/xa/mass/server/assembly/redis"
    );
    private static final Path KERNEL_ASSEMBLY = SERVER_SOURCE.resolve(
            "com/xa/mass/server/assembly/kernel/"
                    + "KernelOwnerAssemblyConfiguration.java"
    );
    private static final Path KERNEL_BINDING = SERVER_SOURCE.resolve(
            "com/xa/mass/server/assembly/kernel"
    );
    private static final Path KERNEL_PACER = SERVER_SOURCE.resolve(
            "com/xa/mass/server/assembly/pacer"
    );
    private static final Path KERNEL_PACER_ASSEMBLY = KERNEL_PACER.resolve(
            "KernelPacerAssembly.java"
    );
    private static final Path MATCHING_ASSEMBLY = SERVER_SOURCE.resolve(
            "com/xa/mass/server/assembly/matching"
    );
    private static final Path DELIVERY_ASSEMBLY = SERVER_SOURCE.resolve(
            "com/xa/mass/server/delivery/"
                    + "WorkerDeliveryOwnerAssemblyConfiguration.java"
    );
    private static final Path TASK_REDIS = KERNEL_SOURCE.resolve(
            "com/xa/mass/kernel/task/redis"
    );
    private static final Path WORKER_REDIS = KERNEL_SOURCE.resolve(
            "com/xa/mass/kernel/worker/redis"
    );
    private static final Path WORKER_CATALOG_REDIS = WORKER_REDIS.resolve(
            "RedisWorkerResourceCatalog.java"
    );
    private static final Path TASK_SCORE_REDIS = KERNEL_SOURCE.resolve(
            "com/xa/mass/kernel/score/redis/RedisTaskScoreBandCore.java"
    );
    private static final Path TASK_ITEM_SCORE_REDIS = KERNEL_SOURCE.resolve(
            "com/xa/mass/kernel/score/redis/RedisTaskItemScoreBandCore.java"
    );
    private static final Path WORKER_SCORE_REDIS = KERNEL_SOURCE.resolve(
            "com/xa/mass/kernel/score/redis/RedisWorkerScoreCore.java"
    );
    private static final Path DELIVERY_REDIS = KERNEL_SOURCE.resolve(
            "com/xa/mass/kernel/delivery/redis"
    );
    private static final Path SERVICEABILITY_REDIS = KERNEL_SOURCE.resolve(
            "com/xa/mass/kernel/serviceability/redis"
    );
    private static final Path SERVICEABILITY = KERNEL_SOURCE.resolve(
            "com/xa/mass/kernel/serviceability"
    );
    private static final Path HTTP = CONTROLLERS;
    private static final Path DELIVERY = SERVER_SOURCE.resolve(
            "com/xa/mass/server/delivery"
    );
    private static final Path DELIVERY_APPLICATION = SERVER_SOURCE.resolve(
            "com/xa/mass/server/delivery/application"
    );
    private static final Path DELIVERY_ADAPTER_HOST = SERVER_SOURCE.resolve(
            "com/xa/mass/server/delivery/adapter"
    );

    @Test
    void adapterBatchApiHasNoControlOnlyCompatibilityRoutes()
            throws IOException {
        String sources = readSources(HTTP);
        assertThat(sources)
                .contains("/commands:consume")
                .contains("/results:append")
                .doesNotContain("control-commands:consume")
                .doesNotContain("control-results:append")
                .doesNotContain("workerCommandsByWorkerId");
        assertThat(readSources(SERVER_SOURCE.resolve(
                "com/xa/mass/server/api/v1"
        )))
                .doesNotContain("WorkerControlController")
                .doesNotContain("/workers/direct-calls");
    }
    private static final Path WORKER_ASSEMBLY = SERVER_SOURCE.resolve(
            "com/xa/mass/server/assembly/runtime"
    );
    private static final Path WORKER_IDENTITY = SERVER_SOURCE.resolve(
            "com/xa/mass/server/worker/identity"
    );
    private static final Path WORKER_ENDPOINTS = SERVER_SOURCE.resolve(
            "com/xa/mass/server/worker/binding"
    );
    private static final Path WORKER_PREPARATION = SERVER_SOURCE.resolve(
            "com/xa/mass/server/worker/preparation"
    );
    private static final Path RUNTIME_VIEW = SERVER_SOURCE.resolve(
            "com/xa/mass/server/runtimeview"
    );
    private static final Path RUNTIME_VIEW_HTTP = CONTROLLERS.resolve(
            "RuntimeViewController.java"
    );
    private static final Path TASK = SERVER_SOURCE.resolve(
            "com/xa/mass/server/task"
    );
    private static final Path DIRECT_CALL = SERVER_SOURCE.resolve(
            "com/xa/mass/server/delivery/directcall"
    );
    private static final Path WORKER_SCHEDULING = SERVER_SOURCE.resolve(
            "com/xa/mass/server/worker/scheduling"
    );

    @Test
    void serverSourceUsesStableFunctionalRoots() throws IOException {
        try (var paths = Files.list(SERVER_PACKAGE)) {
            assertThat(paths.filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .toList())
                    .containsExactlyInAnyOrder(
                            "api",
                            "assembly",
                            "credits",
                            "delivery",
                            "error",
                            "frontend",
                            "operation", "pool", "project",
                            "runtimeview",
                            "task",
                            "user",
                            "worker"
                    );
        }

        assertThat(WORKER_PREPARATION).isDirectory();
        assertThat(DIRECT_CALL).isDirectory();
        assertThat(readSources(WORKER_PREPARATION))
                .contains(".worker.identity")
                .contains(".worker.endpoint");
        assertThat(readSources(WORKER_IDENTITY)
                + readSources(WORKER_ENDPOINTS))
                .doesNotContain(".worker.preparation");
    }

    @Test
    void apiV1SeparatesControllersFromVersionedContracts()
            throws IOException {
        try (var paths = Files.list(API_V1)) {
            assertThat(paths.filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .toList())
                    .containsExactlyInAnyOrder("controller", "contract");
        }
        try (var paths = Files.list(CONTRACTS)) {
            assertThat(paths.filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .toList())
                    .containsExactlyInAnyOrder(
                            "delivery",
                            "runtimeview",
                            "task",
                            "worker"
                    );
        }

        assertThat(countJavaSources(CONTROLLERS)).isEqualTo(24L);
        assertThat(CONTROLLERS.resolve("WalletReconciliationController.java")).isRegularFile();
        assertThat(CONTROLLERS.resolve("LoginController.java")).isRegularFile();
        assertThat(CONTROLLERS.resolve("CreditAccountController.java")).isRegularFile();
        assertThat(CONTROLLERS.resolve("EnrollmentController.java")).isRegularFile();
        assertThat(CONTROLLERS.resolve("PoolRefillController.java")).isRegularFile();
        assertThat(CONTROLLERS.resolve("WorkerProviderSessionController.java")).isRegularFile();
        assertThat(CONTRACTS.resolve("ApiErrorResponse.java"))
                .isRegularFile();
        assertThat(CONTRACTS.resolve("ActionOutcome.java"))
                .isRegularFile();
        assertThat(readSources(CONTRACTS))
                .doesNotContain("@RestController");
        String contractSources = readSources(CONTRACTS);
        assertThat(requestRecordNames(contractSources))
                .containsExactlyInAnyOrder(
                        "DirectCallRequest",
                        "TaskCreateRequest",
                        "TaskApproveRequest",
                        "TaskItemRequest",
                        "TaskRpcCallRequest",
                        "TaskRpcPrepareRequest",
                        "WorkerGroupRegisterRequest",
                        "WorkerConnectionControlRequest",
                        "WorkerPoolObserveRequest",
                        "WorkerPreparationRequest",
                        "WorkerResultRequest"
                );
        assertThat(contractSources)
                .doesNotContain(
                        "SimpleRequest",
                        "StatusResponse",
                        "TaskItemsAppendRequest",
                        "TaskItemResultsLoadRequest",
                        "WorkerCommandConsumeRequest",
                        "WorkerResultBatchRequest",
                        "ActionResponse",
                        "TaskApprovalResponse",
                        "TaskCloseResponse",
                        "TaskItemAppendOutcome"
                );
        assertThat(readSourcesExcluding(API_V1, CONTROLLERS))
                .doesNotContain("@RestController");
        assertThat(readProductionJavaSourcesOutsideServer()
                .replace("com.xa.mass.server.api.v1.contract.ActionOutcome", "approved")
                .replace("com.xa.mass.server.api.v1.contract.task.TaskCreateRequest", "approved")
                .replace("com.xa.mass.server.api.v1.contract.task.TaskCreateResponse", "approved")
                .replace("com.xa.mass.server.api.v1.contract.task.TaskItemRequest", "approved")
                .replace("com.xa.mass.server.api.v1.contract.task.TaskRpcCallRequest", "approved")
                .replace("com.xa.mass.server.api.v1.contract.task.TaskRpcPrepareRequest", "approved")
                .replace("com.xa.mass.server.api.v1.contract.task.TaskItemResultResponse", "approved")
                .replace("com.xa.mass.server.api.v1.contract.task.TaskItemResultStatus", "approved"))
                .doesNotContain("com.xa.mass.server.api.v1");
    }

    private static final Path WORKER_SCHEDULING_HTTP = CONTROLLERS.resolve(
            "WorkerSchedulingController.java"
    );
    @Test
    void serverUsesKernelContractsAndKeepsRedisInNamedOwners()
            throws IOException {
        String build = Files.readString(Path.of("build.gradle"));
        assertThat(build).doesNotContain("project(':scenarios:", "project(':server_boot_jvm')", "id 'org.springframework.boot'")
                .contains("id 'java-library'");
        assertThat(build)
                .contains("implementation project(':kernel_jvm')")
                .contains("api project(':worker_matching_jvm')")
                .doesNotContain("worker_simulator_jvm")
                .doesNotContain("scenario_rpc_jvm")
                .contains("implementation project(':transport:netty-adapter')")
                .contains(
                        "testImplementation "
                                + "project(':transport:java-worker')"
                )
                .doesNotContain(
                        "implementation "
                                + "project(':transport:java-worker')"
                )
                .doesNotContain("com.googlecode.libphonenumber")
                .doesNotContain("foundation_jvm")
                .doesNotContain("spring-boot-starter-websocket");

        String serverSources = readSources(SERVER_SOURCE);
        assertThat(serverSources)
                .doesNotContain("public static void main(", "com.xa.mass.scenario.", "com.xa.mass.serverboot.",
                        "SpringBootApplication", "SpringBootConfiguration", "EnableAutoConfiguration")
                .doesNotContain("\"wd:")
                .doesNotContain("\"rr:")
                .doesNotContain("\"tr:")
                .doesNotContain("\"wr:")
                .doesNotContain(
                        "platform.adapter.worker-connection.changed"
                )
                .doesNotContain(
                        "platform.adapter.worker-delivery.expired"
                )
                .doesNotContain("KernelCommandClient")
                .doesNotContain("TaskDataRuntime")
                .doesNotContain("WorkerDeliveryRuntime");
        assertThat(serverSources)
                .contains("class ServerException")
                .doesNotContain("com.xa.mass.foundation");
        assertThat(readSourcesExcluding(
                SERVER_SOURCE,
                SHARED_REDIS,
                KERNEL_ASSEMBLY,
                MATCHING_ASSEMBLY,
                DELIVERY_ASSEMBLY,
                WORKER_IDENTITY,
                SERVER_PACKAGE.resolve("worker/connection/WorkerConnectionControlStore.java"),
                SERVER_PACKAGE.resolve("worker/connection/WorkerConnectionControlConfiguration.java"),
                SERVER_PACKAGE.resolve("credits"),
                TASK.resolve("directory"),
                TASK.resolve("credit/TaskCreditStartStore.java")
        ))
                .doesNotContain("io.lettuce")
                .doesNotContain("org.springframework.data.redis");
        assertThat(readSourcesExcluding(
                SERVER_SOURCE,
                WORKER_IDENTITY
        )).doesNotContain("\"wi:");
        assertThat(readSources(WORKER_ENDPOINTS)).doesNotContain("io.lettuce").doesNotContain("RedisClient");
        assertThat(readSources(SERVER_PACKAGE.resolve("credits")))
                .doesNotContain("TaskRuntime", "TaskDataService", "TaskLifecycleService", "TaskCreationService", "Pacer", "ResultRuntime", "com.xa.mass.scenario.");
        assertThat(serverSources).doesNotContain("WorkerBindingRegistry").doesNotContain("WorkerBindingService");
        assertThat(Files.readString(TASK.resolve("credit/TaskCreditStartStore.java")))
                .contains(":server:task-credit-start:")
                .doesNotContain("BatchCharge", "unitPrice", "expectedSeedCount", "checkId", "LegacyPointModels")
                .doesNotContain("TaskRuntime", "TaskScoreBandCore", "Pacer", "resultsKey", "itemsKey");
        assertThat(readSources(SERVER_PACKAGE.resolve("worker/connection")))
                .doesNotContain("WorkerScoreCore", "TaskRuntime", "TaskLifecycleService", "TaskItemScore", "MatchingComposition");
        assertThat(readSources(SERVICEABILITY_REDIS))
                .contains("io.lettuce")
                .doesNotContain("WorkerScoreCore")
                .doesNotContain("TaskRuntime")
                .doesNotContain("Pacer");
        assertThat(readSources(SERVICEABILITY))
                .contains("WorkerServiceabilityRuntime")
                .doesNotContain("WorkerServiceabilityDispatchPolicy")
                .doesNotContain("WorkerServiceabilityResultHandler")
                .doesNotContain("WorkerServiceabilityDispatchHandler")
                .doesNotContain("ServiceLoader")
                .doesNotContain("ExecutorService")
                .doesNotContain("ScheduledExecutor");
    }

    @Test
    void kernelOwnerRedisImplementationsStayDirectional()
            throws IOException {
        assertThat(readSources(TASK_REDIS))
                .contains("RedisKeyspace")
                .contains(":task:")
                .contains(":items")
                .contains(":results")
                .doesNotContain("worker-commands")
                .doesNotContain("seed-results")
                .doesNotContain("\"tr:")
                .doesNotContain("\"wr:");
        assertThat(readSources(WORKER_REDIS))
                .contains("RedisKeyspace")
                .contains(":worker:groups")
                .contains(":worker:bindings")
                .doesNotContain(":worker:metadata:")
                .doesNotContain(":worker:id_owners")
                .doesNotContain("\"tr:")
                .doesNotContain("\"wr:")
                .doesNotContain("\"wd:")
                .doesNotContain("\"rr:");
        assertThat(readSources(TASK_ITEM_SCORE_REDIS))
                .contains("RedisKeyspace")
                .contains(":task:")
                .contains(":item_score")
                .doesNotContain(":items")
                .doesNotContain(":results");
        assertThat(readSources(WORKER_SCORE_REDIS))
                .contains("RedisKeyspace")
                .contains(":worker:score:")
                .doesNotContain("\"tr:")
                .doesNotContain("\"wr:")
                .doesNotContain("\"wd:")
                .doesNotContain("\"rr:");
        assertThat(readSources(TASK_SCORE_REDIS))
                .contains("RedisKeyspace")
                .contains(":task:score")
                .doesNotContain("\"tr:")
                .doesNotContain("\"wr:")
                .doesNotContain("\"wd:")
                .doesNotContain("\"rr:");

        String delivery = readSources(DELIVERY_REDIS);
        assertThat(delivery)
                .contains("HGET")
                .contains("HDEL")
                .contains("commands().hrandfieldWithvalues(")
                .contains("commands().rpush(")
                .contains(":delivery:commands:")
                .contains(":result:routing:")
                .doesNotContain("commands().hscan(")
                .doesNotContain("\"tc:")
                .doesNotContain("\"tr:")
                .doesNotContain("\"wr:")
                .doesNotContain("\"wd:")
                .doesNotContain("\"rr:");
    }

    @Test
    void sharedRedisPackageOnlyBuildsConnectionAndHealth()
            throws IOException {
        assertThat(readSources(SHARED_REDIS))
                .doesNotContain(".hget(")
                .doesNotContain(".hset(")
                .doesNotContain(".zadd(")
                .doesNotContain(".rpush(")
                .doesNotContain(".eval(");
    }

    @Test
    void runtimeViewUsesBoundedOwnersWithoutCreatingRuntimeTruth()
            throws IOException {
        String runtimeView = readSources(RUNTIME_VIEW)
                + readSources(RUNTIME_VIEW_HTTP);
        assertThat(runtimeView)
                .contains("WorkerResourceCatalog")
                .contains("TaskResourceCatalog")
                .contains("TaskScoreBandCore")
                .contains("previewScoreStates")
                .contains("WorkerSchedulingService")
                .contains("WorkerNetworkObservationService")
                .contains("DirectCallService")
                .contains("AdapterServiceability.CONNECTION_SNAPSHOT_EVENT")
                .doesNotContain(".worker.redis")
                .doesNotContain(".task.redis")
                .doesNotContain("RedisWorkerResourceCatalog")
                .doesNotContain("io.lettuce")
                .doesNotContain("org.springframework.data.redis")
                .doesNotContain("WorkerScoreCore")
                .doesNotContain("RedisTaskScoreBandCore")
                .doesNotContain("TaskRpcPreparationService")
                .doesNotContain("DirectCallRegistry")
                .doesNotContain("WorkerRouteRegistry")
                .doesNotContain("NettyWorkerServer")
                .doesNotContain(".score()")
                .doesNotContain(".timeMillis()")
                .doesNotContain(".suffix()")
                .doesNotContain("DeliveryCommand")
                .doesNotContain("DeliveryReport")
                .doesNotContain(".register(")
                .doesNotContain(".createTask(")
                .doesNotContain(".approveTask(")
                .doesNotContain(".hscan(")
                .doesNotContain(".scan(")
                .doesNotContain(".keys(")
                .doesNotContain("Transport");

        String catalog = Files.readString(WORKER_CATALOG_REDIS);
        assertThat(occurrences(
                catalog,
                "hrandfieldWithvalues"
        )).isEqualTo(1);
        assertThat(catalog)
                .contains("hscan(groupsKey()")
                .doesNotContain(".scan(")
                .doesNotContain(".keys(")
                .doesNotContain(".hlen(")
                .doesNotContain("score.redis")
                .doesNotContain("transport");
    }

    @Test
    void taskResultExportUsesOnlyTaskOwnerContracts()
            throws IOException {
        String task = readSourcesExcluding(TASK, TASK.resolve("directory"), TASK.resolve("credit/TaskCreditStartStore.java"));
        assertThat(task)
                .contains("scanTaskItemResults")
                .contains("getScoreStates")
                .contains("TaskResourceCatalog")
                .doesNotContain("io.lettuce")
                .doesNotContain("org.springframework.data.redis")
                .doesNotContain("RedisTaskRuntime")
                .doesNotContain("RedisTaskScoreBandCore")
                .doesNotContain(".hscan(")
                .doesNotContain(".hgetall(")
                .doesNotContain("com.xa.mass.transport")
                .doesNotContain("WorkerSimulator");
    }

    @Test
    void deliveryAccessProfilesDependOnTheServiceNotRedis()
            throws IOException {
        assertThat(readSources(HTTP))
                .contains("@RestController")
                .doesNotContain(".delivery.redis")
                .doesNotContain("io.lettuce")
                .doesNotContain("WorkerCommandRuntime")
                .doesNotContain("TaskEvidenceRuntime");
        assertThat(readSources(DELIVERY))
                .doesNotContain("@RestController")
                .doesNotContain("WorkerDeliveryHttpContract");
        assertThat(readSources(DELIVERY_APPLICATION))
                .contains("WorkerServiceabilityRuntime")
                .doesNotContain("WorkerChangeReportIngress")
                .doesNotContain("WorkerChangeInbox")
                .doesNotContain(".server.api")
                .doesNotContain(".delivery.redis")
                .doesNotContain("io.lettuce")
                .doesNotContain("WorkerScoreCore")
                .doesNotContain("Pacer");
    }

    @Test
    void directCallUsesOwnerMailboxWithoutOwningSchedulingOrRedis()
            throws IOException {
        String direct = readSources(DIRECT_CALL);
        assertThat(direct)
                .contains("DirectCallRegistry")
                .contains("getWorkerDescriptors")
                .contains("WorkerCommandRuntime")
                .contains("offerWorkerCommands")
                .doesNotContain("WorkerScoreCore")
                .doesNotContain("getScoreStates")
                .doesNotContain("rewriteCurrentScores")
                .doesNotContain("releaseScoreHolds")
                .doesNotContain("TaskEvidenceRuntime")
                .doesNotContain("TaskRuntime")
                .doesNotContain("TaskItem")
                .doesNotContain("Pacer")
                .doesNotContain("io.lettuce")
                .doesNotContain("org.springframework.data.redis")
                .doesNotContain("ScheduledExecutorService")
                .doesNotContain("workerCommandsByAdapter")
                .doesNotContain("new Thread");
        assertThat(Files.readString(DIRECT_CALL.resolve(
                "DirectCallRegistry.java"
        )))
                .doesNotContain("DeferredResult")
                .doesNotContain("ResponseEntity")
                .doesNotContain("server.api.v1.contract");
    }

    @Test
    void workerSchedulingIsTheOnlyServerScoreTransitionBoundary()
            throws IOException {
        String scheduling = readSources(WORKER_SCHEDULING);
        assertThat(scheduling)
                .contains("WorkerScoreCore")
                .contains("pauseScheduling")
                .contains("resumeScheduling")
                .contains("observeSchedulingStates")
                .doesNotContain("WorkerScoreState")
                .doesNotContain("PAUSE_TIME_MILLIS")
                .doesNotContain("RedisWorkerScoreCore")
                .doesNotContain(".score.redis")
                .doesNotContain("PythonKernelHttpTransport")
                .doesNotContain("WorkerResourceCatalog")
                .doesNotContain("WorkerBindingService")
                .doesNotContain("DirectCall")
                .doesNotContain("Pacer")
                .doesNotContain("TaskRuntime")
                .doesNotContain("io.lettuce");
        assertThat(readSources(WORKER_SCHEDULING_HTTP))
                .contains("WorkerSchedulingService")
                .doesNotContain("RedisWorkerScoreCore")
                .doesNotContain("PythonKernelHttpTransport")
                .doesNotContain("io.lettuce");

        String serverSources = readSources(SERVER_SOURCE);
        assertThat(occurrences(serverSources, ".pauseScheduling("))
                .isEqualTo(1);
        assertThat(occurrences(serverSources, ".resumeScheduling("))
                .isEqualTo(1);
    }

    @Test
    void serverOnlyComposesAdapterAndBuiltInWorkerMechanisms()
            throws IOException {
        String host = readSources(DELIVERY_ADAPTER_HOST);
        String routeVerificationBatcher = Files.readString(
                DELIVERY_ADAPTER_HOST.resolve(
                        "WorkerRouteVerificationBatcher.java"
                )
        );
        assertThat(host)
                .contains("WorkerDeliveryAdapterManager")
                .contains("NettyWorkerDeliveryAdapterFactory")
                .doesNotContain("dispatchOnce")
                .doesNotContain("ScheduledExecutorService")
                .doesNotContain("adapter.netty.internal")
                .doesNotContain(
                        "adapter.netty.internal.connection"
                                + ".WorkerPropertiesCache"
                )
                .doesNotContain("WorkerPropertiesObservation")
                .doesNotContain("io.netty")
                .doesNotContain("WebSocketSession")
                .doesNotContain("WorkerWebSocketHandler")
                .doesNotContain("TextMessage")
                .doesNotContain(
                        "workerdelivery.protocol.WorkerDeliveryProtocol"
                                + ".DeliveryReport"
                )
                .doesNotContain("\"23002\"");
        assertThat(routeVerificationBatcher)
                .contains("ArrayBlockingQueue")
                .contains("Thread.ofVirtual()")
                .contains("MAX_BATCH_SIZE = 100")
                .doesNotContain("io.netty")
                .doesNotContain("Channel")
                .doesNotContain("WorkerRouteRegistry")
                .doesNotContain("RedisWorkerBindingRegistry");
        assertThat(host.replace(routeVerificationBatcher, ""))
                .doesNotContain("ArrayBlockingQueue")
                .doesNotContain("Thread.ofVirtual()");

        String dependencyValidator = Files.readString(WORKER_ASSEMBLY.resolve("ProjectWorkerRequirementsValidator.java"));
        assertThat(dependencyValidator).contains("workers.getWorkerGroupDescriptors(batch)")
                .doesNotContain("registerWorker", "sampleWorker", "TaskRuntime", "TaskResourceCatalog", "io.lettuce");
        String assembly = readSources(WORKER_ASSEMBLY).replace(dependencyValidator, "")
                .replace("com.xa.mass.kernel.worker.WorkerResourceCatalog workers,", "").replace(
                "import com.xa.mass.kernel.worker.WorkerResourceCatalog.WorkerGroupDescriptor;",
                ""
        );
        assertThat(assembly)
                .contains("groupInitializer.initialize()")
                .contains("routeVerificationBatcher.start()")
                .contains("adapterManager.start()")
                .contains("routeVerificationBatcher.stopIngress()")
                .contains("adapterManager.close()")
                .contains("routeVerificationBatcher.close()")
                .contains("WorkerGroupRegistrationService")
                .contains("properties.groupConfigJson()")
                .doesNotContain("WorkerSimulator")
                .doesNotContain("capabilityAssemblyJson")
                .doesNotContain("runtimeApiBaseUrl")
                .doesNotContain("sandboxRoot")
                .doesNotContain("WorkerSimulatorBundles")
                .doesNotContain("WorkerSimulatorBundleConfig")
                .doesNotContain("WorkerResourceCatalog")
                .doesNotContain("adapter.netty.internal")
                .doesNotContain("PHONE_NUMBER")
                .doesNotContain("STRING_UTILS")
                .doesNotContain("workerIdPrefix")
                .doesNotContain("workerCount")
                .doesNotContain("OkHttpTextWebSocketClient")
                .doesNotContain("PhoneNumberCapability")
                .doesNotContain("StringUtilityCapability")
                .doesNotContain("WorkerEventHandler")
                .doesNotContain("WorkerEventDefinition")
                .doesNotContain("dispatchOnce")
                .doesNotContain("io.lettuce")
                .doesNotContain("org.springframework.data.redis")
                .doesNotContain("ScoreBand")
                .doesNotContain("Pacer");
    }

    @Test
    void deliveryOwnerAssemblyDoesNotCreateOtherKernelOwners()
            throws IOException {
        String deliveryAssembly = Files.readString(DELIVERY_ASSEMBLY);
        assertThat(deliveryAssembly)
                .contains("RedisWorkerCommandRuntime")
                .contains("RedisTaskEvidenceRuntime")
                .contains("RedisWorkerServiceabilityRuntime")
                .doesNotContain("RedisWorkerChangeInbox")
                .doesNotContain("TaskRuntime")
                .doesNotContain("TaskResourceCatalog")
                .doesNotContain("WorkerResourceCatalog")
                .doesNotContain("PythonKernelHttpTransport")
                .doesNotContain("ScoreBandCore");

        assertThat(Files.readString(KERNEL_ASSEMBLY))
                .doesNotContain("RedisWorkerRuntime")
                .contains("RedisWorkerResourceCatalog")
                .doesNotContain("HttpWorkerRuntime")
                .doesNotContain("HttpWorkerResourceCatalog")
                .doesNotContain("AssembledWorkerResourceCatalog")
                .doesNotContain("WorkerCommandRuntime")
                .doesNotContain("TaskEvidenceRuntime")
                .doesNotContain("WorkerServiceabilityRuntime")
                .doesNotContain("RedisWorkerCommandRuntime")
                .doesNotContain("RedisTaskEvidenceRuntime")
                .doesNotContain("RedisWorkerServiceabilityRuntime");

        assertThat(readSources(KERNEL_SOURCE))
                .doesNotContain("WorkerChangeInbox")
                .doesNotContain("route-change-inbox");
    }

    @Test
    void taskControlAndJavaPacersUseOnlyLocalKernelOwners()
            throws IOException {
        assertThat(readSources(KERNEL_BINDING))
                .contains("RedisTaskScoreBandCore")
                .contains("RedisTaskRuntime")
                .contains("DefaultTaskLifecycleCommands")
                .contains("DefaultTaskCallItemSubmission")
                .doesNotContain("RestClient")
                .doesNotContain("java.net.http")
                .doesNotContain("\"/health\"")
                .doesNotContain(".post()")
                .doesNotContain("HttpTaskRuntime")
                .doesNotContain("HttpTaskLifecycleCommands")
                .doesNotContain("HttpTaskCallItemSubmission")
                .doesNotContain("AssembledTaskRuntime")
                .doesNotContain("KernelHttpResultDecoder")
                .doesNotContain("HttpWorkerRuntime")
                .doesNotContain("HttpWorkerResourceCatalog")
                .doesNotContain("AssembledWorkerResourceCatalog")
                .doesNotContain("scheduling-observe")
                .doesNotContain("network-observe")
                .doesNotContain("KernelWorkerSchedulingReader")
                .doesNotContain("\"/worker-groups")
                .doesNotContain("\"/workers");

        assertThat(readSources(KERNEL_PACER))
                .contains("SmartLifecycle")
                .contains("KernelPacerRuntime")
                .doesNotContain("ResultConvergenceApplication")
                .doesNotContain("DispatchMainScheduler")
                .doesNotContain("ProcessBuilder")
                .doesNotContain("RestClient");
        assertThat(readSources(KERNEL_PACER_ASSEMBLY))
                .contains("KernelPacerRuntime")
                .doesNotContain("ScoreCore")
                .doesNotContain("TaskRuntime")
                .doesNotContain("RedisClient")
                .doesNotContain("RestClient");
        assertThat(readSources(PACER_SOURCE))
                .contains("ResultConvergenceApplication")
                .contains("DispatchConvergenceRuntime")
                .contains("DispatchMainScheduler")
                .doesNotContain("org.springframework")
                .doesNotContain("RedisClient");
    }

    @Test
    void observationRoutingAndPropertyEffectsKeepSeparateDependencies() throws IOException {
        assertThat(readSources(KERNEL_PACER.resolve("WorkerObservationConsumer.java")))
                .doesNotContain("WorkerProperties", "WorkerResourceCommandService", "WorkerPropertyProjection",
                        "patchPlatformProperties", "loadWorkerFacts", "@Component");
        assertThat(readSources(KERNEL_PACER.resolve("PlatformPropertiesHandler.java")))
                .doesNotContain("SmartLifecycle", "DisposableBean", "ArrayBlockingQueue", "Thread.of",
                        "RedisClient", "ScoreCore", "TaskRuntime");
        assertThat(readSources(KERNEL_PACER.resolve("KernelPacerConfiguration.java")))
                .contains("new PlatformPropertiesHandler", "new WorkerObservationConsumer");
    }

    @Test
    void metricsStayIsolatedFromDomainOwnersAndBusinessServices() throws IOException {
        Path metricsAssembly = SERVER_SOURCE.resolve("com/xa/mass/server/assembly/metrics");
        Path matchingSource = Path.of("../worker_matching_jvm/src/main/java");
        assertThat(metricsAssembly).isDirectory();
        assertThat(Files.readString(Path.of("build.gradle")))
                .doesNotContain("micrometer-registry-prometheus");
        assertThat(readSources(KERNEL_SOURCE)).doesNotContain("io.micrometer");
        assertThat(readSources(PACER_SOURCE)).doesNotContain("io.micrometer");
        assertThat(readSources(matchingSource)).doesNotContain("io.micrometer");
        assertThat(readSourcesExcluding(SERVER_SOURCE, metricsAssembly))
                .doesNotContain("io.micrometer");
    }

    @Test
    void controlPlanePostgresStaysIsolatedFromHotSchedulingPaths() throws IOException {
        Path controlPlane = SERVER_SOURCE.resolve("com/xa/mass/server/assembly/controlplane");
        Path userPackage = SERVER_PACKAGE.resolve("user");
        Path projectPackage = SERVER_PACKAGE.resolve("project");
        Path poolPackage = SERVER_PACKAGE.resolve("pool");
        Path taskHistory = TASK.resolve("history");
        Path credits = SERVER_PACKAGE.resolve("credits/PlatformWallet.java");
        Path reconciliation = SERVER_PACKAGE.resolve("credits/WalletReconciliation.java");
        assertThat(Files.readString(reconciliation)).doesNotContain("llm.", "batch_checks.", "io.lettuce");
        assertThat(Files.readString(credits)).doesNotContain("LegacyPoint", "BatchCharge", "unitPrice",
                "expectedSeedCount", "checkId", "taskId", "llm.", "batch_checks.", "io.lettuce");
        Path matchingSource = Path.of("../worker_matching_jvm/src/main/java");
        assertThat(controlPlane).isDirectory();
        assertThat(readSources(controlPlane))
                .contains("jdbc:postgresql:")
                .contains("Flyway.configure()").doesNotContain("jdbc:sqlite:")
                .doesNotContain("io.lettuce", "org.springframework.data.redis", "com.xa.mass.kernel.task",
                        "com.xa.mass.matching", "TaskRuntime", "ScoreCore", "KernelPacerRuntime",
                        "WorkerDelivery", "MatchingComposition");
        // Only registered control-plane owners may reference RuntimeDatabase / DatabaseProperties.
        assertThat(readSourcesExcluding(SERVER_SOURCE, controlPlane, userPackage, projectPackage, poolPackage, taskHistory, credits, reconciliation,
                SERVER_PACKAGE.resolve("api/AccessKeyFilter.java")))
                .doesNotContain("RuntimeDatabase")
                .doesNotContain("DatabaseProperties");
        assertThat(readSourcesExcluding(SERVER_SOURCE, controlPlane, projectPackage.resolve("PostgresProjectDirectoryStore.java")))
                .doesNotContain("platform.project_bootstrap");
        assertThat(readSourcesExcluding(SERVER_SOURCE, controlPlane, poolPackage.resolve("PostgresPoolDirectoryStore.java")))
                .doesNotContain("platform.pools", "platform.pool_refill_policies");
        // Only dedicated PostgreSQL adapters and task/history may touch JDBC or jdbc:sqlite:.
        assertThat(readSourcesExcluding(
                SERVER_SOURCE,
                controlPlane,
                taskHistory, credits, reconciliation,
                userPackage.resolve("PostgresUserDirectoryStore.java"), userPackage.resolve("UserDirectory.java"),
                userPackage.resolve("Enrollments.java"), userPackage.resolve("MemberUpgrade.java"),
                projectPackage.resolve("PostgresProjectDirectoryStore.java"),
                poolPackage.resolve("PostgresPoolDirectoryStore.java")
        ))
                .doesNotContain("jdbc:sqlite:")
                .doesNotContain("java.sql.");
        // V17 inspection is exclusive to the offline database command and its read-only preview.
        assertThat(readSourcesExcluding(SERVER_SOURCE, controlPlane.resolve("DatabaseCommand.java"),
                controlPlane.resolve("AccountUpgrade.java"), userPackage.resolve("MemberUpgrade.java")))
                .doesNotContain("MemberUpgrade");
        for (Path hotRoot : java.util.List.of(KERNEL_SOURCE, PACER_SOURCE, matchingSource)) {
            assertThat(readSources(hotRoot))
                    .doesNotContain("RuntimeDatabase")
                    .doesNotContain("DatabaseProperties")
                    .doesNotContain("jdbc:sqlite:", "jdbc:postgresql:", "org.postgresql", "com.zaxxer.hikari")
                    .doesNotContain("java.sql.");
        }
    }

    private static String readSources(Path root) throws IOException {
        if (!Files.exists(root)) {
            return "";
        }
        StringBuilder sources = new StringBuilder();
        try (var paths = Files.walk(root)) {
            paths.filter(path -> path.toString().endsWith(".java"))
                    .forEach(path -> appendSource(sources, path));
        }
        return sources.toString();
    }

    private static String readSourcesExcluding(
            Path root,
            Path... excluded
    ) throws IOException {
        StringBuilder sources = new StringBuilder();
        try (var paths = Files.walk(root)) {
            paths.filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> java.util.Arrays.stream(excluded)
                            .noneMatch(path::startsWith))
                    .forEach(path -> appendSource(sources, path));
        }
        return sources.toString();
    }

    private static long countJavaSources(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            return paths.filter(path -> path.toString().endsWith(".java"))
                    .count();
        }
    }

    private static String readProductionJavaSourcesOutsideServer()
            throws IOException {
        Path repositoryRoot = Path.of("..").toAbsolutePath().normalize();
        Path serverModule = Path.of(".").toAbsolutePath().normalize();
        StringBuilder sources = new StringBuilder();
        Files.walkFileTree(repositoryRoot, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override public java.nio.file.FileVisitResult preVisitDirectory(Path directory, java.nio.file.attribute.BasicFileAttributes attrs) {
                String name = directory.getFileName().toString();
                return java.util.Set.of("build", "node_modules", ".git", ".gradle", "archive", "dist", "dist-demo").contains(name)
                        ? java.nio.file.FileVisitResult.SKIP_SUBTREE : java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult visitFile(Path path, java.nio.file.attribute.BasicFileAttributes attrs) {
                if (isProductionJavaSource(path.toString()) && !path.toAbsolutePath().normalize().startsWith(serverModule)) {
                    appendSource(sources, path);
                }
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        return sources.toString();
    }

    private static boolean isProductionJavaSource(String path) {
        String normalized = path.replace('\\', '/');
        return normalized.endsWith(".java")
                && normalized.contains("/src/main/java/")
                && !normalized.contains("/build/");
    }

    private static void appendSource(StringBuilder sources, Path path) {
        try {
            sources.append(Files.readString(path));
        } catch (IOException error) {
            throw new IllegalStateException("Could not read " + path, error);
        }
    }

    private static int occurrences(String value, String fragment) {
        return value.split(
                java.util.regex.Pattern.quote(fragment),
                -1
        ).length - 1;
    }

    private static java.util.List<String> requestRecordNames(
            String sources
    ) {
        return java.util.regex.Pattern.compile(
                        "\\brecord\\s+([A-Za-z0-9]+Request)\\s*\\("
                )
                .matcher(sources)
                .results()
                .map(result -> result.group(1))
                .toList();
    }
}
