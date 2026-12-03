import type { WorkerGroupBindings } from "@/runtime-viewer/worker-group-bindings";
import { rangeExamples, type CheckType } from "./model";
import {
  formatConfigurationDocument,
  SIMULATED_CONTRACT,
  type BatchCheckSettings
} from "./settings";

export type CheckEditorMode = "create" | "edit" | "duplicate";
export type EditorPoolMode = "target_pool" | "fixed_window" | "basic_pool" | "custom";

export type CheckEntry = BatchCheckSettings["checks"][string];

export interface CheckEditorDraft {
  mode: CheckEditorMode;
  originalCheckId?: string;
  checkId: string;
  label: string;
  checkType: string;
  unitPrice: number;
  seedsPerItem: number;
  workerGroupId: string;
  eventCode: string;
  poolMode: EditorPoolMode;
  selectedPoolName: string;
  selectedFunctionName: string;
  refillCount: number;
  pinnedTargetDimensions: Record<string, string[]>;
  basicCountryFilter: string[];
  customRefillJson: string;
  customSelectorJson: string;
  useTypeDefaultParameters: boolean;
  parametersJson: string;
}

export interface HostPoolOption {
  mode: Exclude<EditorPoolMode, "custom">;
  poolName: string;
  functionName: string;
  label: string;
  detail: string;
  dimensions: WorkerGroupBindings["targetPools"][number]["dimensions"];
}

export const EDITOR_DIMENSION_PRESETS: Record<string, string[]> = {
  country: ["CN", "US", "GB"],
  device: ["android", "ios"]
};

export function dimensionPresetsFor(name: string): string[] {
  return EDITOR_DIMENSION_PRESETS[name] ?? [];
}

function isPlainRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function normalizeStringList(raw: unknown): string[] | null {
  if (!Array.isArray(raw)) return null;
  const out: string[] = [];
  for (const item of raw) {
    if (typeof item !== "string" || !item.trim()) return null;
    out.push(item.trim());
  }
  return [...new Set(out)].sort();
}

function normalizeTargetMap(raw: unknown): Record<string, string[]> | null {
  if (!isPlainRecord(raw)) return null;
  const result: Record<string, string[]> = {};
  for (const [key, value] of Object.entries(raw)) {
    const trimmedKey = key.trim();
    if (!trimmedKey) return null;
    const list = normalizeStringList(value);
    if (!list || list.length === 0) return null;
    result[trimmedKey] = list;
  }
  return result;
}

function mapsEqual(a: Record<string, string[]>, b: Record<string, string[]>): boolean {
  const keysA = Object.keys(a).sort();
  const keysB = Object.keys(b).sort();
  if (keysA.length !== keysB.length) return false;
  return keysA.every((key, idx) => {
    if (key !== keysB[idx]) return false;
    const listA = a[key];
    const listB = b[key];
    return listA.length === listB.length && listA.every((v, i) => v === listB[i]);
  });
}

function clonePlain<T>(value: T): T {
  return JSON.parse(JSON.stringify(value)) as T;
}

function formatJson(value: unknown): string {
  return formatConfigurationDocument(value);
}

export function listHostPoolOptions(bindings?: WorkerGroupBindings): HostPoolOption[] {
  if (!bindings) return [];
  const options: HostPoolOption[] = [];
  const coveredPools = new Set<string>();

  for (const tp of bindings.targetPools) {
    coveredPools.add(tp.poolName);
    const dims = tp.dimensions.map((d) => d.name).join(" × ") || "无维度";
    const extras: string[] = [dims];
    if (tp.fixedWindow) {
      extras.push(
        `${Math.round(tp.fixedWindow.windowMillis / 1000)}s / ${tp.fixedWindow.maxCount} 次`
      );
    }
    if (tp.cooldownUntilProperty) extras.push("失败冷却");
    options.push({
      mode: "target_pool",
      poolName: tp.poolName,
      functionName: tp.functionName,
      label: `${tp.poolName}（TargetPool）`,
      detail: `${tp.functionName} · ${extras.join(" · ")}`,
      dimensions: tp.dimensions
    });
  }

  for (const fw of bindings.fixedWindowPools) {
    if (coveredPools.has(fw.poolName)) continue;
    coveredPools.add(fw.poolName);
    options.push({
      mode: "fixed_window",
      poolName: fw.poolName,
      functionName: fw.functionName,
      label: `${fw.poolName}（固定窗口 Pool）`,
      detail: `${fw.functionName} · ${Math.round(fw.windowMillis / 1000)}s / ${fw.maxCount} 次`,
      dimensions: []
    });
  }

  for (const poolName of bindings.matching.pools) {
    if (coveredPools.has(poolName)) continue;
    const fn = bindings.matching.functions.find((item) => item.poolName === poolName);
    if (!fn) continue;
    // A Pool/function association does not describe its input protocol. Only
    // offer forms for protocols this editor actually knows; others use JSON.
    const supported =
      (poolName === "any" && fn.name === "worker.any") ||
      (poolName === "country" && fn.name === "worker.country") ||
      (poolName === "messaging" && fn.name === "worker.messaging.available");
    if (!supported) continue;
    coveredPools.add(poolName);
    options.push({
      mode: "basic_pool",
      poolName,
      functionName: fn.name,
      label: `${poolName}（基础 Pool）`,
      detail: fn.name,
      dimensions: []
    });
  }

  return options;
}

export function defaultParametersForType(
  checkType: string,
  checkTypes: CheckType[],
  typeDefaults: Record<string, Record<string, unknown>>
): Record<string, unknown> {
  if (typeDefaults[checkType]) return clonePlain(typeDefaults[checkType]);
  const contract = checkTypes.find((c) => c.id === checkType);
  if (contract) return clonePlain(contract.parameterExample);
  if (checkType === SIMULATED_CONTRACT) {
    return { ranges: clonePlain(rangeExamples["混合"]), delayMs: [10, 50] };
  }
  return {};
}

export function createBlankCheckDraft(
  checkTypes: CheckType[],
  typeDefaults: Record<string, Record<string, unknown>>,
  availableGroupIds: string[],
  firstGroupBindings?: WorkerGroupBindings
): CheckEditorDraft {
  const defaultContract = checkTypes[0];
  const checkType = defaultContract?.id ?? SIMULATED_CONTRACT;
  const workerGroupId = firstGroupBindings?.workerGroupId ?? availableGroupIds[0] ?? "";
  const eventCode = firstGroupBindings?.workerGroup?.eventCodes[0] ?? "";
  const poolOptions = listHostPoolOptions(firstGroupBindings);
  const preferredPool = poolOptions[0];
  const hasTypeDefault = Object.prototype.hasOwnProperty.call(typeDefaults, checkType);
  const defaultParams = defaultParametersForType(checkType, checkTypes, typeDefaults);

  const draft: CheckEditorDraft = {
    mode: "create",
    checkId: "",
    label: "",
    checkType,
    unitPrice: 1,
    seedsPerItem: 1,
    workerGroupId,
    eventCode,
    poolMode: preferredPool ? preferredPool.mode : "custom",
    selectedPoolName: preferredPool?.poolName ?? "",
    selectedFunctionName: preferredPool?.functionName ?? "",
    refillCount: 100,
    pinnedTargetDimensions: {},
    basicCountryFilter: [],
    customRefillJson: formatJson(
      preferredPool
        ? [
            {
              poolName: preferredPool.poolName,
              target: {},
              count: 100
            }
          ]
        : []
    ),
    customSelectorJson: formatJson({
      executorName: preferredPool?.functionName ?? "",
      input: {}
    }),
    useTypeDefaultParameters: hasTypeDefault,
    parametersJson: formatJson(defaultParams)
  };
  return draft;
}

function nextDuplicateCheckId(baseId: string, existingIds: Set<string>): string {
  const stem = `${baseId}-copy`;
  if (!existingIds.has(stem)) return stem;
  for (let i = 2; i < 1000; i++) {
    const candidate = `${stem}-${i}`;
    if (!existingIds.has(candidate)) return candidate;
  }
  return `${stem}-${Date.now()}`;
}

export function checkToEditorDraft(
  checkId: string,
  check: CheckEntry,
  checkTypes: CheckType[],
  typeDefaults: Record<string, Record<string, unknown>>,
  existingCheckIds: string[],
  bindings?: WorkerGroupBindings,
  mode: "edit" | "duplicate" = "edit"
): CheckEditorDraft {
  const existingSet = new Set(existingCheckIds);
  const resolvedCheckId =
    mode === "duplicate" ? nextDuplicateCheckId(checkId, existingSet) : checkId;
  const resolvedLabel = mode === "duplicate" ? `${check.label}（副本）` : check.label;
  const hasTypeDefault = Object.prototype.hasOwnProperty.call(
    typeDefaults,
    check.checkType
  );
  const useTypeDefaultParameters = check.parameters === undefined && hasTypeDefault;
  const effectiveParams =
    check.parameters ??
    defaultParametersForType(check.checkType, checkTypes, typeDefaults);

  const customRefillJson = formatJson(check.execution.refill);
  const customSelectorJson = formatJson(check.execution.workerSelector);

  let poolMode: EditorPoolMode = "custom";
  let selectedPoolName = check.execution.refill[0]?.poolName ?? "any";
  let selectedFunctionName = check.execution.workerSelector.executorName;
  let refillCount = check.execution.refill[0]?.count ?? 100;
  let pinnedTargetDimensions: Record<string, string[]> = {};
  let basicCountryFilter: string[] = [];

  if (check.execution.refill.length === 1) {
    const onlyRefill = check.execution.refill[0];
    const refillTarget = normalizeTargetMap(onlyRefill.target);
    const selectorInput = normalizeTargetMap(check.execution.workerSelector.input);
    const countryInput = normalizeStringList(check.execution.workerSelector.input);
    const poolOptions = listHostPoolOptions(bindings);
    const matchedOption = poolOptions.find(
      (opt) =>
        opt.poolName === onlyRefill.poolName &&
        opt.functionName === check.execution.workerSelector.executorName
    );

    if (
      matchedOption?.mode === "target_pool" &&
      refillTarget !== null &&
      selectorInput !== null &&
      mapsEqual(refillTarget, selectorInput)
    ) {
      const allowedDims = new Set(matchedOption.dimensions.map((d) => d.name));
      if (Object.keys(refillTarget).every((k) => allowedDims.has(k))) {
        poolMode = "target_pool";
        selectedPoolName = matchedOption.poolName;
        selectedFunctionName = matchedOption.functionName;
        refillCount = onlyRefill.count;
        pinnedTargetDimensions = clonePlain(refillTarget);
      }
    } else if (
      matchedOption?.mode === "fixed_window" &&
      refillTarget !== null &&
      selectorInput !== null &&
      Object.keys(refillTarget).length === 0 &&
      Object.keys(selectorInput).length === 0
    ) {
      poolMode = "fixed_window";
      selectedPoolName = matchedOption.poolName;
      selectedFunctionName = matchedOption.functionName;
      refillCount = onlyRefill.count;
    } else if (
      onlyRefill.poolName === "any" &&
      check.execution.workerSelector.executorName === "worker.any" &&
      refillTarget !== null &&
      selectorInput !== null &&
      Object.keys(refillTarget).length === 0 &&
      Object.keys(selectorInput).length === 0
    ) {
      poolMode = "basic_pool";
      selectedPoolName = "any";
      selectedFunctionName = "worker.any";
      refillCount = onlyRefill.count;
    } else if (
      onlyRefill.poolName === "country" &&
      check.execution.workerSelector.executorName === "worker.country" &&
      refillTarget !== null &&
      ((countryInput !== null &&
        countryInput.length > 0 &&
        mapsEqual(refillTarget, { "worker.country": countryInput })) ||
        (selectorInput !== null &&
          Object.keys(selectorInput).length === 0 &&
          Object.keys(refillTarget).length === 0))
    ) {
      poolMode = "basic_pool";
      selectedPoolName = "country";
      selectedFunctionName = "worker.country";
      refillCount = onlyRefill.count;
      basicCountryFilter = [...(refillTarget["worker.country"] ?? [])];
    } else if (
      matchedOption?.mode === "basic_pool" &&
      refillTarget !== null &&
      selectorInput !== null &&
      Object.keys(refillTarget).length === 0 &&
      Object.keys(selectorInput).length === 0
    ) {
      poolMode = "basic_pool";
      selectedPoolName = matchedOption.poolName;
      selectedFunctionName = matchedOption.functionName;
      refillCount = onlyRefill.count;
    }
  }

  return {
    mode,
    originalCheckId: mode === "edit" ? checkId : undefined,
    checkId: resolvedCheckId,
    label: resolvedLabel,
    checkType: check.checkType,
    unitPrice: check.unitPrice,
    seedsPerItem: check.execution.seedsPerItem,
    workerGroupId: check.workerGroupId,
    eventCode: check.execution.eventCode,
    poolMode,
    selectedPoolName,
    selectedFunctionName,
    refillCount,
    pinnedTargetDimensions,
    basicCountryFilter,
    customRefillJson,
    customSelectorJson,
    useTypeDefaultParameters,
    parametersJson: formatJson(effectiveParams)
  };
}

export function applyPoolSelectionToDraft(
  draft: CheckEditorDraft,
  poolMode: EditorPoolMode,
  poolName: string,
  bindings?: WorkerGroupBindings
): CheckEditorDraft {
  const next = clonePlain(draft);
  if (poolMode === "custom") {
    try {
      const currentEntry = buildCheckEntryFromDraft(draft);
      next.customRefillJson = formatJson(currentEntry.execution.refill);
      next.customSelectorJson = formatJson(currentEntry.execution.workerSelector);
    } catch {
      // Retain existing custom JSON if current draft had temporary syntax issues
    }
    next.poolMode = "custom";
    return next;
  }

  const options = listHostPoolOptions(bindings);
  const matched = options.find(
    (opt) => opt.mode === poolMode && opt.poolName === poolName
  );
  next.poolMode = poolMode;
  next.selectedPoolName = poolName;
  if (matched) {
    next.selectedFunctionName = matched.functionName;
    if (poolMode === "target_pool") {
      const allowed = new Set(matched.dimensions.map((d) => d.name));
      const kept: Record<string, string[]> = {};
      for (const [k, v] of Object.entries(next.pinnedTargetDimensions)) {
        if (allowed.has(k) && v.length > 0) kept[k] = [...v];
      }
      next.pinnedTargetDimensions = kept;
    } else {
      next.pinnedTargetDimensions = {};
    }
  } else if (poolMode === "basic_pool" && poolName === "any") {
    next.selectedFunctionName = "worker.any";
    next.pinnedTargetDimensions = {};
    next.basicCountryFilter = [];
  } else if (poolMode === "basic_pool" && poolName === "country") {
    next.selectedFunctionName = "worker.country";
    next.pinnedTargetDimensions = {};
  }
  return next;
}

export function applyGroupBindingsToDraft(
  draft: CheckEditorDraft,
  nextGroupId: string,
  bindings?: WorkerGroupBindings
): CheckEditorDraft {
  const next = clonePlain(draft);
  next.workerGroupId = nextGroupId;
  if (!bindings) return next;

  const declaredEvents = bindings.workerGroup?.eventCodes ?? [];
  if (
    declaredEvents.length > 0 &&
    (!next.eventCode || !declaredEvents.includes(next.eventCode))
  ) {
    next.eventCode = declaredEvents[0];
  }

  if (next.poolMode === "custom") return next;

  const options = listHostPoolOptions(bindings);
  const stillAvailable = options.find(
    (opt) => opt.poolName === next.selectedPoolName && opt.mode === next.poolMode
  );
  if (stillAvailable) {
    return applyPoolSelectionToDraft(
      next,
      stillAvailable.mode,
      stillAvailable.poolName,
      bindings
    );
  }
  if (options.length > 0) {
    return applyPoolSelectionToDraft(
      next,
      options[0].mode,
      options[0].poolName,
      bindings
    );
  }
  return next;
}

export function applyCheckTypeToDraft(
  draft: CheckEditorDraft,
  nextCheckType: string,
  checkTypes: CheckType[],
  typeDefaults: Record<string, Record<string, unknown>>
): CheckEditorDraft {
  const next = clonePlain(draft);
  next.checkType = nextCheckType;
  const contract = checkTypes.find((c) => c.id === nextCheckType);
  if (contract && next.seedsPerItem > contract.maxSeedsPerItem) {
    next.seedsPerItem = contract.maxSeedsPerItem;
  }
  const hasTypeDefault = Object.prototype.hasOwnProperty.call(
    typeDefaults,
    nextCheckType
  );
  next.useTypeDefaultParameters = hasTypeDefault;
  next.parametersJson = formatJson(
    defaultParametersForType(nextCheckType, checkTypes, typeDefaults)
  );
  return next;
}

export function buildCheckEntryFromDraft(draft: CheckEditorDraft): CheckEntry {
  const checkType = draft.checkType.trim();
  const label = draft.label.trim();
  const workerGroupId = draft.workerGroupId.trim();
  const eventCode = draft.eventCode.trim();
  const unitPrice = Math.trunc(draft.unitPrice);
  const seedsPerItem = Math.trunc(draft.seedsPerItem);

  let refill: CheckEntry["execution"]["refill"];
  let workerSelector: CheckEntry["execution"]["workerSelector"];

  if (draft.poolMode === "custom") {
    const parsedRefill: unknown = JSON.parse(draft.customRefillJson);
    const parsedSelector: unknown = JSON.parse(draft.customSelectorJson);
    if (!Array.isArray(parsedRefill)) {
      throw new Error("自定义 refill 必须是 JSON 数组");
    }
    if (!isPlainRecord(parsedSelector)) {
      throw new Error("自定义 workerSelector 必须是 JSON 对象");
    }
    refill = parsedRefill as CheckEntry["execution"]["refill"];
    workerSelector = parsedSelector as CheckEntry["execution"]["workerSelector"];
  } else if (draft.poolMode === "target_pool") {
    const target: Record<string, string[]> = {};
    for (const [key, values] of Object.entries(draft.pinnedTargetDimensions).sort(
      ([a], [b]) => a.localeCompare(b)
    )) {
      const cleaned = [...new Set(values.map((v) => v.trim()).filter(Boolean))].sort();
      if (cleaned.length > 0) target[key] = cleaned;
    }
    refill = [
      {
        poolName: draft.selectedPoolName.trim(),
        target,
        count: Math.trunc(draft.refillCount)
      }
    ];
    workerSelector = {
      executorName: draft.selectedFunctionName.trim(),
      input: clonePlain(target)
    };
  } else if (draft.poolMode === "basic_pool" && draft.selectedPoolName === "country") {
    const countries = [
      ...new Set(draft.basicCountryFilter.map((v) => v.trim()).filter(Boolean))
    ].sort();
    const target = countries.length > 0 ? { "worker.country": countries } : {};
    refill = [
      {
        poolName: "country",
        target,
        count: Math.trunc(draft.refillCount)
      }
    ];
    workerSelector = {
      executorName: draft.selectedFunctionName.trim() || "worker.country",
      input: countries.length > 0 ? [...countries] : {}
    };
  } else {
    refill = [
      {
        poolName: draft.selectedPoolName.trim(),
        target: {},
        count: Math.trunc(draft.refillCount)
      }
    ];
    workerSelector = {
      executorName: draft.selectedFunctionName.trim(),
      input: {}
    };
  }

  const entry: CheckEntry = {
    label,
    unitPrice,
    workerGroupId,
    checkType,
    execution: {
      eventCode,
      seedsPerItem,
      refill,
      workerSelector
    }
  };

  if (!draft.useTypeDefaultParameters) {
    const parsedParams: unknown = JSON.parse(draft.parametersJson);
    if (!isPlainRecord(parsedParams)) {
      throw new Error("契约参数 parameters 必须是 JSON 对象");
    }
    entry.parameters = parsedParams;
  }

  return entry;
}

export function validateEditorDraft(
  draft: CheckEditorDraft,
  existingCheckIds: string[],
  checkTypes: CheckType[],
  typeDefaults: Record<string, Record<string, unknown>>
): string[] {
  const errors: string[] = [];
  const checkId = draft.checkId.trim();
  if (!checkId) errors.push("checkId 不能为空");
  else if (checkId.length > 128) errors.push("checkId 长度不能超过 128 字符");
  else if (draft.mode !== "edit" && existingCheckIds.includes(checkId)) {
    errors.push(`checkId "${checkId}" 已存在，请换一个唯一标识`);
  }

  const label = draft.label.trim();
  if (!label) errors.push("显示名称 label 不能为空");
  else if (label.length > 128) errors.push("显示名称长度不能超过 128 字符");

  if (!draft.checkType.trim()) errors.push("请选择契约类型 checkType");
  const contract = checkTypes.find((c) => c.id === draft.checkType.trim());
  const maxSeeds = contract?.maxSeedsPerItem ?? 100;

  if (
    !Number.isInteger(draft.unitPrice) ||
    draft.unitPrice < 1 ||
    draft.unitPrice > Number.MAX_SAFE_INTEGER
  ) {
    errors.push("单价 unitPrice 必须是正整数");
  }
  if (
    !Number.isInteger(draft.seedsPerItem) ||
    draft.seedsPerItem < 1 ||
    draft.seedsPerItem > maxSeeds
  ) {
    errors.push(`每项种子数 seedsPerItem 必须是 1～${maxSeeds} 的整数`);
  }
  if (!draft.workerGroupId.trim()) errors.push("目标 WorkerGroup 不能为空");
  if (!draft.eventCode.trim()) errors.push("事件代码 eventCode 不能为空");

  if (draft.poolMode !== "custom") {
    if (!draft.selectedPoolName.trim()) errors.push("调度 Pool 名称不能为空");
    if (!draft.selectedFunctionName.trim()) errors.push("Worker 查询函数名不能为空");
    if (
      !Number.isInteger(draft.refillCount) ||
      draft.refillCount < 1 ||
      draft.refillCount > 1000
    ) {
      errors.push("补给水位 count 必须是 1～1000 的整数");
    }
  } else {
    try {
      const parsedRefill: unknown = JSON.parse(draft.customRefillJson);
      if (!Array.isArray(parsedRefill)) {
        errors.push("自定义 refill 必须是 JSON 数组");
      } else if (parsedRefill.length > 100) {
        errors.push("自定义 refill 最多 100 条");
      }
    } catch (err) {
      errors.push(
        "自定义 refill JSON 语法错误：" +
          (err instanceof Error ? err.message : "无法解析")
      );
    }
    try {
      const parsedSelector: unknown = JSON.parse(draft.customSelectorJson);
      if (!isPlainRecord(parsedSelector)) {
        errors.push("自定义 workerSelector 必须是 JSON 对象");
      } else if (
        typeof parsedSelector.executorName !== "string" ||
        !parsedSelector.executorName.trim() ||
        !("input" in parsedSelector)
      ) {
        errors.push("自定义 workerSelector 必须包含非空 executorName 与 input 字段");
      } else if (JSON.stringify(parsedSelector).length > 4096) {
        errors.push("workerSelector 超出 Task metadata 4096 字符限制");
      }
    } catch (err) {
      errors.push(
        "自定义 workerSelector JSON 语法错误：" +
          (err instanceof Error ? err.message : "无法解析")
      );
    }
  }

  if (draft.useTypeDefaultParameters) {
    if (!Object.prototype.hasOwnProperty.call(typeDefaults, draft.checkType.trim())) {
      errors.push(
        `当前配置 common.typeDefaults 缺少 ${draft.checkType} 默认值，请取消勾选并填写独立参数`
      );
    }
  } else {
    try {
      const parsed: unknown = JSON.parse(draft.parametersJson);
      if (!isPlainRecord(parsed)) {
        errors.push("契约参数 parameters 必须是 JSON 对象");
      } else if (JSON.stringify(parsed).length > 4096) {
        errors.push("契约参数超出 4096 字符限制");
      }
    } catch (err) {
      errors.push(
        "契约参数 JSON 语法错误：" + (err instanceof Error ? err.message : "无法解析")
      );
    }
  }

  return errors;
}

export function upsertCheckInConfiguration(
  baseConfig: BatchCheckSettings,
  checkId: string,
  entry: CheckEntry
): BatchCheckSettings {
  const next = clonePlain(baseConfig);
  const trimmedId = checkId.trim();
  const orderedChecks: BatchCheckSettings["checks"] = {};
  const entries = { ...next.checks, [trimmedId]: clonePlain(entry) };
  for (const key of Object.keys(entries).sort()) {
    orderedChecks[key] = entries[key];
  }
  return {
    common: next.common,
    checks: orderedChecks
  };
}

export function removeCheckFromConfiguration(
  baseConfig: BatchCheckSettings,
  checkId: string
): BatchCheckSettings {
  const keys = Object.keys(baseConfig.checks);
  if (!Object.prototype.hasOwnProperty.call(baseConfig.checks, checkId)) {
    throw new Error(`检查项 "${checkId}" 不存在`);
  }
  if (keys.length <= 1) {
    throw new Error("至少保留一项检查能力，无法删除最后一项");
  }
  const next = clonePlain(baseConfig);
  delete next.checks[checkId];
  return next;
}
