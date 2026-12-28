package com.xa.mass.scenario.batchchecks;

import com.xa.mass.kernel.assignment.EligibilityQuery;
import com.xa.mass.kernel.assignment.RefillTarget;
import com.xa.mass.kernel.assignment.WorkerQuery;
import com.xa.mass.server.task.access.TaskCaller;

import com.xa.mass.server.api.v1.contract.task.TaskCreateRequest;
import com.xa.mass.server.api.v1.contract.task.TaskCreateResponse;
import com.xa.mass.server.api.v1.contract.task.TaskItemRequest;
import com.xa.mass.server.project.ProjectDirectory;
import com.xa.mass.server.project.ProjectTaskQueryService;
import com.xa.mass.server.project.TargetPoolAdmissionService;
import com.xa.mass.server.task.TaskCreationService;
import com.xa.mass.server.task.TaskCreationUnconfirmedException;
import com.xa.mass.server.task.TaskDataService;
import com.xa.mass.workerdelivery.json.Jsons;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import com.xa.mass.server.operation.OperationGuard;
import com.xa.mass.server.task.result.TaskResultsExportService;
import com.xa.mass.server.api.v1.contract.ActionOutcome;
import org.jspecify.annotations.Nullable;
import org.springframework.context.SmartLifecycle;

/** Request-driven creation, file import and result projection over existing Task application services. */
public final class BatchCheckTaskService implements SmartLifecycle, AutoCloseable {
    public static final String PROJECT = "batch-checks";
    private static final int MAX_ACTIVE_IMPORTS = 2;
    private final ProjectDirectory projects;
    private final ProjectTaskQueryService queries;
    private final TaskCreationService creation;
    private final TaskDataService data;

    private final Clock clock;
    private final Object gate = new Object();
    private final OperationGuard operations;
    private final TaskResultsExportService exports;
    private final Supplier<BatchCheckSettings> settingsSupplier;
    private final BatchCheckContracts contracts;
    private final BatchCheckCredits credits;
    private final @Nullable TargetPoolAdmissionService targetPools;
    private volatile boolean running;
    private boolean closed;
    private int active;

    public BatchCheckTaskService(ProjectDirectory projects, ProjectTaskQueryService queries, TaskCreationService creation,
                               TaskDataService data, OperationGuard operations, TaskResultsExportService exports,
                               BatchCheckSettings settings, BatchCheckContracts contracts, BatchCheckCredits credits) {
        this(projects, queries, creation, data, operations, exports, () -> Objects.requireNonNull(settings), contracts, credits, null, Clock.systemUTC());
    }

    public BatchCheckTaskService(ProjectDirectory projects, ProjectTaskQueryService queries, TaskCreationService creation,
                               TaskDataService data, OperationGuard operations, TaskResultsExportService exports,
                               BatchCheckSettings settings, BatchCheckContracts contracts, BatchCheckCredits credits,
                               @Nullable TargetPoolAdmissionService targetPools) {
        this(projects, queries, creation, data, operations, exports, () -> Objects.requireNonNull(settings), contracts, credits, targetPools, Clock.systemUTC());
    }

    BatchCheckTaskService(ProjectDirectory projects, ProjectTaskQueryService queries, TaskCreationService creation,
                        TaskDataService data, OperationGuard operations, TaskResultsExportService exports,
                        BatchCheckSettings settings, BatchCheckContracts contracts, BatchCheckCredits credits, Clock clock) {
        this(projects, queries, creation, data, operations, exports, () -> Objects.requireNonNull(settings), contracts, credits, null, clock);
    }

    BatchCheckTaskService(ProjectDirectory projects, ProjectTaskQueryService queries, TaskCreationService creation,
                        TaskDataService data, OperationGuard operations, TaskResultsExportService exports,
                        BatchCheckSettings settings, BatchCheckContracts contracts, BatchCheckCredits credits,
                        @Nullable TargetPoolAdmissionService targetPools, Clock clock) {
        this(projects, queries, creation, data, operations, exports, () -> Objects.requireNonNull(settings), contracts, credits, targetPools, clock);
    }

    BatchCheckTaskService(ProjectDirectory projects, ProjectTaskQueryService queries, TaskCreationService creation,
                        TaskDataService data, OperationGuard operations, TaskResultsExportService exports,
                        Supplier<BatchCheckSettings> settingsSupplier, BatchCheckContracts contracts, BatchCheckCredits credits,
                        @Nullable TargetPoolAdmissionService targetPools, Clock clock) {
        this.projects = projects; this.queries = queries; this.creation = creation;
        this.data = data;  this.clock = clock; this.operations = operations; this.exports = exports;
        this.settingsSupplier = Objects.requireNonNull(settingsSupplier);
        this.contracts = Objects.requireNonNull(contracts);
        this.credits = Objects.requireNonNull(credits);
        this.targetPools = targetPools;
    }

    private BatchCheckSettings effectiveSettings() {
        return Objects.requireNonNull(settingsSupplier.get(), "effective settings");
    }

    @Override public void start() {
        for (String group : effectiveSettings().workerGroupIds()) projects.requireWorkerGroup(PROJECT, group);
        synchronized (gate) {
            if (closed) throw new IllegalStateException("Batch checks is closed");
            running = true;
        }
    }
    @Override public boolean isRunning() { return running; }
    @Override public int getPhase() { return SmartLifecycle.DEFAULT_PHASE; }
    private void requireRunning() {
        if (!running) throw new RequestFailure(503, "Batch checks unavailable", null);
    }

    public Map<String, Object> catalog() {
        requireRunning();
        var current = effectiveSettings();
        return Map.of("projectId", PROJECT, "name", "批量检查", "version", "0.3.0-preview",
                "checks", current.checks().entrySet().stream().map(entry -> {
                    var check = entry.getValue();
                    var item = new LinkedHashMap<String, Object>();
                    item.put("checkId", entry.getKey());
                    item.put("label", check.label());
                    item.put("workerGroupId", check.workerGroupId());
                    item.put("checkType", check.checkType());
                    item.put("unitPriceUsd", check.unitPrice()==0 ? "" : com.xa.mass.server.credits.CreditModels.usd(check.unitPrice()));
                    item.put("execution", check.execution().toMap());
                    item.put("targetDimensions", targetDimensionsFor(check));
                    return Collections.unmodifiableMap(item);
                }).toList(),
                "checkTypes", contracts.descriptions(), "countries", List.of("CN", "US", "GB"),
                "limits", Map.of("seedsPerImport", BatchCheckSeedFile.MAX_SEEDS, "importFileBytes", BatchCheckSeedFile.MAX_BYTES));
    }

    public TaskCreateResponse create(TaskCaller caller, Map<String, Object> input) {
        caller.requireProject(PROJECT);
        requireRunning();
        var current = effectiveSettings();
        final BatchCheckSpecification specification;
        final BatchCheckSettings.Check app;
        try {
            specification = BatchCheckSpecification.parse(caller, input);
            app = current.requireCheck(specification.checkId());
            if (app.unitPrice()==0) throw new IllegalArgumentException("请先在检查配置中设置 USD 单价并激活");
            contracts.require(app.checkType()).seedType().requireCountry(specification.country());
        }
        catch (IllegalArgumentException invalid) { throw new RequestFailure(400, invalid.getMessage(), null); }
        LocalDate date = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        var parameters = contracts.require(app.checkType()).normalizeParameters(current.parametersFor(app));
        final ResolvedExecution resolved;
        try {
            resolved = resolveExecution(app, specification.workerTarget());
        } catch (IllegalArgumentException invalid) {
            throw new RequestFailure(400, invalid.getMessage(), null);
        }
        var metadata = new LinkedHashMap<>(Map.ofEntries(
                Map.entry("unitPriceUsd", com.xa.mass.server.credits.CreditModels.usd(app.unitPrice())), Map.entry("scenario", PROJECT), Map.entry("inputVersion", "5"),
                Map.entry("seedsPerItem", Integer.toString(app.execution().seedsPerItem())),
                Map.entry("checkId", specification.checkId()), Map.entry("checkLabel", app.label()),
                Map.entry("checkTypeLabel", contracts.require(app.checkType()).label()),
                Map.entry("seedType", contracts.require(app.checkType()).seedType().id()),
                Map.entry("checkType", app.checkType()), Map.entry("contractParameters", Jsons.toJson(parameters)),
                Map.entry("eventCode", app.execution().eventCode()),
                Map.entry("workerSelector", Jsons.toJson(BatchCheckSettings.selectorMap(resolved.selector()))),
                Map.entry("salt", specification.salt(date)), Map.entry("saltDate", date.toString())));
        if (specification.country() != null) metadata.put("country", specification.country());
        if (!specification.workerTarget().isEmpty()) metadata.put("workerTarget", Jsons.toJson(specification.workerTarget()));
        String name = BatchCheckSpecification.taskName(app.label(), specification.country(), clock.instant());
        try {
            return creation.createForRequest(caller, PROJECT, new TaskCreateRequest(specification.requestId(), PROJECT, app.workerGroupId(), 50, 3,
                    resolved.refill(), name, metadata),
                    specification.fingerprint());
        } catch (TaskCreationUnconfirmedException unknown) {
            throw new RequestFailure(503, "创建结果未确认，请核对已知任务；不会自动重建", unknown.taskId());
        }
    }

    private record ResolvedExecution(WorkerQuery selector, List<RefillTarget> refill) {}

    private ResolvedExecution resolveExecution(BatchCheckSettings.Check app, Map<String, List<String>> workerTarget) {
        if (workerTarget.isEmpty()) {
            return new ResolvedExecution(app.execution().workerSelector(), app.execution().refill());
        }
        var targetPool = targetPoolFor(app).orElseThrow(() ->
                new IllegalArgumentException("当前检查能力未绑定支持多维目标筛选的 TargetPool"));
        String consumedPool = targetPool.poolName();
        var baseSelector = app.execution().workerSelector();
        if (!(baseSelector.input() instanceof Map<?, ?> baseInputRaw)) {
            throw new IllegalArgumentException("当前检查能力的查询输入不支持维度合并");
        }
        var mergedSelectorInput = new LinkedHashMap<String, Object>();
        baseInputRaw.forEach((k, v) -> mergedSelectorInput.put(String.valueOf(k), v));
        for (var entry : workerTarget.entrySet()) {
            if (mergedSelectorInput.containsKey(entry.getKey())) {
                throw new IllegalArgumentException("维度 " + entry.getKey() + " 已由检查能力配置固定，不能被单次任务覆盖");
            }
            mergedSelectorInput.put(entry.getKey(), entry.getValue());
        }
        WorkerQuery candidateSelector = new WorkerQuery(baseSelector.executorName(), mergedSelectorInput);
        var candidateRefill = new ArrayList<RefillTarget>(app.execution().refill().size());
        for (var target : app.execution().refill()) {
            if (target.poolName().equals(consumedPool)) {
                var mergedTarget = new LinkedHashMap<String, List<String>>(target.target().query());
                for (var entry : workerTarget.entrySet()) {
                    if (mergedTarget.containsKey(entry.getKey())) {
                        throw new IllegalArgumentException("补给维度 " + entry.getKey() + " 已由检查能力配置固定，不能被单次任务覆盖");
                    }
                    mergedTarget.put(entry.getKey(), entry.getValue());
                }
                candidateRefill.add(RefillTarget.of(target.poolName(), new EligibilityQuery(mergedTarget), target.count()));
            } else {
                candidateRefill.add(target);
            }
        }
        WorkerQuery normalizedSelector = targetPools.normalizeQuery(app.workerGroupId(), candidateSelector);
        List<RefillTarget> normalizedRefill = targetPools.normalizeRefill(app.workerGroupId(), candidateRefill);
        if (Jsons.toJson(BatchCheckSettings.selectorMap(normalizedSelector)).length() > 4096) {
            throw new IllegalArgumentException("workerTarget 合并后的查询超出 Task metadata 4096 字符限制");
        }
        return new ResolvedExecution(normalizedSelector, normalizedRefill);
    }

    private Optional<TargetPoolAdmissionService.TargetPool> targetPoolFor(BatchCheckSettings.Check app) {
        if (targetPools == null) {
            return Optional.empty();
        }
        return targetPools.targetPoolForFunction(app.workerGroupId(), app.execution().workerSelector().executorName());
    }

    private List<Map<String, Object>> targetDimensionsFor(BatchCheckSettings.Check app) {
        var targetPool = targetPoolFor(app);
        if (targetPool.isEmpty() || targetPool.get().dimensions().isEmpty()) {
            return List.of();
        }
        Map<?, ?> selectorInput = app.execution().workerSelector().input() instanceof Map<?, ?> map ? map : Map.of();
        return targetPool.get().dimensions().stream().map(dim -> {
            var row = new LinkedHashMap<String, Object>();
            row.put("name", dim.name());
            row.put("source", dim.source());
            row.put("propertyKey", dim.propertyKey());
            row.put("required", dim.required());
            Object pinned = selectorInput.get(dim.name());
            if (pinned instanceof List<?> list && !list.isEmpty()) {
                row.put("pinnedValues", list.stream().map(String::valueOf).toList());
            }
            return Collections.unmodifiableMap(row);
        }).toList();
    }

    private ProjectTaskQueryService.Entry requireCheck(TaskCaller caller, String taskId) {
        requireRunning();
        var entry = queries.get(caller, PROJECT, taskId);
        if (!isCheckTask(entry)) throw new RequestFailure(400, "只支持批量检查有限任务", taskId);
        return entry;
    }


    public ImportReceipt importSeeds(TaskCaller caller, String taskId, InputStream input) {
        synchronized (gate) {
            requireRunning();
            if (active >= MAX_ACTIVE_IMPORTS) throw new RequestFailure(429, "导入繁忙，请稍后重新发起", taskId);
            active++;
        }
        try {
            return operations.taskMutation(taskId, () -> {
                var entry = requireCheck(caller, taskId);
                credits.requireEditable(caller, taskId);
                if (!"pre_review".equals(entry.scoreBand()))
                    throw new RequestFailure(409, "只有新版本待审核任务支持导入", taskId);
                final BatchCheckTaskSnapshot snapshot;
                try { snapshot = BatchCheckTaskSnapshot.read(entry.task().workerGroupId(), entry.task().metadata(), contracts); }
                catch (RuntimeException invalid) { throw new RequestFailure(400, "任务执行配置不可用：" + invalid.getMessage(), taskId); }
                long added = 0, existing = 0;
                try (var file = BatchCheckSeedFile.read(input, snapshot.contract(), snapshot.context().country());
                     var groups = file.prepareGroups(snapshot);
                     var reader = Files.newBufferedReader(groups.file(), StandardCharsets.UTF_8)) {
                    var batch = new ArrayList<TaskItemRequest>(100);
                    boolean finished = false;
                    while (!finished) {
                        requireRunning();
                        batch.clear();
                        while (batch.size() < 100) {
                            String line = reader.readLine();
                            if (line == null) { finished = true; break; }
                            var group = Jsons.parseObject(line);
                            var payload = BatchCheckSettings.map(group.get("payload"), "group.payload");
                            batch.add(new TaskItemRequest((String) group.get("messageId"),
                                    snapshot.eventCode(), payload, 5, null, snapshot.selector()));
                        }
                        if (batch.isEmpty()) break;
                        var effects = data.importFiniteTaskItems(caller, PROJECT, taskId, List.copyOf(batch));
                        boolean confirmed = true;
                        for (var item : batch) {
                            var effect = effects.get(item.messageId());
                            if (effect != null && effect.status() == ActionOutcome.Status.APPLIED) added++;
                            else if (effect != null && effect.status() == ActionOutcome.Status.UNCHANGED) existing++;
                            else confirmed = false;
                        }
                        if (!confirmed) throw new IllegalStateException("Item import is unconfirmed");
                    }
                    return new ImportReceipt(taskId, file.inputCount(), file.emptyCount(), file.duplicateCount(), file.uniqueCount(), groups.itemCount(), added, existing);
                } catch (RequestFailure invalid) {
                    var failure = new RequestFailure(invalid.status, invalid.getMessage(), taskId);
                    failure.confirmedAdded = added; failure.existing = existing; throw failure;
                } catch (IOException | RuntimeException unknown) {
                    var failure = new RequestFailure(503, "导入结果未确认，已确认批次保留；请核对实际数量或显式重新导入", taskId);
                    failure.confirmedAdded = added; failure.existing = existing; failure.initCause(unknown); throw failure;
                }
            });
        } finally { synchronized (gate) { active--; gate.notifyAll(); } }
    }

    public CsvExport export(TaskCaller caller, String taskId, String filter) {
        var task = requireCheck(caller, taskId).task();
        var snapshot = BatchCheckTaskSnapshot.read(task.workerGroupId(), task.metadata(), contracts);
        return operations.taskMutation(taskId, () -> BatchCheckResultViews.export(taskId, snapshot, filter,
                consume -> exports.forEachResult(caller, taskId, row -> { requireRunning(); consume.accept(row); })));
    }

    public void transferExport(CsvExport file, OutputStream output) throws IOException { exports.transferAndDelete(file.file(), output); }
    public record CsvExport(Path file, String fileName, long count) { }
    public record ImportReceipt(String taskId, long inputCount, long emptyCount, long duplicateCount, int uniqueCount, int itemCount, long addedCount, long existingCount) { }

    public Map<String, Object> results(TaskCaller caller, String taskId) {
        var task = requireCheck(caller, taskId).task();
        var snapshot = BatchCheckTaskSnapshot.read(task.workerGroupId(), task.metadata(), contracts);
        return BatchCheckResultViews.preview(taskId, snapshot, data.previewTaskResults(caller, taskId));
    }

    private static boolean isCheckTask(ProjectTaskQueryService.Entry entry) {
        return entry.task() != null && "CLOSE_WHEN_IDLE".equals(entry.task().idleDisposition())
                && PROJECT.equals(entry.task().metadata().get("scenario"))
                && PROJECT.equals(entry.task().metadata().get(TaskCaller.INPUT_OWNER));
    }

    @Override public void stop() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        synchronized (gate) {
            closed = true; running = false;
            while (active > 0 && System.nanoTime() < deadline) {
                try { TimeUnit.NANOSECONDS.timedWait(gate, Math.max(1, deadline - System.nanoTime())); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
            }
        }
    }
    @Override public void close() { stop(); }

    static final class RequestFailure extends RuntimeException {
        final int status;
        final String taskId;
        Long confirmedAdded, existing;
        RequestFailure(int status, String message, String taskId) { super(message); this.status = status; this.taskId = taskId; }
    }
}
