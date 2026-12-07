<script setup lang="ts">
import { computed, ref, watch } from "vue";
import {
  ElAlert,
  ElButton,
  ElDrawer,
  ElInput,
  ElOption,
  ElSelect,
  ElSwitch,
  ElTag
} from "element-plus";
import "element-plus/es/components/alert/style/css";
import "element-plus/es/components/button/style/css";
import "element-plus/es/components/drawer/style/css";
import "element-plus/es/components/input/style/css";
import "element-plus/es/components/option/style/css";
import "element-plus/es/components/select/style/css";
import "element-plus/es/components/switch/style/css";
import "element-plus/es/components/tag/style/css";
import { Delete, Plus } from "@element-plus/icons-vue";
import {
  PROJECT_ID_PATTERN,
  type GroupTargetedCapabilities,
  type PoolBindingInput,
  type PoolOption,
  type ProjectTopology,
  type TargetedBindingInput
} from "@/runtime-viewer/worker-group-bindings";

interface PoolRow {
  key: number;
  poolName: string;
  allPoolGroups: boolean;
  workerGroupIds: string[];
}

interface TargetedRow {
  key: number;
  workerGroupIds: string[];
  restrictFunctions: boolean;
  functions: string[];
}

const props = defineProps<{
  modelValue: boolean;
  mode: "create" | "edit";
  project?: ProjectTopology;
  existingProjectIds: string[];
  availablePools: PoolOption[];
  groupTargetedCapabilities: GroupTargetedCapabilities[];
  knownGroupIds: string[];
  saving: boolean;
  serverError: string;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  submit: [
    payload: {
      projectId: string;
      poolBindings: PoolBindingInput[];
      targetedBindings: TargetedBindingInput[];
    }
  ];
}>();

let rowSeq = 1;
const projectId = ref("");
const poolRows = ref<PoolRow[]>([]);
const targetedRows = ref<TargetedRow[]>([]);
const localError = ref("");

const poolGroupsMap = computed(() => {
  const map = new Map<string, string[]>();
  for (const option of props.availablePools) {
    map.set(option.poolName, option.workerGroupIds);
  }
  return map;
});

const targetedFnMap = computed(() => {
  const map = new Map<string, string[]>();
  for (const entry of props.groupTargetedCapabilities) {
    map.set(entry.workerGroupId, entry.functions);
  }
  return map;
});

const allSelectableGroupIds = computed(() => {
  const set = new Set<string>(props.knownGroupIds);
  for (const option of props.availablePools) {
    for (const g of option.workerGroupIds) set.add(g);
  }
  for (const entry of props.groupTargetedCapabilities) {
    set.add(entry.workerGroupId);
  }
  return [...set].sort();
});

function resetFromProps() {
  localError.value = "";
  if (props.mode === "edit" && props.project) {
    projectId.value = props.project.projectId;
    poolRows.value = props.project.poolBindings.map((b) => ({
      key: rowSeq++,
      poolName: b.poolName,
      allPoolGroups: b.allPoolGroups,
      workerGroupIds: b.allPoolGroups ? [] : [...b.workerGroupIds]
    }));
    targetedRows.value = props.project.targetedBindings.map((b) => ({
      key: rowSeq++,
      workerGroupIds: [...b.workerGroupIds],
      restrictFunctions: b.functions.length > 0,
      functions: [...b.functions]
    }));
  } else {
    projectId.value = "";
    const defaultPool = props.availablePools[0];
    poolRows.value = defaultPool
      ? [
          {
            key: rowSeq++,
            poolName: defaultPool.poolName,
            allPoolGroups: true,
            workerGroupIds: []
          }
        ]
      : [];
    targetedRows.value = [];
  }
}

watch(
  () => [props.modelValue, props.mode, props.project?.projectId],
  ([open]) => {
    if (open) resetFromProps();
  },
  { immediate: true }
);

const selectedPoolNames = computed(
  () => new Set(poolRows.value.map((row) => row.poolName).filter(Boolean))
);

const canAddPoolRow = computed(() =>
  props.availablePools.some((option) => !selectedPoolNames.value.has(option.poolName))
);

function availablePoolsForRow(currentPool: string): PoolOption[] {
  return props.availablePools.filter(
    (option) =>
      option.poolName === currentPool || !selectedPoolNames.value.has(option.poolName)
  );
}

function groupsForPool(poolName: string): string[] {
  return poolGroupsMap.value.get(poolName) ?? [];
}

function addPoolRow() {
  const next = props.availablePools.find(
    (option) => !selectedPoolNames.value.has(option.poolName)
  );
  if (!next) return;
  poolRows.value.push({
    key: rowSeq++,
    poolName: next.poolName,
    allPoolGroups: true,
    workerGroupIds: []
  });
}

function removePoolRow(key: number) {
  poolRows.value = poolRows.value.filter((row) => row.key !== key);
}

function onPoolChange(row: PoolRow) {
  const eligible = groupsForPool(row.poolName);
  row.workerGroupIds = row.workerGroupIds.filter((g) => eligible.includes(g));
}

function onAllPoolGroupsChange(row: PoolRow) {
  if (row.allPoolGroups) {
    row.workerGroupIds = [];
  } else if (row.workerGroupIds.length === 0) {
    row.workerGroupIds = [...groupsForPool(row.poolName)];
  }
}

function usedTargetedGroupsOutside(rowKey: number): Set<string> {
  const used = new Set<string>();
  for (const row of targetedRows.value) {
    if (row.key === rowKey) continue;
    for (const g of row.workerGroupIds) used.add(g);
  }
  return used;
}

function selectableTargetedGroupsForRow(row: TargetedRow): string[] {
  const usedElsewhere = usedTargetedGroupsOutside(row.key);
  const base = new Set<string>([...allSelectableGroupIds.value, ...row.workerGroupIds]);
  return [...base]
    .filter((g) => row.workerGroupIds.includes(g) || !usedElsewhere.has(g))
    .sort();
}

function selectableTargetedFunctionsForRow(row: TargetedRow): string[] {
  if (row.workerGroupIds.length === 0) return ["workerId"];
  let intersection: Set<string> | undefined;
  for (const groupId of row.workerGroupIds) {
    const known = targetedFnMap.value.get(groupId) ?? ["workerId"];
    const current = new Set(known);
    if (!intersection) {
      intersection = current;
    } else {
      intersection = new Set([...intersection].filter((fn) => current.has(fn)));
    }
  }
  const merged = new Set([...(intersection ?? ["workerId"]), ...row.functions]);
  return [...merged].sort();
}

function addTargetedRow() {
  targetedRows.value.push({
    key: rowSeq++,
    workerGroupIds: [],
    restrictFunctions: false,
    functions: []
  });
}

function removeTargetedRow(key: number) {
  targetedRows.value = targetedRows.value.filter((row) => row.key !== key);
}

function validate(): string | null {
  const id = projectId.value.trim();
  if (props.mode === "create") {
    if (!id) return "请输入 Project ID。";
    if (id !== projectId.value) return "Project ID 前后不可包含空白字符。";
    if (id === "default") return "Project ID 不可使用已废弃的保留名称 default。";
    if (!PROJECT_ID_PATTERN.test(id)) {
      return "Project ID 仅支持小写字母、数字、连字符(-)和下划线(_)，且须以小写字母或数字开头（1～64 字符）。";
    }
    if (props.existingProjectIds.includes(id)) {
      return `Project ID "${id}" 已存在，请更换其他标识。`;
    }
  }
  if (poolRows.value.length === 0 && targetedRows.value.length === 0) {
    return "请至少配置 1 条 Pool 策略绑定或 1 条无 Pool 定向调度规则。";
  }
  const seenPools = new Set<string>();
  for (const row of poolRows.value) {
    if (!row.poolName) return "每条 Pool 绑定都必须选择一个 Pool。";
    if (seenPools.has(row.poolName)) return `Pool "${row.poolName}" 重复绑定。`;
    seenPools.add(row.poolName);
    const eligible = groupsForPool(row.poolName);
    if (row.allPoolGroups && eligible.length === 0) {
      return `Pool "${row.poolName}" 当前未关联任何启用中的 WorkerGroup。`;
    }
    if (!row.allPoolGroups && row.workerGroupIds.length === 0) {
      return `Pool "${row.poolName}" 选择了「限定指定 Group」，请至少勾选 1 个 WorkerGroup。`;
    }
  }
  const seenTargetedGroups = new Set<string>();
  for (const row of targetedRows.value) {
    if (row.workerGroupIds.length === 0) {
      return "每条无 Pool 定向调度规则至少需要选择 1 个 WorkerGroup。";
    }
    for (const g of row.workerGroupIds) {
      const trimmed = g.trim();
      if (!trimmed) return "无 Pool 定向调度规则中存在空白 WorkerGroup。";
      if (seenTargetedGroups.has(trimmed)) {
        return `WorkerGroup "${trimmed}" 在多条无 Pool 定向调度规则中重复出现，请合并为同一条规则。`;
      }
      seenTargetedGroups.add(trimmed);
    }
    if (row.restrictFunctions && row.functions.length === 0) {
      return "已开启「仅限指定函数」，请至少选择 1 个定向函数（或关闭开关表示允许全部非 Pool 函数）。";
    }
  }
  return null;
}

const validationMessage = computed(() => validate());

function handleSubmit() {
  const err = validate();
  if (err) {
    localError.value = err;
    return;
  }
  localError.value = "";
  emit("submit", {
    projectId: projectId.value,
    poolBindings: poolRows.value.map((row) => ({
      poolName: row.poolName,
      allPoolGroups: row.allPoolGroups,
      workerGroupIds: row.allPoolGroups ? [] : [...row.workerGroupIds]
    })),
    targetedBindings: targetedRows.value.map((row) => ({
      workerGroupIds: row.workerGroupIds.map((g) => g.trim()),
      functions: row.restrictFunctions ? [...row.functions] : []
    }))
  });
}

function handleClose() {
  if (!props.saving) emit("update:modelValue", false);
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    :title="mode === 'create' ? '新增 Project' : `编辑 Project · ${projectId}`"
    size="640px"
    :close-on-click-modal="!saving"
    :before-close="handleClose"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div class="pe-body" data-testid="project-editor-drawer">
      <el-alert
        v-if="mode === 'edit'"
        type="info"
        :closable="false"
        show-icon
        title="修改保存后立即作用于后续任务创建、调用准入与用户授权；不会关闭或改写已运行中的 Task 或 RPC 通道。"
      />

      <div class="pe-section">
        <label class="pe-label" for="project-editor-id">Project ID</label>
        <el-input
          v-if="mode === 'create'"
          id="project-editor-id"
          v-model="projectId"
          data-testid="project-id-input"
          placeholder="例如：ops-explorer、staging-rpc（小写字母、数字、-、_）"
          :disabled="saving"
          maxlength="64"
        />
        <div v-else class="pe-readonly-id">
          <code>{{ projectId }}</code>
          <span class="pe-hint">Project 创建后标识不可更改，且不提供删除。</span>
        </div>
      </div>

      <div class="pe-section">
        <div class="pe-section__head">
          <div>
            <span class="pe-label">Pool 策略绑定（Pool → 承载 WorkerGroup）</span>
            <p class="pe-hint">
              先选择启动 Matching 已启用的 Pool，再选择允许该 Pool 全池 Group 或限定部分
              Group。
            </p>
          </div>
          <el-button
            size="small"
            :icon="Plus"
            :disabled="!canAddPoolRow || saving"
            data-testid="add-pool-binding-btn"
            @click="addPoolRow"
          >
            添加 Pool 绑定
          </el-button>
        </div>

        <div v-if="poolRows.length > 0" class="pe-rows">
          <div
            v-for="row in poolRows"
            :key="row.key"
            class="pe-row"
            data-testid="pool-binding-row"
          >
            <div class="pe-row__top">
              <el-select
                v-model="row.poolName"
                placeholder="选择 Pool"
                class="pe-pool-select"
                :disabled="saving"
                @change="onPoolChange(row)"
              >
                <el-option
                  v-for="option in availablePoolsForRow(row.poolName)"
                  :key="option.poolName"
                  :label="`${option.poolName} (${option.workerGroupIds.length} 个 Group)`"
                  :value="option.poolName"
                />
              </el-select>
              <div class="pe-switch-wrap">
                <el-switch
                  v-model="row.allPoolGroups"
                  :disabled="saving"
                  active-text="全池 Group"
                  inactive-text="限定 Group"
                  @change="onAllPoolGroupsChange(row)"
                />
              </div>
              <el-button
                size="small"
                text
                type="danger"
                :icon="Delete"
                :disabled="saving"
                aria-label="移除该 Pool 绑定"
                @click="removePoolRow(row.key)"
              />
            </div>

            <div v-if="row.allPoolGroups" class="pe-preview-groups">
              <span class="pe-hint">当前解析的承载 Group：</span>
              <el-tag
                v-for="g in groupsForPool(row.poolName)"
                :key="g"
                size="small"
                effect="light"
                type="success"
              >
                {{ g }}
              </el-tag>
            </div>
            <div v-else class="pe-row__field">
              <el-select
                v-model="row.workerGroupIds"
                multiple
                filterable
                placeholder="选择该 Pool 下的 WorkerGroup"
                class="pe-full-width"
                :disabled="saving"
              >
                <el-option
                  v-for="g in groupsForPool(row.poolName)"
                  :key="g"
                  :label="g"
                  :value="g"
                />
              </el-select>
            </div>
          </div>
        </div>
        <p v-else class="pe-empty">
          {{
            availablePools.length === 0
              ? "当前进程未在 Matching 中启用任何 Pool；可仅配置下方无 Pool 定向调度。"
              : "暂未添加 Pool 策略绑定（可仅配置无 Pool 定向调度）。"
          }}
        </p>
      </div>

      <div class="pe-section">
        <div class="pe-section__head">
          <div>
            <span class="pe-label">无 Pool 定向调度（Targeted）</span>
            <p class="pe-hint">
              授权按 <code>workerId</code> / <code>worker.phone</code> 等非 Pool 索引走
              Kernel 调度与租约（不需 Pool 补给，区别于免调度 Direct Debug）。
            </p>
          </div>
          <el-button
            size="small"
            :icon="Plus"
            :disabled="saving"
            data-testid="add-targeted-binding-btn"
            @click="addTargetedRow"
          >
            添加定向规则
          </el-button>
        </div>

        <div v-if="targetedRows.length > 0" class="pe-rows">
          <div
            v-for="row in targetedRows"
            :key="row.key"
            class="pe-row"
            data-testid="targeted-binding-row"
          >
            <div class="pe-row__top">
              <el-select
                v-model="row.workerGroupIds"
                multiple
                filterable
                allow-create
                default-first-option
                placeholder="选择或输入 WorkerGroup ID"
                class="pe-full-width"
                :disabled="saving"
              >
                <el-option
                  v-for="g in selectableTargetedGroupsForRow(row)"
                  :key="g"
                  :label="g"
                  :value="g"
                />
              </el-select>
              <el-button
                size="small"
                text
                type="danger"
                :icon="Delete"
                :disabled="saving"
                aria-label="移除该定向规则"
                @click="removeTargetedRow(row.key)"
              />
            </div>

            <div class="pe-row__fn">
              <el-switch
                v-model="row.restrictFunctions"
                :disabled="saving"
                active-text="仅限指定函数"
                inactive-text="全部非 Pool 定向函数"
              />
              <el-select
                v-if="row.restrictFunctions"
                v-model="row.functions"
                multiple
                filterable
                placeholder="选择允许的定向函数（如 workerId）"
                class="pe-full-width"
                :disabled="saving"
              >
                <el-option
                  v-for="fn in selectableTargetedFunctionsForRow(row)"
                  :key="fn"
                  :label="fn"
                  :value="fn"
                />
              </el-select>
            </div>
          </div>
        </div>
        <p v-else class="pe-empty">
          未开启无 Pool 定向调度（仅允许已绑定的 Pool 策略）。
        </p>
      </div>

      <el-alert
        v-if="serverError || localError"
        type="error"
        :closable="false"
        show-icon
        :title="serverError || localError"
        role="alert"
      />
    </div>

    <template #footer>
      <div class="pe-footer">
        <span
          v-if="validationMessage && !localError && !serverError"
          class="pe-footer__hint"
        >
          {{ validationMessage }}
        </span>
        <div class="pe-footer__actions">
          <el-button :disabled="saving" @click="handleClose">取消</el-button>
          <el-button
            type="primary"
            :loading="saving"
            :disabled="Boolean(validationMessage)"
            data-testid="project-editor-submit"
            @click="handleSubmit"
          >
            {{ mode === "create" ? "创建 Project" : "保存绑定修改" }}
          </el-button>
        </div>
      </div>
    </template>
  </el-drawer>
</template>

<style scoped>
.pe-body {
  display: grid;
  gap: 18px;
}
.pe-section {
  display: grid;
  gap: 8px;
}
.pe-section__head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
}
.pe-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.pe-hint {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.pe-readonly-id {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.pe-readonly-id code {
  padding: 4px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  font-weight: 700;
}
.pe-rows {
  display: grid;
  gap: 10px;
}
.pe-row {
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--el-fill-color-blank);
  display: grid;
  gap: 10px;
}
.pe-row__top {
  display: flex;
  align-items: center;
  gap: 10px;
}
.pe-pool-select {
  flex: 1 1 200px;
}
.pe-switch-wrap {
  flex: 0 0 auto;
}
.pe-preview-groups {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}
.pe-row__field,
.pe-row__fn {
  display: grid;
  gap: 8px;
}
.pe-full-width {
  width: 100%;
}
.pe-empty {
  margin: 0;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px dashed var(--el-border-color);
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.pe-footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
}
.pe-footer__hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  text-align: left;
}
.pe-footer__actions {
  display: flex;
  gap: 8px;
  margin-left: auto;
}
</style>
