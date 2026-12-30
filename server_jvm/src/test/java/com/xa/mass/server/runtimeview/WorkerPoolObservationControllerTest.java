package com.xa.mass.server.runtimeview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.xa.mass.kernel.assignment.WorkerMatching.WorkerCandidate;
import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.v1.contract.runtimeview.WorkerPoolObserveRequest;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.TaskCallerHttpConfiguration;
import com.xa.mass.server.api.v1.controller.WorkerPoolObservationController;
import com.xa.mass.server.assembly.runtime.FixedWindowBindingsProperties;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.worker.observation.WorkerGroupBindings;
import com.xa.mass.workermatching.DefaultWorkerMatchingCatalog;
import com.xa.mass.workermatching.MatchingGroup;
import com.xa.mass.workermatching.QualityThreshold;
import com.xa.mass.workermatching.WorkerMatchingCatalog;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import com.xa.mass.workermatching.functions.EmptyInputPoolQueryFunction;
import com.xa.mass.workermatching.pool.CandidateBudget;
import com.xa.mass.workermatching.pool.PoolQualificationMetrics;
import com.xa.mass.workermatching.pool.WorkerCandidatePool;
import com.xa.mass.workermatching.refill.AnyPoolPolicy;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

class WorkerPoolObservationControllerTest {

    private WorkerPoolObservationService service;
    private UserDirectory users;
    private MockMvc http;
    private CandidateBudget budget;
    private WorkerCandidatePool quotaPool;

    @BeforeEach
    void setup() {
        users = TaskCallers.directory(
                new UserDirectory.User("admin", "Admin", "admin", List.of()),
                new UserDirectory.User("operator", "Member", "member", List.of("messages"))
        );
        var now = new AtomicLong(1_700_000_000_000L);
        budget = new CandidateBudget();
        var anyPool = new WorkerCandidatePool(now::get, budget);
        quotaPool = new WorkerCandidatePool(now::get, budget);
        quotaPool.offerBatch("app-a-sim", "default", List.of(
                new WorkerCandidate("w-a-1", 9001L),
                new WorkerCandidate("w-a-2", 9002L)
        ));

        var fixedConfig = new FixedWindowBindingsProperties(
                Map.of(
                        "app-a-quota",
                        new FixedWindowBindingsProperties.Pool(
                                "worker.app-a.quota",
                                "app_a_window_start_ms",
                                "app_a_window_count",
                                60_000L,
                                5L,
                                new FixedWindowBindingsProperties.Feedback(List.of("app_a.check"))
                        )
                ),
                Map.of(
                        "app-a-sim",
                        new FixedWindowBindingsProperties.Group(
                                Map.of("app-a-quota", new FixedWindowBindingsProperties.Limits(null, null))
                        )
                )
        );
        var bindings = new WorkerGroupBindings(
                Map.of("app-a-sim", new MatchingGroup(Set.of("any"), Set.of("worker.any"))),
                fixedConfig,
                List.of()
        );
        var catalog = new DefaultWorkerMatchingCatalog(
                budget,
                Map.of("any", anyPool, "app-a-quota", quotaPool),
                now::get,
                Map.of("any", new AnyPoolPolicy(anyPool), "app-a-quota", new AnyPoolPolicy(quotaPool)),
                Map.of(
                        "worker.any", new EmptyInputPoolQueryFunction(anyPool),
                        "worker.app-a.quota", new EmptyInputPoolQueryFunction(quotaPool)
                ),
                bindings.matchingGroups(),
                List.of("app-a-quota", "any"),
                Set.of(),
                Map.of("worker.any", "any", "worker.app-a.quota", "app-a-quota"),
                Map.of(
                        "any", WorkerMatchingCatalog.PoolKind.BUILTIN,
                        "app-a-quota", WorkerMatchingCatalog.PoolKind.FIXED_WINDOW
                ),
                g -> {},
                (g, w) -> {}
        );
        service = new WorkerPoolObservationService(catalog, bindings);
        http = MockMvcBuilders.standaloneSetup(new WorkerPoolObservationController(service))
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                .addFilters(new AccessKeyFilter(users, JsonMapper.builder().build()))
                .build();
    }

    @AfterEach
    void close() throws Exception {
        users.close();
    }

    @Test
    void delegatedObservationHidesBucketIdentityAndDeniesExactLookups() {
        var observer = TaskCaller.fromDirectory(new UserDirectory.User("view1", "Observer", "viewer", List.of()),
                new UserDirectory.Role("viewer", "Observer", List.of("runtime.view", "console.view"),
                        "own", "assigned", "/runtime/workers"));
        var result = service.observe(observer, "app-a-sim", new WorkerPoolObserveRequest("app-a-quota", 10, 1, null));
        org.assertj.core.api.Assertions.assertThat(result.samples()).singleElement()
                .satisfies(w -> org.assertj.core.api.Assertions.assertThat(w.bucketKey()).isEqualTo("#1"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.observe(observer, "app-a-sim",
                new WorkerPoolObserveRequest("app-a-quota", 10, 1, "private"))).isInstanceOf(ServerException.class);
    }

    @Test
    void enforcesAuthenticationAndAdminRuntimeViewPermission() throws Exception {
        http.perform(get("/api/v1/runtime-view/worker-pools/summary"))
                .andExpect(status().isUnauthorized());
        http.perform(get("/api/v1/runtime-view/worker-pools/summary")
                        .header("Authorization", "Bearer " + TaskCallers.devKey("operator")))
                .andExpect(status().isForbidden());
        http.perform(post("/api/v1/runtime-view/worker-groups/app-a-sim/pools:observe")
                        .header("Authorization", "Bearer " + TaskCallers.devKey("operator"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"poolName\":\"app-a-quota\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void returnsProcessLocalSummaryWithFixedWindowBindingsAndZeroExpectedScore() throws Exception {
        var result = http.perform(get("/api/v1/runtime-view/worker-pools/summary")
                        .header("Authorization", "Bearer " + TaskCallers.devKey("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.processLocal").value(true))
                .andExpect(jsonPath("$.candidateTtlMillis").value(60000))
                .andExpect(jsonPath("$.budget.resident").value(2))
                .andExpect(jsonPath("$.budget.processCapacity").value(10000))
                .andExpect(jsonPath("$.pools.length()").value(2))
                .andExpect(jsonPath("$.pools[0].workerGroupId").value("app-a-sim"))
                .andExpect(jsonPath("$.pools[0].poolName").value("app-a-quota"))
                .andExpect(jsonPath("$.pools[0].poolKind").value("fixed_window"))
                .andExpect(jsonPath("$.pools[0].fixedWindow.windowMillis").value(60000))
                .andExpect(jsonPath("$.pools[0].fixedWindow.maxCount").value(5))
                .andExpect(jsonPath("$.pools[0].fixedWindow.feedback.messageEvents[0]").value("app_a.check"))
                .andExpect(jsonPath("$.pools[0].stock.readyEntries").value(2))
                .andExpect(jsonPath("$.pools[1].poolName").value("any"))
                .andExpect(jsonPath("$.pools[1].fixedWindow").doesNotExist())
                .andExpect(jsonPath("$.pools[1].stock.totalEntries").value(0))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("expectedScore");
    }

    @Test
    void observesBoundedPoolSamplesAndRejectsInvalidArguments() throws Exception {
        var beforeBudget = budget.snapshot();
        var result = http.perform(post("/api/v1/runtime-view/worker-groups/app-a-sim/pools:observe")
                        .header("Authorization", "Bearer " + TaskCallers.devKey("admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"poolName\":\"app-a-quota\",\"bucketLimit\":10,\"sampleLimit\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workerGroupId").value("app-a-sim"))
                .andExpect(jsonPath("$.poolName").value("app-a-quota"))
                .andExpect(jsonPath("$.summary.totalEntries").value(2))
                .andExpect(jsonPath("$.samples.length()").value(1))
                .andExpect(jsonPath("$.samples[0].workerId").value("w-a-1"))
                .andExpect(jsonPath("$.samples[0].ready").value(true))
                .andExpect(jsonPath("$.samplesTruncated").value(true))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("expectedScore");
        assertThat(budget.snapshot()).isEqualTo(beforeBudget);

        // Invalid bounds or unknown pool -> 400
        http.perform(post("/api/v1/runtime-view/worker-groups/app-a-sim/pools:observe")
                        .header("Authorization", "Bearer " + TaskCallers.devKey("admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"poolName\":\"app-a-quota\",\"sampleLimit\":51}"))
                .andExpect(status().isBadRequest());
        http.perform(post("/api/v1/runtime-view/worker-groups/app-a-sim/pools:observe")
                        .header("Authorization", "Bearer " + TaskCallers.devKey("admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"poolName\":\"nonexistent\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void exposesQualityThresholdForStandaloneQualityAndTargetPools() throws Exception {
        var now = new AtomicLong(1_700_000_000_000L);
        var localBudget = new CandidateBudget();
        var qualityPool = new WorkerCandidatePool(now::get, localBudget);
        var targetPool = new WorkerCandidatePool(now::get, localBudget);
        var threshold = new QualityThreshold("qualityScore", BigDecimal.valueOf(80), BigDecimal.valueOf(100));
        var targetMeta = new WorkerMatchingCatalog.TargetPoolMeta(
                List.of(new TupleBuckets.Dimension("country", TupleBuckets.Source.WORKER, "country", true)),
                null,
                threshold
        );
        var groups = Map.of("g1", new MatchingGroup(
                Set.of("tier-gold", "cn-gold"),
                Set.of("pool.tier-gold", "pool.cn-gold")
        ));
        var catalog = new DefaultWorkerMatchingCatalog(
                localBudget,
                Map.of("tier-gold", qualityPool, "cn-gold", targetPool),
                now::get,
                Map.of("tier-gold", new AnyPoolPolicy(qualityPool), "cn-gold", new AnyPoolPolicy(targetPool)),
                Map.of(
                        "pool.tier-gold", new EmptyInputPoolQueryFunction(qualityPool),
                        "pool.cn-gold", new EmptyInputPoolQueryFunction(targetPool)
                ),
                groups,
                List.of("tier-gold", "cn-gold"),
                Set.of(),
                Map.of("pool.tier-gold", "tier-gold", "pool.cn-gold", "cn-gold"),
                Map.of(
                        "tier-gold", WorkerMatchingCatalog.PoolKind.QUALITY,
                        "cn-gold", WorkerMatchingCatalog.PoolKind.TARGET_POOL
                ),
                Map.of("cn-gold", targetMeta),
                Map.of("tier-gold", new PoolQualificationMetrics(), "cn-gold", new PoolQualificationMetrics()),
                Map.of("tier-gold", threshold),
                g -> {},
                (g, w) -> {}
        );
        var emptyBindings = new WorkerGroupBindings(
                groups,
                new FixedWindowBindingsProperties(Map.of(), Map.of()),
                List.of()
        );
        var localHttp = MockMvcBuilders.standaloneSetup(
                        new WorkerPoolObservationController(new WorkerPoolObservationService(catalog, emptyBindings)))
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                .addFilters(new AccessKeyFilter(users, JsonMapper.builder().build()))
                .build();

        localHttp.perform(get("/api/v1/runtime-view/worker-pools/summary")
                        .header("Authorization", "Bearer " + TaskCallers.devKey("admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pools[0].poolName").value("tier-gold"))
                .andExpect(jsonPath("$.pools[0].poolKind").value("quality"))
                .andExpect(jsonPath("$.pools[0].quality.scoreProperty").value("qualityScore"))
                .andExpect(jsonPath("$.pools[0].quality.minScore").value(80))
                .andExpect(jsonPath("$.pools[0].quality.maxScore").value(100))
                .andExpect(jsonPath("$.pools[1].poolName").value("cn-gold"))
                .andExpect(jsonPath("$.pools[1].targetPool.quality.scoreProperty").value("qualityScore"))
                .andExpect(jsonPath("$.pools[1].targetPool.quality.minScore").value(80))
                .andExpect(jsonPath("$.pools[1].targetPool.quality.maxScore").value(100));

        localHttp.perform(post("/api/v1/runtime-view/worker-groups/g1/pools:observe")
                        .header("Authorization", "Bearer " + TaskCallers.devKey("admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"poolName\":\"tier-gold\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.poolKind").value("quality"))
                .andExpect(jsonPath("$.quality.scoreProperty").value("qualityScore"))
                .andExpect(jsonPath("$.quality.minScore").value(80))
                .andExpect(jsonPath("$.quality.maxScore").value(100));
    }
}
