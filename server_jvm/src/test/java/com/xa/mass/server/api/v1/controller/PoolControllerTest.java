package com.xa.mass.server.api.v1.controller;

import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.xa.mass.kernel.redis.RedisKeyspace;
import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.RequestIdFilter;
import com.xa.mass.server.assembly.controlplane.ControlPlaneDatabase;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.pool.PoolInstanceDirectory;
import com.xa.mass.server.pool.ManagedRefillService;
import com.xa.mass.server.pool.PoolRefillDirectory;
import com.xa.mass.server.assembly.controlplane.ControlPlaneProperties;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.pacer.KernelPacerRuntime;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.workermatching.MatchingComposition;
import com.xa.mass.workermatching.MatchingGroup;
import com.xa.mass.workermatching.PoolRegistrations;
import com.xa.mass.workermatching.storage.FactsIndexStore;
import io.lettuce.core.RedisClient;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import tools.jackson.databind.ObjectMapper;

class PoolControllerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TaskCaller ADMIN = TaskCallers.caller("1000", "admin");
    private static final TaskCaller OPERATOR = TaskCallers.caller("1001", "operator");

    @TempDir Path temp;

    private static MockMvc mvc(PoolInstanceDirectory directory, TaskCaller caller) {
        return controller(new PoolController(directory), caller);
    }

    private static MockMvc controller(Object controller, TaskCaller caller) {
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new RequestIdFilter())
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    @Override public boolean supportsParameter(MethodParameter parameter) {
                        return TaskCaller.class.isAssignableFrom(parameter.getParameterType());
                    }
                    @Override public Object resolveArgument(MethodParameter p, ModelAndViewContainer m,
                            NativeWebRequest r, WebDataBinderFactory f) {
                        return caller;
                    }
                })
                .build();
    }

    @Test
    void refillUsesServiceBoundsRevisionAndDurableSettingsWithoutAdoptingOrWarmingOnSave() throws Exception {
        var path = temp.resolve("refill.sqlite");
        var storage = new FactsIndexStore(mock(RedisClient.class), new RedisKeyspace("test_refill_http"), Map.of());
        var definition = new TargetPoolDefinition("supply", "worker.supply", List.of(
                new TupleBuckets.Dimension("channel", TupleBuckets.Source.WORKER, "provider", true),
                new TupleBuckets.Dimension("model", TupleBuckets.Source.WORKER, "models", true, true)), null, null);
        var catalog = new ManagedRefillService.Options("channel", "model", Map.of("a","A"), Map.of("m","M","b","B"),
                Map.of("a",Set.of("m")));
        var original = new RefillTarget("supply", new EligibilityQuery(Map.of()), 512);
        var service = Optional.of(new ManagedRefillService("project","workers","Test service","runtime.view",original,()->catalog));
        var control = new KernelPacerRuntime.RefillControl();
        String url = "/api/v1/pools/supply/worker-groups/workers/refill-policy";
        String input = """
                {"revision":0,"enabled":true,"sharedCount":100,
                 "targets":[{"enabled":true,"target":{"channel":["a"],"model":["m"]},"count":1}]}
                """;
        try (var matching = new MatchingComposition(storage,
                Map.of("workers", new MatchingGroup(Set.of("supply"), Set.of("worker.supply"))),
                System::currentTimeMillis, List.of(PoolRegistrations.targetPool(definition)))) {
            try (var db = ControlPlaneDatabase.open(path)) {
                var directory = new PoolRefillDirectory(service, matching, db, MAPPER, control);
                var api = new PoolRefillController(directory);
                var admin = controller(api, ADMIN);
                var other = controller(api, OPERATOR);
                other.perform(get(url)).andExpect(status().isForbidden());
                other.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isForbidden());
                admin.perform(get(url)).andExpect(status().isOk()).andExpect(jsonPath("$.defaultCount").value(512));
                admin.perform(get(url.replace("workers/", "other/"))).andExpect(status().isBadRequest());
                for (String invalid : List.of(input.replace("100","0"), input.replace("100","1001"),
                        input.replace("\"m\"","\"b\""), input.replace("channel","host"),
                        input.replace("\"a\"","\"a\",\"b\""))) {
                    admin.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(invalid))
                            .andExpect(status().isBadRequest());
                }
                admin.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(input))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.policy.revision").value(1))
                        .andExpect(jsonPath("$.coverage.targets[1].ready").value(0));
                assertNull(control.lastRound());
                assertEquals(2,control.current().replacements().size());
                admin.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isConflict());
                control.observed(new KernelPacerRuntime.RefillRound(1, 1234, true,
                        List.of(new RefillTarget("supply", original.target(), 300))));
                admin.perform(get(url)).andExpect(jsonPath("$.effectiveDemand[0].count").value(300));
                assertEquals(0,matching.budget().snapshot().resident());
            }
            try (var db = ControlPlaneDatabase.open(path)) {
                var next = new KernelPacerRuntime.RefillControl();
                var directory = new PoolRefillDirectory(service, matching, db, MAPPER, next);
                assertEquals(1,next.current().revision());
                assertNull(next.lastRound());
                var restored = directory.get(ADMIN, "workers", "supply").policy();
                assertEquals(100,restored.sharedCount());
                var disabled = new PoolRefillDirectory.Policy(1L,false,100,restored.targets());
                directory.put(ADMIN,"workers","supply",disabled);
                assertTrue(next.current().replacements().isEmpty());
                assertEquals(1,directory.get(ADMIN,"workers","supply").policy().targets().size());
                db.close();
                assertThrows(ServerException.class, () -> directory.put(ADMIN, "workers", "supply",
                        new PoolRefillDirectory.Policy(2L,true,100,restored.targets())));
                assertEquals(2,next.current().revision());
            }
            try (var db = new ControlPlaneDatabase(new ControlPlaneProperties(null))) {
                var directory = new PoolRefillDirectory(service, matching, db, MAPPER, control);
                var view = directory.get(ADMIN,"workers","supply");
                assertFalse(view.writable());
                assertThrows(ServerException.class, () -> directory.put(ADMIN,"workers","supply",view.policy()));
            }
        }
    }

    @Test
    void adminCreatesListsAndDeletesDynamicPoolsWhileOperatorAndConflictsAreRejected() throws Exception {
        var client = mock(RedisClient.class);
        var store = new FactsIndexStore(client, new RedisKeyspace("test_pool_http"), Map.of());
        var groups = Map.of("g1", new MatchingGroup(Set.of("any"), Set.of("worker.any")));
        var blockDelete = new AtomicBoolean(false);

        try (var db = ControlPlaneDatabase.open(temp.resolve("pools-http.sqlite"));
             var composition = new MatchingComposition(store, groups, () -> 1_700_000_000_000L, PoolRegistrations.builtins())) {
            var directory = new PoolInstanceDirectory(
                    composition, db, MAPPER,
                    g -> {},
                    poolName -> {
                        if (blockDelete.get()) {
                            throw new ServerException(ServerErrorCode.POOL_IN_USE, "pool.delete", "Pool is bound", null);
                        }
                    });
            var adminMvc = mvc(directory, ADMIN);
            var operatorMvc = mvc(directory, OPERATOR);

            // Operator lacks runtime.view and admin permissions.
            operatorMvc.perform(get("/api/v1/pools"))
                    .andExpect(status().isForbidden());
            operatorMvc.perform(post("/api/v1/pools")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"poolName":"op-denied","type":"ANY","workerGroupIds":["g1"]}
                                    """))
                    .andExpect(status().isForbidden());

            // Admin lists startup pools.
            adminMvc.perform(get("/api/v1/pools"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.supportedTypes[0]").value("ANY"))
                    .andExpect(jsonPath("$.pools[0].poolName").value("any"));

            // Admin registers a standalone QUALITY pool.
            adminMvc.perform(post("/api/v1/pools")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "poolName": "high-quality",
                                      "type": "QUALITY",
                                      "workerGroupIds": ["g1"],
                                      "spec": {"scoreProperty": "qualityScore", "minScore": 80, "maxScore": 100}
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.poolName").value("high-quality"))
                    .andExpect(jsonPath("$.type").value("QUALITY"))
                    .andExpect(jsonPath("$.functionName").value("pool.high-quality"))
                    .andExpect(jsonPath("$.spec.minScore").value(80));

            // Invalid QUALITY spec (maxScore < minScore) -> 400 (18017).
            adminMvc.perform(post("/api/v1/pools")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "poolName": "bad-quality",
                                      "type": "QUALITY",
                                      "workerGroupIds": ["g1"],
                                      "spec": {"scoreProperty": "qualityScore", "minScore": 90, "maxScore": 80}
                                    }
                                    """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(ServerErrorCode.INVALID_POOL_REQUEST.code()));

            // Admin registers a TARGET pool.
            adminMvc.perform(post("/api/v1/pools")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "poolName": "cn-check",
                                      "type": "TARGET",
                                      "workerGroupIds": ["g1"],
                                      "spec": {
                                        "dimensions": [
                                          {"name": "country", "source": "worker", "propertyKey": "country", "required": true}
                                        ],
                                        "cooldownUntilProperty": "checkCooldownUntil"
                                      }
                                    }
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.poolName").value("cn-check"))
                    .andExpect(jsonPath("$.type").value("TARGET"))
                    .andExpect(jsonPath("$.functionName").value("pool.cn-check"))
                    .andExpect(jsonPath("$.source").value("control_plane"))
                    .andExpect(jsonPath("$.deletable").value(true));

            // Duplicate poolName -> 409 (18018).
            adminMvc.perform(post("/api/v1/pools")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"poolName":"cn-check","type":"ANY","workerGroupIds":["g1"]}
                                    """))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(ServerErrorCode.POOL_DIRECTORY_CONFLICT.code()));

            // Invalid type -> 400 (18017).
            adminMvc.perform(post("/api/v1/pools")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"poolName":"bad-type","type":"UNKNOWN","workerGroupIds":["g1"]}
                                    """))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(ServerErrorCode.INVALID_POOL_REQUEST.code()));

            // Delete while in-use -> 409 (18020).
            blockDelete.set(true);
            adminMvc.perform(delete("/api/v1/pools/cn-check"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(ServerErrorCode.POOL_IN_USE.code()));

            // Unblocked delete -> 204, and repeat delete -> 204 (idempotent).
            blockDelete.set(false);
            adminMvc.perform(delete("/api/v1/pools/cn-check"))
                    .andExpect(status().isNoContent());
            adminMvc.perform(delete("/api/v1/pools/cn-check"))
                    .andExpect(status().isNoContent());

            // Deleting startup 'any' pool -> 409 (18018).
            adminMvc.perform(delete("/api/v1/pools/any"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(ServerErrorCode.POOL_DIRECTORY_CONFLICT.code()));
        }
    }
}
