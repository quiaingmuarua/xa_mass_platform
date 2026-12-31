import { sessionAuthHeaders } from "@/access-session";
import {
  checkCreditsSchema,
  CheckStartUnconfirmed,
  type CheckCreditConfirmation,
  type CheckCredits
} from "./credits";
import {
  createProjectSource,
  countFrom,
  type ProjectTask
} from "@/task-management/projects";
import { HttpFiniteTaskClient } from "@/task-management/http-client";
import {
  type TaskCaller,
  TaskApiError,
  requireCaller,
  callerHeaders
} from "@/task-caller";
import { z } from "zod";
import { configurationViewSchema, type BatchCheckConfigurationView } from "./settings";
import type { ImportSnapshot, ImportReceipt } from "./import-model";
import type { PreviewState, ExportFilter, TaskActivity } from "./workbench";
import {
  catalogSchema,
  taskSchema,
  resultSchema,
  listSchema,
  type Catalog,
  type CheckDetail,
  type CheckTask,
  type CreateCheckTask
} from "./model";

export interface BatchCheckTaskSource {
  readonly mode: "api" | "mock";
  catalog(signal?: AbortSignal): Promise<Catalog>;
  loadConfiguration(caller: TaskCaller): Promise<BatchCheckConfigurationView>;
  saveConfiguration(
    caller: TaskCaller,
    expectedFingerprint: string,
    configuration: Record<string, unknown>
  ): Promise<BatchCheckConfigurationView>;
  activateConfiguration(
    caller: TaskCaller,
    expectedFingerprint: string
  ): Promise<BatchCheckConfigurationView>;
  simulateConfigurationRestart?(caller: TaskCaller): Promise<void>;
  listTasks(
    caller: TaskCaller,
    userId?: string
  ): Promise<{ tasks: CheckTask[]; truncated: boolean }>;
  loadTask(caller: TaskCaller, taskId: string): Promise<CheckDetail>;
  createTask(caller: TaskCaller, input: CreateCheckTask): Promise<{ taskId: string }>;
  importSeeds?(
    caller: TaskCaller,
    taskId: string,
    file: Blob,
    summary?: ImportSnapshot
  ): Promise<ImportReceipt>;
  loadCredits(
    caller: TaskCaller,
    taskId: string,
    requestId?: string
  ): Promise<CheckCredits>;
  simulateStartResponseLoss?(caller: TaskCaller): void;
  // Explicit Mock interactions for the design preview; the API capabilities remain unchanged.
  approveTask?(
    caller: TaskCaller,
    taskId: string,
    expectedCount: number,
    credits: CheckCreditConfirmation
  ): Promise<void>;
  closeTask?(caller: TaskCaller, taskId: string): Promise<void>;
  advanceTask?(caller: TaskCaller, taskId: string, late?: boolean): Promise<void>;
  completeTask?(caller: TaskCaller, taskId: string): Promise<void>;
  previewState?(caller: TaskCaller, taskId: string): PreviewState;
  loadImport?(caller: TaskCaller, taskId: string): Promise<ImportSnapshot | undefined>;
  loadActivity?(caller: TaskCaller, taskId: string): Promise<TaskActivity[]>;
  exportCounts?(
    caller: TaskCaller,
    taskId: string
  ): Promise<Record<ExportFilter, number>>;
  exportTask?(
    caller: TaskCaller,
    taskId: string,
    filter: "all" | "matched" | "unmatched"
  ): Promise<{ blob: Blob; fileName: string; count: number }>;
}
export class BatchCheckCreationUnconfirmed extends Error {
  constructor(public readonly taskId?: string) {
    super("提交结果未确认。请核对任务列表，不会自动重试或重新创建。");
  }
}
export class BatchCheckImportUnconfirmed extends Error {
  constructor(
    public readonly taskId: string,
    message = "导入结果未确认，请核对实际数量或显式重新导入。"
  ) {
    super(message);
  }
}
export class BatchCheckConfigurationUnconfirmed extends Error {
  constructor(
    message = "配置保存未确认，编辑内容已保留。请重新读取核对，不会自动重试保存。"
  ) {
    super(message);
  }
}
async function requireResponse(response: Response): Promise<Response> {
  if (!response.ok) {
    const value = z
      .object({
        message: z.string().optional(),
        taskId: z.string().optional(),
        confirmedAddedCount: z.number().int().nonnegative().optional(),
        existingCount: z.number().int().nonnegative().optional()
      })
      .safeParse(await response.json().catch(() => null));
    let message = value.success
      ? (value.data.message ?? `请求失败 (${response.status})`)
      : `请求失败 (${response.status})`;
    if (value.success && value.data.confirmedAddedCount !== undefined)
      message += `；本次已确认新增 ${value.data.confirmedAddedCount} 个执行项`;
    if (value.success && value.data.existingCount !== undefined)
      message += `，已存在 ${value.data.existingCount} 个执行项`;
    throw new TaskApiError(
      response.status,
      message,
      value.success ? value.data.taskId : undefined
    );
  }
  return response;
}
async function request(
  path: string,
  body?: unknown,
  signal?: AbortSignal,
  caller?: TaskCaller
): Promise<unknown> {
  const response = await fetch(`/api/v1/batch-checks${path}`, {
    method: body === undefined ? "GET" : "POST",
    headers: {
      "Content-Type": "application/json",
      ...(caller ? callerHeaders(caller) : sessionAuthHeaders())
    },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal
  });
  return (await requireResponse(response)).json();
}
export class ApiBatchCheckTaskSource implements BatchCheckTaskSource {
  readonly mode = "api";
  private readonly taskClient = new HttpFiniteTaskClient("/api");
  private readonly imports = new Map<string, ImportSnapshot>();
  async catalog(signal?: AbortSignal) {
    return catalogSchema.parse(await request("/catalog", undefined, signal));
  }
  async loadConfiguration(caller: TaskCaller) {
    return configurationViewSchema.parse(
      await request("/configuration", undefined, undefined, caller)
    );
  }
  async saveConfiguration(
    caller: TaskCaller,
    expectedFingerprint: string,
    configuration: Record<string, unknown>
  ) {
    try {
      const response = await requireResponse(
        await fetch("/api/v1/batch-checks/configuration", {
          method: "PUT",
          headers: {
            "Content-Type": "application/json",
            ...(caller ? callerHeaders(caller) : sessionAuthHeaders())
          },
          body: JSON.stringify({ expectedFingerprint, configuration })
        })
      );
      return configurationViewSchema.parse(await response.json());
    } catch (error) {
      if (
        error instanceof TaskApiError &&
        error.status >= 400 &&
        error.status < 500 &&
        error.status !== 408
      )
        throw error;
      throw new BatchCheckConfigurationUnconfirmed();
    }
  }
  async activateConfiguration(caller: TaskCaller, expectedFingerprint: string) {
    try {
      const response = await requireResponse(
        await fetch("/api/v1/batch-checks/configuration:activate", {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            ...(caller ? callerHeaders(caller) : sessionAuthHeaders())
          },
          body: JSON.stringify({ expectedFingerprint })
        })
      );
      return configurationViewSchema.parse(await response.json());
    } catch (error) {
      if (
        error instanceof TaskApiError &&
        error.status >= 400 &&
        error.status < 500 &&
        error.status !== 408
      )
        throw error;
      throw new BatchCheckConfigurationUnconfirmed(
        "配置热生效结果未确认，请重新读取核对，不会自动重试。"
      );
    }
  }
  async listTasks(caller: TaskCaller, userId?: string) {
    const source = createProjectSource("/api", "api", requireCaller(caller));
    const page = await source.tasks("batch-checks", undefined, userId);
    return listSchema.parse({
      tasks: page.tasks.map(checkTaskView),
      truncated: page.truncated
    });
  }
  async loadTask(caller: TaskCaller, taskId: string): Promise<CheckDetail> {
    caller = requireCaller(caller);
    const entry = await createProjectSource("/api", "api", caller).task(
      "batch-checks",
      taskId
    );
    if (entry.retention?.phase === "RELEASED")
      return { task: checkTaskView(entry), results: [], resultsTruncated: false };
    const preview = z
      .object({
        taskId: z.literal(taskId),
        results: z.array(resultSchema).max(100),
        truncated: z.boolean()
      })
      .strict()
      .parse(
        await request(
          `/tasks/${encodeURIComponent(taskId)}/results`,
          undefined,
          undefined,
          caller
        )
      );
    return {
      task: checkTaskView(entry),
      results: preview.results,
      resultsTruncated: preview.truncated
    };
  }
  async createTask(caller: TaskCaller, input: CreateCheckTask) {
    try {
      if (
        "userId" in input ||
        "role" in input ||
        "simulation" in input ||
        "appId" in input
      )
        throw new TaskApiError(400, "Unknown application check fields");
      const requestBody = {
        requestId: input.requestId,
        checkId: input.checkId,
        country: input.country
      };
      return z
        .object({ taskId: z.string().min(1) })
        .parse(await request("/tasks", requestBody, undefined, caller));
    } catch (error) {
      if (
        error instanceof TaskApiError &&
        error.status >= 400 &&
        error.status < 500 &&
        error.status !== 408
      )
        throw error;
      throw new BatchCheckCreationUnconfirmed(
        error instanceof TaskApiError ? error.taskId : undefined
      );
    }
  }
  async importSeeds(
    caller: TaskCaller,
    taskId: string,
    file: Blob,
    summary?: ImportSnapshot
  ): Promise<ImportReceipt> {
    try {
      const response = await requireResponse(
        await fetch(
          `/api/v1/batch-checks/tasks/${encodeURIComponent(taskId)}/seeds:import`,
          {
            method: "POST",
            headers: {
              "Content-Type": "text/plain;charset=UTF-8",
              ...callerHeaders(caller)
            },
            body: file
          }
        )
      );
      const count = z.number().int().nonnegative();
      const receipt = z
        .object({
          taskId: z.literal(taskId),
          inputCount: count,
          emptyCount: count,
          duplicateCount: count,
          uniqueCount: count,
          itemCount: count,
          addedCount: count,
          existingCount: count
        })
        .parse(await response.json());
      if (summary)
        this.imports.set(
          caller.userId + "/" + taskId,
          structuredClone({ ...summary, receipt })
        );
      return receipt;
    } catch (error) {
      if (error instanceof TaskApiError && error.status < 500 && error.status !== 408)
        throw error;
      throw new BatchCheckImportUnconfirmed(
        taskId,
        error instanceof Error ? error.message : undefined
      );
    }
  }
  async loadImport(caller: TaskCaller, taskId: string) {
    requireCaller(caller);
    const saved = this.imports.get(caller.userId + "/" + taskId);
    return saved ? structuredClone(saved) : undefined;
  }
  async loadCredits(caller: TaskCaller, taskId: string, requestId?: string) {
    return checkCreditsSchema.parse(
      await request(
        `/tasks/${encodeURIComponent(taskId)}/credits${requestId ? "?requestId=" + encodeURIComponent(requestId) : ""}`,
        undefined,
        undefined,
        requireCaller(caller)
      )
    );
  }
  async approveTask(
    caller: TaskCaller,
    taskId: string,
    expectedCount: number,
    credits: CheckCreditConfirmation
  ) {
    try {
      await this.taskClient.approveTask(
        requireCaller(caller),
        taskId,
        expectedCount,
        credits
      );
    } catch (error) {
      const status =
        typeof error === "object" && error && "status" in error
          ? Number(error.status)
          : undefined;
      if (status && status >= 400 && status < 500 && status !== 408) throw error;
      throw new CheckStartUnconfirmed();
    }
  }
  async closeTask(caller: TaskCaller, taskId: string) {
    await this.taskClient.closeTask(requireCaller(caller), taskId);
  }
  async exportTask(caller: TaskCaller, taskId: string, filter: ExportFilter) {
    const response = await requireResponse(
      await fetch(
        `/api/v1/batch-checks/tasks/${encodeURIComponent(taskId)}/results:export?filter=${filter}`,
        { method: "POST", headers: callerHeaders(caller) }
      )
    );
    const header = response.headers.get("X-Export-Count");
    if (header === null) throw new Error("导出数量未确认");
    const count = z.number().int().nonnegative().parse(Number(header));
    return { blob: await response.blob(), fileName: `${taskId}-${filter}.csv`, count };
  }
}

export function checkTaskView(entry: ProjectTask): CheckTask {
  const metadata = entry.task?.metadata ?? {};
  const row: Record<string, unknown> = {
    taskId: entry.taskId,
    createdAtMillis: entry.createdAtMillis,
    workerGroupId: entry.task?.workerGroupId ?? null,
    managed: entry.task?.idleDisposition === "PARK_WHEN_IDLE",
    state: entry.scoreBand,
    retention: entry.retention,
    ...(entry.task?.name ? { name: entry.task.name } : {}),
    ...(metadata.userId ? { userId: metadata.userId } : {})
  };
  if (entry.task?.config) {
    const rawPriority = entry.task.config.priority;
    if (rawPriority !== undefined && /^\d+$/.test(rawPriority))
      row.taskPriority = Number(rawPriority);
    const rawRetries = entry.task.config.maxRetryTimes;
    if (rawRetries !== undefined && /^\d+$/.test(rawRetries))
      row.taskMaxRetryTimes = Number(rawRetries);
  }
  if (metadata["server.inputOwner"] === "batch-checks") {
    for (const key of [
      "checkId",
      "country",
      "salt",
      "saltDate",
      "inputVersion",
      "checkType",
      "checkLabel",
      "checkTypeLabel",
      "seedType",
      "eventCode"
    ])
      if (metadata[key] !== undefined) row[key] = metadata[key];
    row.refill = entry.task?.refill;
    if (metadata.unitPricePoints !== undefined)
      row.unitPricePoints = metadata.unitPricePoints;
    if (metadata.seedsPerItem !== undefined) {
      const size = Number(metadata.seedsPerItem);
      if (Number.isInteger(size) && size >= 1 && size <= 100) row.seedsPerItem = size;
      else row.configurationError = "任务分组配置无法解析";
    }
    for (const key of ["contractParameters", "workerSelector", "workerTarget"]) {
      if (metadata[key]) {
        try {
          row[key] = JSON.parse(metadata[key]);
        } catch {
          row.configurationError = "任务执行配置无法解析";
        }
      }
    }
    if (entry.stats)
      Object.assign(row, {
        totalCount: entry.stats.total,
        activeCount: countFrom(entry.stats, 1),
        failedCount: countFrom(entry.stats, 5),
        succeededCount: countFrom(entry.stats, 6, 9)
      });
  }
  return taskSchema.parse(row);
}
