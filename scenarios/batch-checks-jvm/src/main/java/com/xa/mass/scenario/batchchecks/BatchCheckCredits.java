package com.xa.mass.scenario.batchchecks;

import com.xa.mass.kernel.task.TaskRuntime.TaskDescriptor;
import com.xa.mass.scenario.batchchecks.BatchChargeStore.Charge;
import com.xa.mass.scenario.batchchecks.BatchChargeStore.Payment;
import com.xa.mass.scenario.batchchecks.BatchChargeStore.Start;
import com.xa.mass.server.task.credit.TaskCreditStartStore;
import java.util.UUID;
import java.util.function.Predicate;
import tools.jackson.databind.json.JsonMapper;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.project.ProjectTaskQueryService;
import com.xa.mass.server.task.FiniteTaskApprovalAdmission;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.task.credit.TaskCreditConfirmation;
import com.xa.mass.server.task.directory.TaskAttribution;
import org.jspecify.annotations.Nullable;

/** Batch Checks owns seed interpretation and the immutable price, not account or approval mutations. */
public final class BatchCheckCredits implements FiniteTaskApprovalAdmission {
    private final TaskDataService data;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final TaskCreditStartStore starts;
    private final BatchChargeStore charges;
    private final Predicate<String> userExists;
    private final PlatformWallet accounts;
    private final ProjectTaskQueryService queries;
    private final OperationGuard operations;
    private final BatchCheckContracts contracts;
    public BatchCheckCredits(TaskDataService data, TaskCreditStartStore starts, BatchChargeStore charges,
            Predicate<String> userExists, PlatformWallet accounts,
            ProjectTaskQueryService queries, OperationGuard operations, BatchCheckContracts contracts) {
        this.data = data; this.starts = starts; this.accounts = accounts; this.queries = queries;
        this.charges = charges; this.userExists = userExists;
        this.operations = operations; this.contracts = contracts;
    }
    @Override public String inputOwner() { return BatchCheckTaskService.PROJECT; }
    public record View(String taskId, String userId, String unitPricePoints, long itemCount, long seedCount, String amountPoints,
                       String balancePoints, String status, @Nullable String requestId, String requestStatus,
                       @Nullable String rejectionCode, @Nullable Charge transaction) {}
    private record Quote(long itemCount, long seedCount, long unitPrice) { long amount() { return unitPrice * seedCount; } }

    public View view(TaskCaller caller, String taskId, @Nullable String requestId) {
        caller.requireProject(inputOwner());
        return operations.taskMutation(taskId, () -> {
            var task = data.requireFiniteInputTask(caller, inputOwner(), taskId);
            var state = queries.get(caller, inputOwner(), taskId).scoreBand();
            if (savedPrice(task)==null) {
                return new View(taskId, TaskAttribution.require(task.metadata()).userId(), null,0,0,null,null,
                        "legacy",requestId,"not_observed",null,null);
            }
            var observed = observe(caller, task, requestId);
            var saved = observed != null || requestId == null ? observed : observe(caller, task, null);
            String owner = TaskAttribution.require(task.metadata()).userId();
            caller.requirePermission("credits.view");
            if (!owner.equals(caller.userId())) {
                caller.requirePlatformManagement();
                caller.requirePermission("credits.manage");
            }
            String balance=accounts.balance(owner).availablePoints();
            Quote quote;
            if (saved != null) {
                var start = saved.start();
                quote = new Quote(start.itemCount(), start.business().quantity(), start.business().unitPrice());
                // A fresh confirmation after a rejected attempt reflects any subsequent imports.
                if (requestId == null && saved.receipt().status().equals("rejected") && "pre_review".equals(state)) quote = quote(caller, task);
            } else quote = "pre_review".equals(state) ? quote(caller, task) : new Quote(0, 0, unitPrice(task));
            String receiptStatus = observed == null ? "not_observed" : observed.receipt().status();
            String status = observed == null ? "ready" : switch (receiptStatus) {
                case "applied" -> "pre_review".equals(state) ? "charged" : "terminal".equals(state) ? "closed" : "started";
                case "rejected" -> "rejected";
                default -> "debit_unconfirmed";
            };
            return new View(taskId, owner, BatchCharge.points(quote.unitPrice()), quote.itemCount(), quote.seedCount(), BatchCharge.points(quote.amount()), balance,
                    status, observed == null ? requestId : observed.start().requestId(), receiptStatus,
                    observed == null ? null : observed.receipt().rejectionCode(), observed == null ? null : observed.receipt().transaction());
        });
    }
    @Override public void beforeApprove(TaskCaller caller, TaskDescriptor task, long expectedItemCount, @Nullable TaskCreditConfirmation confirmation) {
        caller.requireInput(task, inputOwner());
        if (savedPrice(task)==null) throw invalid("旧积分任务不能再次批准");
        if (confirmation == null) throw invalid("Batch Checks 启动需要费用确认");
        final long expected;
        try {
            expected = BatchCharge.micros(confirmation.expectedAmountPoints());
        } catch (IllegalArgumentException badPrice) {
            throw invalid("请确认有效的 points 金额");
        }

        // The shared Task mutation guard covers observation, the receipt and Kernel approval.
        var prior = observe(caller, task, confirmation.requestId());
        var active = prior != null ? prior : observe(caller, task, null);
        if (active != null && (prior != null || !active.receipt().status().equals("rejected"))) {
            var start = active.start();
            if (start.itemCount() != expectedItemCount || start.business().quantity() != confirmation.expectedSeedCount()
                    || start.business().amount() != expected
                    || prior != null && !start.actorUserId().equals(caller.userId())) throw conflict();
            // A confirmed charge is immutable. Continuing the Task needs no new wallet operation.
            if (active.receipt().status().equals("applied")) return;
            if (active.receipt().status().equals("rejected")) throw rejected();
            if (prior == null) throw unavailable("已有启动请求未确认，请使用原 requestId 核对", null);
            var current = quote(caller, task);
            if (current.itemCount() != start.itemCount() || current.seedCount() != start.business().quantity()
                    || current.unitPrice() != start.business().unitPrice()) throw conflict();
            charge(start);
            return;
        }

        var quote = quote(caller, task);
        if (quote.itemCount() != expectedItemCount || quote.seedCount() != confirmation.expectedSeedCount()
                || quote.amount() != expected) throw conflict();
        String owner = TaskAttribution.require(task.metadata()).userId();
        if (owner == null || !userExists.test(owner))
            throw new ServerException(ServerErrorCode.CREDIT_ACCOUNT_NOT_FOUND, "batchChecks.credits", "任务所有者已不存在", null);

        var business = new BatchCharge(inputOwner(), task.taskId(), task.metadata().get("checkId"),
                quote.unitPrice(), quote.seedCount());
        var start = new Start(confirmation.requestId(), UUID.randomUUID().toString(), owner,
                caller.userId(), expectedItemCount, business);
        String encoded = JSON.writeValueAsString(start);
        var saved = starts.reserve(task.taskId(), start.requestId(), encoded,
                active == null ? null : active.start().requestId());
        if (!encoded.equals(saved)) throw conflict();
        charge(start);
    }

    private void charge(Start start) {
        var decision = charges.debit(start);
        if (decision.status().equals("rejected")) throw rejected();
        if (!decision.status().equals("applied")) throw unavailable("请核对原启动请求", null);
    }

    private record Observation(Start start, Payment receipt) {}

    private @Nullable Observation observe(TaskCaller caller, TaskDescriptor task, @Nullable String requestId) {
        caller.requireTask(task);
        var encoded = starts.read(task.taskId(), requestId);
        if (encoded == null) return null;
        final Start start;
        try {
            start = JSON.readValue(encoded, Start.class);
        } catch (RuntimeException corrupt) {
            throw unavailable("无法核对原启动请求", corrupt);
        }
        if (!task.taskId().equals(start.business().taskId())
                || !start.business().checkId().equals(task.metadata().get("checkId"))
                || !start.userId().equals(TaskAttribution.require(task.metadata()).userId())
                || requestId != null && !requestId.equals(start.requestId()))
            throw unavailable("启动快照与当前任务不一致", null);
        return new Observation(start, charges.receipt(start));
    }

    @Override public void beforeClose(TaskCaller caller, TaskDescriptor task) {
        if (savedPrice(task)==null) return;
        var active = observe(caller, task, null);
        if (active != null && active.receipt().status().equals("not_observed"))
            throw unavailable("请核对或继续原启动请求，再关闭任务", null);
    }

    public void requireEditable(TaskCaller caller, String taskId) {
        var active = observe(caller, data.requireFiniteInputTask(caller, inputOwner(), taskId), null);
        if (active != null && !active.receipt().status().equals("rejected"))
            throw new ServerException(ServerErrorCode.TASK_STATE_CONFLICT, "batchChecks.import",
                    "启动扣款已受理，不能继续导入。请核对原启动操作", null);
    }

    private static ServerException conflict() {
        return new ServerException(ServerErrorCode.CREDIT_ADJUSTMENT_CONFLICT, "batchChecks.confirm",
                "输入、费用或原启动请求不一致，请重新核对", null);
    }
    private static ServerException rejected() {
        return new ServerException(ServerErrorCode.CREDIT_BALANCE_INSUFFICIENT, "batchChecks.charge", null, null);
    }
    private static ServerException unavailable(String message, Throwable failure) {
        return new ServerException(ServerErrorCode.CREDIT_UNAVAILABLE, "batchChecks.credits", message, failure);
    }
    private Quote quote(TaskCaller caller, TaskDescriptor task) {
        var snapshot = BatchCheckTaskSnapshot.read(task.workerGroupId(), task.metadata(), contracts);
        long price = unitPrice(task);
        long[] seeds = {0};
        long items = data.visitFiniteTaskInputs(caller, inputOwner(), task.taskId(), item -> {
            var input = snapshot.inputSeeds(item.payload());
            if (!snapshot.eventCode().equals(item.eventCode()) || !snapshot.messageId(input).equals(item.messageId()))
                throw invalid("存储输入与任务检查配置不一致");
            if (seeds[0] > BatchCharge.MAX_MICROS / price - input.size()) throw invalid("积分总额超出计价范围");
            seeds[0] += input.size();
        });
        return new Quote(items, seeds[0], price);
    }
    private static String savedPrice(TaskDescriptor task) {
        var metadata=task.metadata();
        // The request and purchase identity of an already created Task must survive the unit cutover.
        if (metadata.containsKey("unitPricePoints") && metadata.containsKey("unitPriceUsd")) throw conflict();
        return metadata.getOrDefault("unitPricePoints",metadata.get("unitPriceUsd"));
    }

    private static long unitPrice(TaskDescriptor task) {
        try {
            return BatchCharge.micros(savedPrice(task));
        } catch (IllegalArgumentException invalid) { throw invalid("任务缺少有效的固定单价"); }
    }
    private static ServerException invalid(String message) { return new ServerException(ServerErrorCode.INVALID_CREDIT_REQUEST, "batchChecks.credits", message, null); }
}
