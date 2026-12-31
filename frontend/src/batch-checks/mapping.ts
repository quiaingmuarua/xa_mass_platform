import type { WorkerGroupBindings } from "@/runtime-viewer/worker-group-bindings";
import type { CheckType, SeedType } from "./model";
import {
  settingsIdentity,
  type BatchCheckConfigurationView,
  type BatchCheckSettings
} from "./settings";

export type CheckDiffStatus = "effective" | "added" | "modified";

export type GroupBindingsLoadStatus = "ready" | "loading" | "error" | "unavailable";

export interface GroupBindingsLookupEntry {
  snapshot?: WorkerGroupBindings;
  loading: boolean;
  stale: boolean;
  error: string;
}

export type MappingDiagnosticCode =
  | "contract_unknown"
  | "group_unregistered"
  | "event_undeclared"
  | "function_disabled"
  | "pool_disabled"
  | "selector_refill_mismatch"
  | "window_feedback_missing_event";

export interface MappingDiagnostic {
  code: MappingDiagnosticCode;
  severity: "warning" | "info";
  title: string;
  detail: string;
}

export interface MappedRefillView {
  poolName: string;
  target: unknown;
  targetSummary: string;
  count: number;
  enabled: boolean | null;
}

export interface MappedFixedWindowView {
  poolName: string;
  functionName: string;
  windowMillis: number;
  maxCount: number;
  windowSummary: string;
  timestampProperty: string;
  countProperty: string;
  observationEventName: string;
  feedbackEvents: string[];
  feedbackCoversEvent: boolean;
}

export interface MappedTargetPoolView {
  poolName: string;
  functionName: string;
  dimensionsSummary: string;
  dimensions: WorkerGroupBindings["targetPools"][number]["dimensions"];
  fixedWindow: {
    windowMillis: number;
    maxCount: number;
    windowSummary: string;
    timestampProperty: string;
    countProperty: string;
    feedbackCoversEvent: boolean;
  } | null;
  cooldownUntilProperty: string | null;
  cooldownFeedbackCoversEvent: boolean;
}

export interface MappedFeedbackProjectionView {
  kind: string;
  observationEvents: string[];
  messageEvents: string[];
  targetProperties: string[];
  parametersSummary: string;
  coversEvent: boolean;
}

export interface CheckMappingView {
  checkId: string;
  label: string;
  seedType?: SeedType;
  unitPricePoints: string;
  seedsPerItem: number;
  maxSeedsPerItem?: number;
  diffStatus: CheckDiffStatus;

  // Stage 2: Contract & parameter mapping (Tier A: business constraints)
  checkType: string;
  contract?: CheckType;
  parameterSource: "check" | "typeDefault" | "missing";
  effectiveParameters?: Record<string, unknown>;

  // Stage 3: Target capability binding (Tier B: host capability)
  workerGroupId: string;
  eventCode: string;
  bindingsStatus: GroupBindingsLoadStatus;
  bindingsStale: boolean;
  bindingsError: string;
  bindingsReadAt?: string;
  groupRegistered: boolean | null;
  eventDeclared: boolean | null;
  groupEventCount: number | null;

  // Stage 4: Scheduling Pool & fixed-window constraints (Tier B + Tier C)
  selector: {
    executorName: string;
    input: unknown;
    summary: string;
    consumedPool: string | null | undefined;
    enabled: boolean | null;
  };
  refills: MappedRefillView[];
  fixedWindows: MappedFixedWindowView[];
  targetPools: MappedTargetPoolView[];
  feedbackProjections: MappedFeedbackProjectionView[];
  poolBrief: string;
  diagnostics: MappingDiagnostic[];
}

export interface RemovedCheckSummary {
  checkId: string;
  label: string;
  checkType: string;
  workerGroupId: string;
}

export interface ConfigurationMappingModel {
  checks: CheckMappingView[];
  removedChecks: RemovedCheckSummary[];
  totalDiagnostics: number;
}

export function formatDurationMillis(millis: number): string {
  const formatted = millis.toLocaleString("zh-CN") + " ms";
  if (millis % 60000 === 0 && millis >= 60000) {
    return `${formatted}（${millis / 60000} 分钟）`;
  }
  if (millis % 1000 === 0 && millis >= 1000) {
    return `${formatted}（${millis / 1000} 秒）`;
  }
  return formatted;
}

export function formatRefillTarget(target: unknown): string {
  if (!target || typeof target !== "object" || Array.isArray(target)) {
    return target === undefined ? "无额外属性筛选" : JSON.stringify(target);
  }
  const entries = Object.entries(target as Record<string, unknown>);
  if (!entries.length) return "无额外属性筛选";
  return entries
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([key, values]) =>
      Array.isArray(values)
        ? `${key} ∈ [${values.map(String).join(", ")}]`
        : `${key} = ${JSON.stringify(values)}`
    )
    .join(" 且 ");
}

export function formatRefillListSummary(
  refills: { poolName: string; target: unknown; count: number }[]
): string {
  if (!refills.length) return "空供给（不主动补货）";
  return refills
    .map((item) => {
      const targetText = formatRefillTarget(item.target);
      const countText = item.count.toLocaleString("zh-CN");
      return targetText === "无额外属性筛选"
        ? `${item.poolName} · 水位 ${countText}`
        : `${item.poolName} · 水位 ${countText}（${targetText}）`;
    })
    .join("；");
}

export function formatWorkerSelectorSummary(selector: {
  executorName: string;
  input: unknown;
}): string {
  const serialized = JSON.stringify(selector.input);
  return `${selector.executorName}(${serialized === undefined ? "" : serialized})`;
}

function resolveParameters(
  check: BatchCheckSettings["checks"][string],
  typeDefaults: BatchCheckSettings["common"]["typeDefaults"]
): {
  source: "check" | "typeDefault" | "missing";
  value?: Record<string, unknown>;
} {
  if (check.parameters !== undefined) {
    return { source: "check", value: check.parameters };
  }
  if (Object.prototype.hasOwnProperty.call(typeDefaults, check.checkType)) {
    return { source: "typeDefault", value: typeDefaults[check.checkType] };
  }
  return { source: "missing" };
}

function checkIdentity(
  check: BatchCheckSettings["checks"][string],
  typeDefaults: BatchCheckSettings["common"]["typeDefaults"]
): string {
  const resolved = resolveParameters(check, typeDefaults);
  return settingsIdentity({
    label: check.label,
    unitPricePoints: check.unitPricePoints,
    workerGroupId: check.workerGroupId,
    execution: check.execution,
    checkType: check.checkType,
    effectiveParameters: resolved.value ?? null
  });
}

function computePoolBrief(
  refills: MappedRefillView[],
  fixedWindows: MappedFixedWindowView[],
  targetPools: MappedTargetPoolView[],
  selectorPool: string | null | undefined,
  executorName: string
): string {
  if (targetPools.length) {
    return targetPools
      .map((tp) => {
        const parts: string[] = [];
        if (tp.dimensions.length) {
          parts.push(tp.dimensions.map((d) => d.name).join("×"));
        }
        if (tp.fixedWindow) {
          const secs =
            tp.fixedWindow.windowMillis % 1000 === 0
              ? `${tp.fixedWindow.windowMillis / 1000}s`
              : `${tp.fixedWindow.windowMillis}ms`;
          parts.push(`${secs}/${tp.fixedWindow.maxCount}次`);
        }
        if (tp.cooldownUntilProperty) {
          parts.push("冷却");
        }
        return parts.length ? `${tp.poolName} (${parts.join(" · ")})` : tp.poolName;
      })
      .join(" · ");
  }
  if (fixedWindows.length) {
    return fixedWindows
      .map((win) => {
        const secs =
          win.windowMillis % 1000 === 0
            ? `${win.windowMillis / 1000}s`
            : `${win.windowMillis}ms`;
        return `${win.poolName} (${secs}/${win.maxCount}次)`;
      })
      .join(" · ");
  }
  const names = [...new Set(refills.map((item) => item.poolName))];
  if (names.length) return names.join(" · ");
  if (selectorPool) return selectorPool;
  return executorName;
}

export function buildCheckMappings(
  snapshot: BatchCheckConfigurationView,
  bindingsLookup?: (workerGroupId: string) => GroupBindingsLookupEntry | undefined
): ConfigurationMappingModel {
  const savedConfig = snapshot.saved.configuration;
  const effectiveConfig = snapshot.effective.configuration;
  const contractsById = new Map(
    snapshot.checkTypes.map((contract) => [contract.id, contract])
  );

  const checks: CheckMappingView[] = Object.entries(savedConfig.checks)
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([checkId, check]) => {
      const contract = contractsById.get(check.checkType);
      const effectiveCheck = effectiveConfig.checks[checkId];
      const diffStatus: CheckDiffStatus = !effectiveCheck
        ? "added"
        : checkIdentity(check, savedConfig.common.typeDefaults) ===
            checkIdentity(effectiveCheck, effectiveConfig.common.typeDefaults)
          ? "effective"
          : "modified";

      const resolvedParams = resolveParameters(check, savedConfig.common.typeDefaults);
      const bindingEntry = bindingsLookup?.(check.workerGroupId);
      const binding = bindingEntry?.snapshot;
      const bindingsStatus: GroupBindingsLoadStatus = !bindingsLookup
        ? "unavailable"
        : binding
          ? "ready"
          : bindingEntry?.loading
            ? "loading"
            : bindingEntry?.error
              ? "error"
              : "unavailable";

      const diagnostics: MappingDiagnostic[] = [];
      if (!contract) {
        diagnostics.push({
          code: "contract_unknown",
          severity: "warning",
          title: "未知契约类型",
          detail: `当前进程未注册契约 ${check.checkType}，请核对 checkType 是否拼写正确。`
        });
      }

      const groupRegistered = binding ? binding.workerGroup !== null : null;
      const eventDeclared =
        binding && binding.workerGroup !== null
          ? binding.workerGroup.eventCodes.includes(check.execution.eventCode)
          : null;
      const groupEventCount =
        binding && binding.workerGroup !== null
          ? binding.workerGroup.eventCodes.length
          : null;

      if (groupRegistered === false) {
        diagnostics.push({
          code: "group_unregistered",
          severity: "warning",
          title: "目标 WorkerGroup 未在当前运行实例注册",
          detail: `Group ${check.workerGroupId} 当前无注册描述；保存前仍可修改，但重启前需先在宿主注册该 Group。`
        });
      } else if (eventDeclared === false) {
        diagnostics.push({
          code: "event_undeclared",
          severity: "warning",
          title: "目标 Group 未声明该执行事件",
          detail: `Group ${check.workerGroupId} 的 eventCodes 未包含 ${check.execution.eventCode}，启动校验或派发将被拒绝。`
        });
      }

      const matchedFunction = binding?.matching.functions.find(
        (fn) => fn.name === check.execution.workerSelector.executorName
      );
      const functionEnabled = binding ? matchedFunction !== undefined : null;
      const consumedPool = binding
        ? matchedFunction
          ? matchedFunction.poolName
          : undefined
        : undefined;

      if (functionEnabled === false) {
        diagnostics.push({
          code: "function_disabled",
          severity: "warning",
          title: "查询函数未在该 Group 启用",
          detail: `Group ${check.workerGroupId} 的 Matching 配置未启用 ${check.execution.workerSelector.executorName}。`
        });
      }

      const enabledPools = binding ? new Set(binding.matching.pools) : undefined;
      const refills: MappedRefillView[] = check.execution.refill.map((item) => {
        const enabled = enabledPools ? enabledPools.has(item.poolName) : null;
        if (enabled === false) {
          diagnostics.push({
            code: "pool_disabled",
            severity: "warning",
            title: `补给 Pool ${item.poolName} 未启用`,
            detail: `Group ${check.workerGroupId} 的 Matching 配置未启用 Pool ${item.poolName}。`
          });
        }
        return {
          poolName: item.poolName,
          target: item.target,
          targetSummary: formatRefillTarget(item.target),
          count: item.count,
          enabled
        };
      });

      if (consumedPool && !refills.some((item) => item.poolName === consumedPool)) {
        diagnostics.push({
          code: "selector_refill_mismatch",
          severity: "warning",
          title: "查询消费 Pool 与补给声明不匹配",
          detail: `查询函数 ${check.execution.workerSelector.executorName} 消费 Pool ${consumedPool}，但 execution.refill 未声明该 Pool，任务可能持续缺少候选 Worker。`
        });
      }

      const referencedPools = new Set<string>([
        ...refills.map((item) => item.poolName),
        ...(consumedPool ? [consumedPool] : [])
      ]);

      const fixedWindows: MappedFixedWindowView[] = (binding?.fixedWindowPools ?? [])
        .filter(
          (pool) =>
            referencedPools.has(pool.poolName) ||
            pool.functionName === check.execution.workerSelector.executorName
        )
        .map((pool) => {
          const feedbackCoversEvent = pool.feedback.messageEvents.includes(
            check.execution.eventCode
          );
          if (!feedbackCoversEvent) {
            diagnostics.push({
              code: "window_feedback_missing_event",
              severity: "warning",
              title: `窗口 ${pool.poolName} 的 Feedback 未覆盖当前事件`,
              detail: `宿主窗口 ${pool.poolName} 仅监听 [${pool.feedback.messageEvents.join("、")}]，不包含 ${check.execution.eventCode}；该事件派发不会写入 ${pool.countProperty}，窗口限频将静默不生效。`
            });
          }
          return {
            poolName: pool.poolName,
            functionName: pool.functionName,
            windowMillis: pool.windowMillis,
            maxCount: pool.maxCount,
            windowSummary: `${formatDurationMillis(pool.windowMillis)} · 观察阈值 ${pool.maxCount.toLocaleString("zh-CN")} 次`,
            timestampProperty: pool.timestampProperty,
            countProperty: pool.countProperty,
            observationEventName: pool.feedback.observationEventName,
            feedbackEvents: pool.feedback.messageEvents,
            feedbackCoversEvent
          };
        });

      const allFeedbackProjections = binding?.feedbackProjections ?? [];
      const eventCoveredBy = (
        proj: WorkerGroupBindings["feedbackProjections"][number]
      ) =>
        proj.messageEvents.includes("*") ||
        proj.messageEvents.includes(check.execution.eventCode);

      const targetPools: MappedTargetPoolView[] = (binding?.targetPools ?? [])
        .filter(
          (pool) =>
            referencedPools.has(pool.poolName) ||
            pool.functionName === check.execution.workerSelector.executorName
        )
        .map((pool) => {
          const fw = pool.fixedWindow;
          const windowCovered = fw
            ? allFeedbackProjections.some(
                (proj) =>
                  proj.targetProperties.includes(fw.timestampProperty) &&
                  proj.targetProperties.includes(fw.countProperty) &&
                  eventCoveredBy(proj)
              )
            : true;
          if (fw && !windowCovered) {
            diagnostics.push({
              code: "window_feedback_missing_event",
              severity: "warning",
              title: `TargetPool ${pool.poolName} 的窗口反馈未覆盖当前事件`,
              detail: `TargetPool ${pool.poolName} 读取 ${fw.timestampProperty} / ${fw.countProperty}，但当前 Group 的 feedback-projections 未对 ${check.execution.eventCode} 写入该窗口属性。`
            });
          }
          const cooldownCovered = pool.cooldownUntilProperty
            ? allFeedbackProjections.some(
                (proj) =>
                  proj.targetProperties.includes(pool.cooldownUntilProperty!) &&
                  eventCoveredBy(proj)
              )
            : true;
          return {
            poolName: pool.poolName,
            functionName: pool.functionName,
            dimensionsSummary:
              pool.dimensions
                .map(
                  (d) =>
                    `${d.name}(${d.source}.${d.propertyKey}${d.required ? "" : ",可选"})`
                )
                .join(" × ") || "无维度",
            dimensions: pool.dimensions,
            fixedWindow: fw
              ? {
                  windowMillis: fw.windowMillis,
                  maxCount: fw.maxCount,
                  windowSummary: `${formatDurationMillis(fw.windowMillis)} · 观察阈值 ${fw.maxCount.toLocaleString("zh-CN")} 次`,
                  timestampProperty: fw.timestampProperty,
                  countProperty: fw.countProperty,
                  feedbackCoversEvent: windowCovered
                }
              : null,
            cooldownUntilProperty: pool.cooldownUntilProperty,
            cooldownFeedbackCoversEvent: cooldownCovered
          };
        });

      const relevantReadProps = new Set<string>();
      for (const tp of targetPools) {
        if (tp.fixedWindow) {
          relevantReadProps.add(tp.fixedWindow.timestampProperty);
          relevantReadProps.add(tp.fixedWindow.countProperty);
        }
        if (tp.cooldownUntilProperty) relevantReadProps.add(tp.cooldownUntilProperty);
      }
      const feedbackProjections: MappedFeedbackProjectionView[] = allFeedbackProjections
        .filter(
          (proj) =>
            relevantReadProps.size > 0 &&
            proj.targetProperties.some((prop) => relevantReadProps.has(prop))
        )
        .map((proj) => ({
          kind: proj.kind,
          observationEvents: proj.observationEvents,
          messageEvents: proj.messageEvents,
          targetProperties: proj.targetProperties,
          parametersSummary: Object.entries(proj.parameters)
            .map(([k, v]) => `${k}=${v}`)
            .join("，"),
          coversEvent: eventCoveredBy(proj)
        }));

      return {
        checkId,
        label: check.label,
        seedType: contract?.seedType,
        unitPricePoints: check.unitPricePoints,
        seedsPerItem: check.execution.seedsPerItem,
        maxSeedsPerItem: contract?.maxSeedsPerItem,
        diffStatus,
        checkType: check.checkType,
        contract,
        parameterSource: resolvedParams.source,
        effectiveParameters: resolvedParams.value,
        workerGroupId: check.workerGroupId,
        eventCode: check.execution.eventCode,
        bindingsStatus,
        bindingsStale: bindingEntry?.stale ?? false,
        bindingsError: bindingEntry?.error ?? "",
        bindingsReadAt: binding?.readAt,
        groupRegistered,
        eventDeclared,
        groupEventCount,
        selector: {
          executorName: check.execution.workerSelector.executorName,
          input: check.execution.workerSelector.input,
          summary: formatWorkerSelectorSummary(check.execution.workerSelector),
          consumedPool,
          enabled: functionEnabled
        },
        refills,
        fixedWindows,
        targetPools,
        feedbackProjections,
        poolBrief: computePoolBrief(
          refills,
          fixedWindows,
          targetPools,
          consumedPool,
          check.execution.workerSelector.executorName
        ),
        diagnostics
      };
    });

  const removedChecks: RemovedCheckSummary[] = Object.entries(effectiveConfig.checks)
    .filter(
      ([checkId]) => !Object.prototype.hasOwnProperty.call(savedConfig.checks, checkId)
    )
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([checkId, check]) => ({
      checkId,
      label: check.label,
      checkType: check.checkType,
      workerGroupId: check.workerGroupId
    }));

  const totalDiagnostics = checks.reduce(
    (sum, item) => sum + item.diagnostics.length,
    0
  );

  return { checks, removedChecks, totalDiagnostics };
}
