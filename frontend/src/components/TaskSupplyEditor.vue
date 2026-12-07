<script setup lang="ts">
import { computed, ref } from "vue";
import { ElInputNumber, ElRadioGroup, ElRadioButton } from "element-plus";
import "element-plus/es/components/input-number/style/css";
import "element-plus/es/components/radio-group/style/css";
import "element-plus/es/components/radio-button/style/css";
import { readSupply, type SupplyRow } from "@/task-management/supply";

const props = withDefaults(
  defineProps<{
    pools: string[];
    disabled: boolean;
    singlePool?: boolean;
    allowEmpty?: boolean;
    hint?: string;
  }>(),
  { allowEmpty: true }
);
const mode = defineModel<"rows" | "json">("mode", { required: true });
const text = defineModel<string>("text", { required: true });
const rows = defineModel<SupplyRow[]>("rows", { required: true });
const error = ref("");

const distinctPools = computed(() => [
  ...new Set(rows.value.map((row) => row.poolName.trim()).filter(Boolean))
]);
const mixedRows = computed(() => !!props.singlePool && distinctPools.value.length > 1);
const boundPool = computed(() =>
  distinctPools.value.length === 1 ? distinctPools.value[0]! : ""
);

function selectSinglePool(pool: string) {
  if (props.disabled) return;
  error.value = "";
  if (!pool) {
    rows.value = [];
    return;
  }
  if (!rows.value.length) {
    rows.value = [{ poolName: pool, targetText: "{}", count: 100 }];
    return;
  }
  rows.value = rows.value.map((row) => ({ ...row, poolName: pool }));
}

function addRow() {
  if (props.disabled || rows.value.length >= 100) return;
  const defaultPool = props.singlePool
    ? boundPool.value || props.pools[0] || ""
    : props.pools.length === 1
      ? props.pools[0]!
      : "";
  rows.value.push({ poolName: defaultPool, targetText: "{}", count: 100 });
}

function targetError(targetText: string): string {
  const trimmed = targetText.trim();
  if (!trimmed) return "请填写 JSON 对象，例如 {}";
  try {
    const parsed: unknown = JSON.parse(trimmed);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
      return "target 须为 JSON 对象（例如 {}）";
    }
    return "";
  } catch {
    return "target 不是有效 JSON";
  }
}

const jsonModeError = computed(() => {
  if (mode.value !== "json") return "";
  try {
    readSupply(
      { refillMode: "json", refillText: text.value, supplyRows: rows.value },
      props.pools
    );
    return "";
  } catch (cause) {
    return cause instanceof Error ? cause.message : "供给 JSON 无效";
  }
});

function change(value: string | number | boolean | undefined) {
  if (props.disabled) return;
  try {
    const supply = readSupply(
      { refillMode: mode.value, refillText: text.value, supplyRows: rows.value },
      props.pools
    );
    if (value === "json") text.value = JSON.stringify(supply, null, 2);
    else
      rows.value = supply.map((row) => ({
        poolName: row.poolName,
        targetText: JSON.stringify(row.target),
        count: row.count
      }));
    mode.value = value === "json" ? "json" : "rows";
    error.value = "";
  } catch {
    error.value = "请先修正供给配置，再切换编辑方式。";
  }
}
</script>
<template>
  <div class="task-supply-editor">
    <div class="task-supply-editor__bar">
      <el-radio-group
        :model-value="mode"
        :disabled="disabled"
        size="small"
        aria-label="供给编辑方式"
        @change="change"
      >
        <el-radio-button value="rows">供给行</el-radio-button
        ><el-radio-button value="json">完整 JSON</el-radio-button>
      </el-radio-group>
      <span v-if="mode === 'rows'" class="raw-muted">
        {{
          rows.length
            ? `已配置 ${rows.length} 条供给${boundPool && singlePool ? ` · Pool: ${boundPool}` : ""}`
            : "当前为空供给 []"
        }}
      </span>
    </div>

    <template v-if="mode === 'rows'">
      <div v-if="singlePool && !mixedRows" class="task-supply-single">
        <div class="task-supply-single__picker">
          <label class="task-supply-single__label" for="rpc-single-pool-select">
            绑定资源池（Pool）
          </label>
          <el-select
            id="rpc-single-pool-select"
            :model-value="boundPool"
            filterable
            :disabled="disabled"
            aria-label="RPC 绑定 Pool"
            placeholder="选择单一 Pool 或保持空供给"
            @update:model-value="selectSinglePool"
          >
            <el-option
              v-if="allowEmpty || !boundPool"
              value=""
              :disabled="!allowEmpty"
              :label="
                allowEmpty
                  ? '不绑定 Pool（空供给 []，仅定向调度）'
                  : '不绑定 Pool（当前 Project 未授权无 Pool 定向调度）'
              "
            />
            <el-option v-for="pool in pools" :key="pool" :value="pool" :label="pool" />
          </el-select>
        </div>
        <p v-if="!pools.length && allowEmpty" class="raw-muted">
          当前 Group 在此 Project 下仅授权无 Pool 定向调度，通道使用空供给 []（如
          <code>workerId</code>）。
        </p>
        <p v-else-if="!allowEmpty && !boundPool" class="raw-muted">
          当前 Project 在该 Group 上未授权无 Pool 定向调度，请选择已授权的 Pool。
        </p>
      </div>

      <template v-if="rows.length">
        <div
          class="task-supply-header"
          :class="{ 'task-supply-header--single': singlePool && !mixedRows }"
        >
          <span v-if="!singlePool || mixedRows">Pool</span>
          <span>过滤条件 target (JSON)</span>
          <span>补给水位 count</span>
          <span />
        </div>
        <div v-for="(row, index) in rows" :key="index" class="task-supply-item">
          <div
            class="task-supply-row"
            :class="{ 'task-supply-row--single': singlePool && !mixedRows }"
          >
            <el-select
              v-if="!singlePool || mixedRows"
              v-model="row.poolName"
              filterable
              placeholder="选择 Pool"
              :disabled="disabled"
              :aria-label="'供给 Pool ' + (index + 1)"
            >
              <el-option
                v-for="pool in pools"
                :key="pool"
                :value="pool"
                :label="pool"
              />
            </el-select>
            <el-input
              v-model="row.targetText"
              :disabled="disabled"
              placeholder='{} 或 {"country":["CN"]}'
              :aria-label="'供给 target ' + (index + 1)"
            />
            <el-input-number
              v-model="row.count"
              :min="1"
              :disabled="disabled"
              :aria-label="'供给目标 ' + (index + 1)"
            />
            <el-button :disabled="disabled" @click="rows.splice(index, 1)"
              >移除</el-button
            >
          </div>
          <p
            v-if="targetError(row.targetText)"
            class="task-supply-item__error"
            role="alert"
          >
            第 {{ index + 1 }} 行：{{ targetError(row.targetText) }}
          </p>
        </div>
      </template>

      <div v-else-if="!singlePool" class="task-supply-empty raw-muted">
        当前为空供给 <code>[]</code>（按 <code>workerId</code> 定向查询无需配置
        Pool；如需按 Pool 调度请添加供给行）。
      </div>

      <div
        v-if="!singlePool || boundPool || mixedRows"
        class="task-supply-editor__foot"
      >
        <el-button
          size="small"
          :disabled="disabled || !pools.length || rows.length >= 100"
          @click="addRow"
        >
          {{ singlePool && boundPool ? `添加 ${boundPool} 供给条件` : "添加供给" }}
        </el-button>
      </div>
    </template>

    <template v-else>
      <el-input
        v-model="text"
        type="textarea"
        :rows="6"
        :disabled="disabled"
        aria-label="Task 供给声明"
        placeholder='[{"poolName":"any","target":{},"count":100}]'
      />
      <p v-if="jsonModeError" class="task-supply-item__error" role="alert">
        {{ jsonModeError }}
      </p>
    </template>

    <p class="raw-muted">
      {{
        hint ||
        "供给目标是共享补给水位，不是并发数或独占额度。{} 仅为全量初值，[] 表示空供给。"
      }}
    </p>
    <p v-if="error" class="task-supply-item__error" role="alert">{{ error }}</p>
  </div>
</template>
<style scoped>
.task-supply-editor {
  display: grid;
  gap: 10px;
}
.task-supply-editor__bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 12px;
}
.task-supply-editor__foot {
  display: flex;
  align-items: center;
  gap: 8px;
}
.task-supply-editor > p {
  margin: 0;
}
.task-supply-single {
  display: grid;
  gap: 6px;
}
.task-supply-single__picker {
  display: grid;
  gap: 6px;
}
.task-supply-single__label {
  font-size: 12px;
  font-weight: 600;
  color: var(--rv-text-secondary, var(--el-text-color-regular));
}
.task-supply-single :deep(.el-select) {
  width: 100%;
}
.task-supply-header,
.task-supply-row {
  display: grid;
  grid-template-columns: minmax(150px, 1fr) minmax(180px, 2fr) 144px auto;
  gap: 10px;
  align-items: center;
}
.task-supply-header--single,
.task-supply-row--single {
  grid-template-columns: minmax(200px, 1fr) 144px auto;
}
.task-supply-header {
  font-size: 11px;
  font-weight: 600;
  color: var(--rv-text-muted, var(--el-text-color-secondary));
  padding: 0 2px;
}
.task-supply-item {
  display: grid;
  gap: 4px;
}
.task-supply-item__error {
  margin: 0;
  font-size: 12px;
  color: var(--el-color-danger);
}
.task-supply-empty {
  padding: 10px 12px;
  border: 1px dashed var(--rv-border-strong, var(--el-border-color));
  border-radius: 8px;
  background: var(--rv-bg, var(--el-fill-color-lighter));
}
.task-supply-editor :deep(textarea),
.task-supply-row :deep(input) {
  font-family: var(--el-font-family-monospace, ui-monospace, Consolas, monospace);
}
@media (max-width: 720px) {
  .task-supply-header {
    display: none;
  }
  .task-supply-row,
  .task-supply-row--single {
    grid-template-columns: 1fr;
  }
}
</style>
