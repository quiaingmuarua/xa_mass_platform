package com.xa.mass.server.credits;

import com.xa.mass.kernel.task.TaskRuntime.*;
import com.xa.mass.server.credits.CreditModels.*;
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
    TaskCreditService service;
    UserDirectory users;
    TaskDescriptor task;
    @BeforeEach void setup() throws Exception {
        scope = RedisTestScope.create("task_credit"); redis = RedisClient.create(REDIS_URL);
        users = CreditHttpTest.directory(temp);
        accounts = spy(new CreditAccountStore(redis, scope.keyspace()));
        starts = new TaskCreditStartStore(redis, scope.keyspace());
        service = new TaskCreditService(starts, fixture(), users);
        task = new TaskDescriptor("task", "g", TaskIdleDisposition.CLOSE_WHEN_IDLE,
                Map.of("priority", "50", "maxRetryTimes", "3"), List.of(), "test",
                Map.of("server.projectId", "batch-checks", "server.createdAtMillis", "1", "userId", "1001", "server.inputOwner", "batch-checks"));
    }
    @AfterEach void cleanup() throws Exception {
        starts.close(); accounts.close(); users.close();
        try (var connection = redis.connect()) { scope.cleanup(connection.sync()); }
        redis.shutdown();
    }
    TaskCreditConfirmation confirmation(long seeds, long amount) { return new TaskCreditConfirmation(UUID.randomUUID().toString(), seeds, amount); }
    BusinessCharge business(long seeds) { return new BusinessCharge("batch-checks", task.taskId(), "check", 2, seeds); }
    // Original-format Redis receipts exercise recovery of the Redis intent independently
    // of the PostgreSQL purchase proof in BatchChecksIntegrationTest.
    TaskCreditService.Payments fixture(){
        return new TaskCreditService.Payments(){
            TaskCreditService.Payment payment(CreditAdjustmentResponse response){
                return new TaskCreditService.Payment(response.status(),null,response.rejectionCode());
            }
            public TaskCreditService.Payment receipt(TaskCreditStartStore.Start start){
                return payment(accounts.debitReceipt(start.userId(),start.ledgerRequestId()));
            }
            public TaskCreditService.Payment debit(TaskCreditStartStore.Start start){
                return payment(accounts.debit(start.userId(),start.actorUserId(),new Debit(start.ledgerRequestId(),start.business())));
            }
        };
    }
    @Test void onlyConfirmedPointIntentsMayBeArchived() throws Exception {
        fund(100);
        var c = confirmation(7,14);
        var start = new TaskCreditStartStore.Start(c.requestId(), UUID.randomUUID().toString(),
                "1001","1001",2,business(7));
        starts.reserve("task",start,null);
        assertThatThrownBy(()->LegacyPoints.inspect(scope.keyspace(),REDIS_URL,null))
                .hasMessageContaining("Reconcile unknown");
        service.continueStart(start);
        var copy=new HashMap<String,Map<String,String>>();
        LegacyPoints.inspect(scope.keyspace(),REDIS_URL,copy::put);
        assertThat(copy.get("1001")).containsEntry("balance","86").containsEntry("sequence","2");
        assertThat(accounts.account("1001").balance()).isEqualTo(86);
        copy.get("1001").remove("transaction:1");
        assertThatThrownBy(()->LegacyPoints.verify("1001",copy.get("1001"))).isInstanceOf(RuntimeException.class);
    }

    void fund(long amount) { new CreditService(users, accounts).adjust(users.authenticate("xak_dev_1000"), "1001", new Adjustment(UUID.randomUUID().toString(), amount, "proof")); }

    @Test void lostDebitResponseReconcilesAcrossRestartWithoutAnotherCharge() {
        fund(100);
        var caller = users.authenticate("xak_dev_1000");
        var confirmation = confirmation(7, 14);
        doAnswer(call -> { call.callRealMethod(); throw new ServerException(ServerErrorCode.CREDIT_UNAVAILABLE, "proof.lostResponse", null, null); })
                .when(accounts).debit(anyString(), anyString(), any());
        assertThatThrownBy(() -> service.start(caller, task, 2, confirmation, business(7))).isInstanceOf(ServerException.class);
        assertThat(service.observe(caller, task, confirmation.requestId()).receipt().status()).isEqualTo("applied");
        starts.close(); accounts.close();
        starts = new TaskCreditStartStore(redis, scope.keyspace()); accounts = new CreditAccountStore(redis, scope.keyspace());
        service = new TaskCreditService(starts, fixture(), users);
        var recovered = service.retained(caller, task, 2, confirmation);
        service.continueStart(recovered);
        assertThat(accounts.account("1001").balance()).isEqualTo(86);
        assertThat(accounts.account("1000").balance()).isZero();
        assertThat(accounts.transactions("1001", null, 50).response().entries()).hasSize(2);
        assertThat(service.start(caller, task, 2, confirmation(7, 14), business(7))).isEqualTo(recovered);
        assertThatThrownBy(() -> service.requireEditable(caller, task)).isInstanceOf(ServerException.class);
        service.beforeClose(caller, task); // No refund; closing and retention cannot change the account.
        starts.remove(task.taskId());
        assertThat(accounts.account("1001").balance()).isEqualTo(86);
        assertThat(accounts.debitReceipt("1001", recovered.ledgerRequestId()).status()).isEqualTo("applied");
    }
    @Test void insufficientAttemptRemainsRejectedAndNewExplicitAttemptCanStart() {
        var caller = users.authenticate("xak_dev_1001");
        var first = confirmation(7, 14);
        assertThatThrownBy(() -> service.start(caller, task, 2, first, business(7))).isInstanceOf(ServerException.class);
        service.requireEditable(caller, task);
        fund(100);
        assertThatThrownBy(() -> service.start(caller, task, 2, first, business(7))).isInstanceOf(ServerException.class);
        var second = confirmation(7, 14);
        service.start(caller, task, 2, second, business(7));
        assertThat(service.observe(caller, task, first.requestId()).receipt().status()).isEqualTo("rejected");
        assertThat(accounts.account("1001").balance()).isEqualTo(86);
    }
    @Test void pendingIntentBlocksImportDifferentAttemptAndClosureAndUnauthorizedCallerReadsNothing() {
        fund(100);
        var caller = users.authenticate("xak_dev_1001");
        var request = confirmation(7, 14);
        doThrow(new ServerException(ServerErrorCode.CREDIT_UNAVAILABLE, "proof.beforeDebit", null, null)).when(accounts).debit(anyString(), anyString(), any());
        assertThatThrownBy(() -> service.start(caller, task, 2, request, business(7))).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> service.beforeClose(caller, task)).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> service.requireEditable(caller, task)).isInstanceOf(ServerException.class);
        assertThatThrownBy(() -> service.start(caller, task, 2, confirmation(7, 14), business(7))).isInstanceOf(ServerException.class);
        clearInvocations(accounts);
        assertThatThrownBy(() -> service.observe(users.authenticate("xak_dev_1002"), task, request.requestId())).isInstanceOf(ServerException.class);
        verifyNoInteractions(accounts);
    }
}
