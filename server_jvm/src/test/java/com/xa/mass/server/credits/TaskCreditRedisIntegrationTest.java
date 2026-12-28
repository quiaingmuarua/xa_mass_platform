package com.xa.mass.server.credits;

import com.xa.mass.kernel.task.TaskRuntime.*;
import com.xa.mass.server.credits.LegacyPointModels.*;
import com.xa.mass.server.error.*;
import com.xa.mass.server.task.credit.*;
import com.xa.mass.server.testsupport.RedisTestScope;
import com.xa.mass.server.user.UserDirectory;
import io.lettuce.core.RedisClient;
import java.util.*;
import org.junit.jupiter.api.*;
import static com.xa.mass.server.testsupport.ServerIntegrationProfile.REDIS_URL;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("redis-owner")
class TaskCreditRedisIntegrationTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp;
    RedisTestScope scope;
    RedisClient redis;
    CreditAccountStore accounts;
    TaskCreditStartStore starts;
    UserDirectory users;
    TaskDescriptor task;
    @BeforeEach void setup() throws Exception {
        scope = RedisTestScope.create("task_credit"); redis = RedisClient.create(REDIS_URL);
        users = CreditHttpTest.directory(temp);
        accounts = spy(new CreditAccountStore(redis, scope.keyspace()));
        starts = new TaskCreditStartStore(redis, scope.keyspace());
        task = new TaskDescriptor("task", "g", TaskIdleDisposition.CLOSE_WHEN_IDLE,
                Map.of("priority", "50", "maxRetryTimes", "3"), List.of(), "test",
                Map.of("server.projectId", "batch-checks", "server.createdAtMillis", "1", "userId", "1001", "server.inputOwner", "batch-checks"));
    }
    @AfterEach void cleanup() throws Exception {
        starts.close(); accounts.close(); users.close();
        try (var connection = redis.connect()) { scope.cleanup(connection.sync()); }
        redis.shutdown();
    }
    @Test void onlyConfirmedPointIntentsMayBeArchived() throws Exception {
        fund(100);
        var charge = new BusinessCharge("batch-checks", task.taskId(), "check", 2, 7);
        var start = new LegacyPoints.Start(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                "1001","1001",2,charge);
        var content = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(start);
        starts.reserve("task",start.requestId(),content,null);
        assertThatThrownBy(()->LegacyPoints.inspect(scope.keyspace(),REDIS_URL,null))
                .hasMessageContaining("Reconcile unknown");
        accounts.debit("1001","1001",new Debit(start.ledgerRequestId(),charge));
        var copy=new HashMap<String,Map<String,String>>();
        LegacyPoints.inspect(scope.keyspace(),REDIS_URL,copy::put);
        assertThat(copy.get("1001")).containsEntry("balance","86").containsEntry("sequence","2");
        assertThat(accounts.account("1001").balance()).isEqualTo(86);
        copy.get("1001").remove("transaction:1");
        assertThatThrownBy(()->LegacyPoints.verify("1001",copy.get("1001"))).isInstanceOf(RuntimeException.class);
    }

    void fund(long amount) { new CreditService(users, accounts).adjust(users.authenticate("xak_dev_1000"), "1001", new Adjustment(UUID.randomUUID().toString(), amount, "proof")); }

    @Test void startsRetainOpaqueIntentsAndRejectStaleReplacementsAcrossRestart() {
        var first = UUID.randomUUID().toString();
        var next = UUID.randomUUID().toString();
        assertThat(starts.reserve("task",first,"original",null)).isEqualTo("original");
        starts.close();
        starts = new TaskCreditStartStore(redis, scope.keyspace());
        assertThat(starts.reserve("task",first,"other",null)).isEqualTo("original");
        assertThatThrownBy(() -> starts.reserve("task",next,"new",null)).isInstanceOf(ServerException.class);
        assertThat(starts.reserve("task",next,"new",first)).isEqualTo("new");
        assertThat(starts.read("task",null)).isEqualTo("new");
        assertThat(starts.read("task",first)).isEqualTo("original");
        starts.remove("task");
        assertThat(starts.read("task",null)).isNull();
    }
}
