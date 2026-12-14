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
  DYNAMIC_POOL_TYPES,
  FUNCTION_NAME_PATTERN,
  POOL_NAME_PATTERN,
  type CreatePoolPayload,
  type DynamicPoolType
} from "@/runtime-viewer/pool-directory";

interface DimensionRow {
  key: number;
  name: string;
  source: "worker" | "platform";
  propertyKey: string;
  required: boolean;
  multiValue?: boolean;
}

const POOL_TYPE_META: Record<
  DynamicPoolType,
  { label: string; summary: string; tag: "info" | "warning" | "success" | "primary" }
> = {
  ANY: {
    label: "ANY · 通用兜底池",
    summary: "无业务资格过滤，所有到期 HOT Worker 均可按轮转入池。",
    tag: "info"
  },
  WINDOW: {
    label: "WINDOW · 固定窗口限额",
    summary: "只读 PlatformProperties 时间戳与计数字段，限制单 Worker 窗口内执行次数。",
    tag: "warning"
  },
  QUALITY: {
    label: "QUALITY · 外部质量阈值",
    summary:
      "只读 PlatformProperties 外部数值评分，仅调度满足 [minScore, maxScore] 的 Worker。",
    tag: "success"
  },
  TARGET: {
    label: "TARGET · 多维组合池",
    summary:
      "支持多维属性分桶（Worker / Platform），并可正交组合质量阈值、窗口限额与冷却属性。",
    tag: "primary"
  }
};

const WINDOW_PRESETS = [
  { label: "1m", ms: 60_000 },
  { label: "5m", ms: 300_000 },
  { label: "1h", ms: 3_600_000 },
  { label: "24h", ms: 86_400_000 }
];

const props = defineProps<{
  modelValue: boolean;
  supportedTypes: string[];
  existingPoolNames: string[];
  existingFunctionNames: string[];
  knownGroupIds: string[];
  saving: boolean;
  serverError: string;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  submit: [payload: CreatePoolPayload];
}>();

let dimSeq = 1;

const poolName = ref("");
const poolType = ref<DynamicPoolType>("QUALITY");
const functionName = ref("");
const workerGroupIds = ref<string[]>([]);

// WINDOW fields (also reused when TARGET enables fixedWindow)
const windowTimestampProperty = ref("");
const windowCountProperty = ref("");
const windowMillisText = ref("60000");
const windowMaxCountText = ref("10");

// QUALITY fields (also reused when TARGET enables quality)
const qualityScoreProperty = ref("qualityScore");
const qualityMinScoreText = ref("80");
const qualityMaxScoreText = ref("");

// TARGET fields
const dimensions = ref<DimensionRow[]>([]);
const targetEnableQuality = ref(false);
const targetEnableWindow = ref(false);
const targetCooldownProperty = ref("");

const showJsonPreview = ref(false);
const localError = ref("");

const availableTypes = computed<DynamicPoolType[]>(() => {
  const allowed = new Set(props.supportedTypes.map((t) => t.toUpperCase()));
  const filtered = DYNAMIC_POOL_TYPES.filter(
    (t) => allowed.size === 0 || allowed.has(t)
  );
  return filtered.length > 0 ? filtered : [...DYNAMIC_POOL_TYPES];
});

const defaultFunctionName = computed(() =>
  poolName.value.trim() ? `pool.${poolName.value.trim()}` : "pool.<poolName>"
);

const effectiveFunctionName = computed(
  () =>
    functionName.value.trim() ||
    (poolName.value.trim() ? `pool.${poolName.value.trim()}` : "")
);

const selectableGroupIds = computed(() =>
  [...new Set([...props.knownGroupIds, ...workerGroupIds.value].filter(Boolean))].sort()
);

function resetForm(): void {
  poolName.value = "";
  poolType.value = availableTypes.value.includes("QUALITY")
    ? "QUALITY"
    : availableTypes.value[0];
  functionName.value = "";
  workerGroupIds.value =
    props.knownGroupIds.length === 1 ? [props.knownGroupIds[0]] : [];

  windowTimestampProperty.value = "";
  windowCountProperty.value = "";
  windowMillisText.value = "60000";
  windowMaxCountText.value = "10";

  qualityScoreProperty.value = "qualityScore";
  qualityMinScoreText.value = "80";
  qualityMaxScoreText.value = "";

  dimensions.value = [
    {
      key: dimSeq++,
      name: "country",
      source: "worker",
      propertyKey: "country",
      required: true
    }
  ];
  targetEnableQuality.value = false;
  targetEnableWindow.value = false;
  targetCooldownProperty.value = "";
  showJsonPreview.value = false;
  localError.value = "";
}

watch(
  () => props.modelValue,
  (open) => {
    if (open) resetForm();
  },
  { immediate: true }
);

function addDimension(): void {
  if (dimensions.value.length >= 6) return;
  dimensions.value.push({
    key: dimSeq++,
    name: "",
    source: "worker",
    propertyKey: "",
    required: true
  });
}

function removeDimension(key: number): void {
  dimensions.value = dimensions.value.filter((d) => d.key !== key);
}

function parseFiniteNumber(raw: string): number | null {
  const trimmed = raw.trim();
  if (!trimmed) return null;
  const num = Number(trimmed);
  return Number.isFinite(num) ? num : null;
}

function parsePositiveInt(raw: string): number | null {
  const trimmed = raw.trim();
  if (!/^[1-9]\d*$/.test(trimmed)) return null;
  const num = Number(trimmed);
  return Number.isSafeInteger(num) && num > 0 ? num : null;
}

function buildQualitySpec(): { spec?: Record<string, unknown>; error?: string } {
  const scoreProperty = qualityScoreProperty.value.trim();
  if (!scoreProperty)
    return { error: "请填写质量评分属性名（PlatformProperties key）。" };
  const minScore = parseFiniteNumber(qualityMinScoreText.value);
  if (minScore === null) return { error: "最低分数（minScore）必须为有限数字。" };
  const maxRaw = qualityMaxScoreText.value.trim();
  let maxScore: number | undefined;
  if (maxRaw) {
    const parsedMax = parseFiniteNumber(maxRaw);
    if (parsedMax === null) return { error: "最高分数（maxScore）必须为有限数字。" };
    if (parsedMax < minScore) {
      return { error: "最高分数（maxScore）不能小于最低分数（minScore）。" };
    }
    maxScore = parsedMax;
  }
  return {
    spec: {
      scoreProperty,
      minScore,
      ...(maxScore !== undefined ? { maxScore } : {})
    }
  };
}

function buildWindowSpec(): { spec?: Record<string, unknown>; error?: string } {
  const timestampProperty = windowTimestampProperty.value.trim();
  const countProperty = windowCountProperty.value.trim();
  if (!timestampProperty || !countProperty) {
    return { error: "请填写窗口时间戳属性与计数字段（PlatformProperties key）。" };
  }
  if (timestampProperty === countProperty) {
    return { error: "时间戳属性与计数字段不能相同。" };
  }
  const windowMillis = parsePositiveInt(windowMillisText.value);
  if (windowMillis === null) {
    return { error: "时间窗口（windowMillis）必须为正整数毫秒值。" };
  }
  const maxCount = parsePositiveInt(windowMaxCountText.value);
  if (maxCount === null) {
    return { error: "窗口次数上限（maxCount）必须为正整数。" };
  }
  return {
    spec: {
      timestampProperty,
      countProperty,
      windowMillis,
      maxCount
    }
  };
}

function buildPayload(): { payload?: CreatePoolPayload; error?: string } {
  const name = poolName.value.trim();
  if (!POOL_NAME_PATTERN.test(name)) {
    return {
      error: "Pool 名称须以小写字母或数字开头，仅含小写字母、数字、-、_，长度 1~64。"
    };
  }
  if (props.existingPoolNames.includes(name)) {
    return { error: `Pool 名称已存在：${name}` };
  }
  const fn = functionName.value.trim();
  const resolvedFn = fn || `pool.${name}`;
  if (!FUNCTION_NAME_PATTERN.test(resolvedFn)) {
    return {
      error:
        "查询函数名须以小写字母或数字开头，仅含小写字母、数字、.、-、_，长度 1~96。"
    };
  }
  if (props.existingFunctionNames.includes(resolvedFn)) {
    return { error: `查询函数名已被占用：${resolvedFn}` };
  }
  const groups = [
    ...new Set(workerGroupIds.value.map((g) => g.trim()).filter(Boolean))
  ];
  if (groups.length === 0) {
    return { error: "请至少绑定 1 个已注册的 WorkerGroup。" };
  }

  let spec: Record<string, unknown> = {};
  if (poolType.value === "WINDOW") {
    const built = buildWindowSpec();
    if (built.error) return { error: built.error };
    spec = built.spec!;
  } else if (poolType.value === "QUALITY") {
    const built = buildQualitySpec();
    if (built.error) return { error: built.error };
    spec = built.spec!;
  } else if (poolType.value === "TARGET") {
    const cleanedDims: Array<{
      name: string;
      source: "worker" | "platform";
      propertyKey: string;
      required: boolean;
      multiValue?: boolean;
    }> = [];
    const seenDimNames = new Set<string>();
    for (let i = 0; i < dimensions.value.length; i++) {
      const row = dimensions.value[i];
      const dName = row.name.trim();
      const dKey = row.propertyKey.trim();
      if (!dName || !dKey) {
        return { error: `第 ${i + 1} 个维度的名称与属性 Key 均不能为空。` };
      }
      if (seenDimNames.has(dName)) {
        return { error: `维度名称重复：${dName}` };
      }
      seenDimNames.add(dName);
      cleanedDims.push({
        name: dName,
        source: row.source,
        propertyKey: dKey,
        required: row.required,
        ...(row.multiValue ? { multiValue: true } : {})
      });
    }
    if (cleanedDims.length > 0) {
      spec.dimensions = cleanedDims;
    }
    let winProps: Set<string> = new Set();
    if (targetEnableWindow.value) {
      const built = buildWindowSpec();
      if (built.error) return { error: built.error };
      spec.fixedWindow = built.spec!;
      winProps = new Set([
        String(built.spec!.timestampProperty),
        String(built.spec!.countProperty)
      ]);
    }
    const cooldown = targetCooldownProperty.value.trim();
    if (cooldown) {
      if (winProps.has(cooldown)) {
        return { error: "冷却属性不能与固定窗口属性重名。" };
      }
      spec.cooldownUntilProperty = cooldown;
    }
    if (targetEnableQuality.value) {
      const built = buildQualitySpec();
      if (built.error) return { error: built.error };
      const scoreProp = String(built.spec!.scoreProperty);
      if (winProps.has(scoreProp) || (cooldown && cooldown === scoreProp)) {
        return { error: "质量评分属性不能与窗口属性或冷却属性重名。" };
      }
      spec.quality = built.spec!;
    }
    if (
      cleanedDims.length === 0 &&
      !targetEnableWindow.value &&
      !targetEnableQuality.value &&
      !cooldown
    ) {
      return {
        error: "TARGET Pool 至少需要配置 1 项：属性维度、质量阈值、固定窗口或冷却属性。"
      };
    }
  }

  return {
    payload: {
      poolName: name,
      type: poolType.value,
      ...(fn ? { functionName: fn } : {}),
      workerGroupIds: groups,
      spec
    }
  };
}

const previewJson = computed(() => {
  const { payload } = buildPayload();
  if (payload) return JSON.stringify(payload, null, 2);
  return JSON.stringify(
    {
      poolName: poolName.value.trim() || "<poolName>",
      type: poolType.value,
      functionName: effectiveFunctionName.value || defaultFunctionName.value,
      workerGroupIds: workerGroupIds.value,
      spec: {}
    },
    null,
    2
  );
});

function handleSubmit(): void {
  localError.value = "";
  const { payload, error } = buildPayload();
  if (error || !payload) {
    localError.value = error ?? "请完善表单字段。";
    return;
  }
  emit("submit", payload);
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    title="注册 Pool 实例"
    size="620px"
    destroy-on-close
    data-testid="pool-editor-drawer"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div class="pool-editor">
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="Pool Type 是平台提供的调度机制，此表单用于实例化一个具名 Pool 并绑定 WorkerGroup（持久化至 control-plane.sqlite 并无锁热切换，零代码、零重启）。"
      />

      <el-alert
        v-if="localError"
        type="error"
        :closable="false"
        show-icon
        :title="localError"
        data-testid="pool-editor-local-error"
      />
      <el-alert
        v-if="serverError"
        type="error"
        :closable="false"
        show-icon
        :title="serverError"
        data-testid="pool-editor-server-error"
      />

      <section class="pool-editor__section">
        <div class="pool-editor__section-title">1. 基础标识与绑定</div>

        <div class="pool-editor__field">
          <label class="pool-editor__label" for="pool-editor-name">
            Pool 名称 <span class="pool-editor__required">*</span>
          </label>
          <el-input
            id="pool-editor-name"
            v-model="poolName"
            placeholder="例如：high-quality-accounts、cn-check-pool"
            data-testid="pool-editor-name"
          />
          <span class="pool-editor__hint">
            小写字母/数字开头，允许 <code>-</code> /
            <code>_</code>，创建后结构不可原地修改。
          </span>
        </div>

        <div class="pool-editor__field">
          <span class="pool-editor__label">
            Pool Type（调度机制） <span class="pool-editor__required">*</span>
          </span>
          <div class="pool-editor__type-grid" data-testid="pool-editor-types">
            <button
              v-for="item in availableTypes"
              :key="item"
              type="button"
              class="pool-editor__type-card"
              :class="{ 'is-active': poolType === item }"
              :data-testid="`pool-type-${item}`"
              @click="poolType = item"
            >
              <div class="pool-editor__type-head">
                <el-tag size="small" :type="POOL_TYPE_META[item].tag" effect="plain">
                  {{ item }}
                </el-tag>
                <span class="pool-editor__type-label">{{
                  POOL_TYPE_META[item].label.split(" · ")[1]
                }}</span>
              </div>
              <p class="pool-editor__type-desc">{{ POOL_TYPE_META[item].summary }}</p>
            </button>
          </div>
        </div>

        <div class="pool-editor__field">
          <label class="pool-editor__label" for="pool-editor-fn">
            查询函数名（可选）
          </label>
          <el-input
            id="pool-editor-fn"
            v-model="functionName"
            :placeholder="`留空自动生成：${defaultFunctionName}`"
            data-testid="pool-editor-function"
          />
        </div>

        <div class="pool-editor__field">
          <label class="pool-editor__label">
            绑定 WorkerGroup <span class="pool-editor__required">*</span>
          </label>
          <el-select
            v-model="workerGroupIds"
            multiple
            filterable
            allow-create
            default-first-option
            placeholder="选择或输入已注册的 WorkerGroup"
            style="width: 100%"
            data-testid="pool-editor-groups"
          >
            <el-option
              v-for="group in selectableGroupIds"
              :key="group"
              :label="group"
              :value="group"
            />
          </el-select>
          <span class="pool-editor__hint">
            仅支持已注册的 WorkerGroup；注册完成后即可在 Project 中授权绑定。
          </span>
        </div>
      </section>

      <section class="pool-editor__section">
        <div class="pool-editor__section-title">2. 策略参数（{{ poolType }}）</div>

        <el-alert
          v-if="poolType === 'ANY'"
          type="success"
          :closable="false"
          show-icon
          title="ANY 池无需额外资格参数：所有该 Group 下的到期 HOT Worker 均可按轮转入池。"
        />

        <div v-else-if="poolType === 'QUALITY'" class="pool-editor__grid">
          <div class="pool-editor__field pool-editor__field--full">
            <label class="pool-editor__label">
              评分字段（PlatformProperties key）
              <span class="pool-editor__required">*</span>
            </label>
            <el-input
              v-model="qualityScoreProperty"
              placeholder="例如：qualityScore"
              data-testid="pool-editor-quality-prop"
            />
          </div>
          <div class="pool-editor__field">
            <label class="pool-editor__label">
              最低分 minScore（含） <span class="pool-editor__required">*</span>
            </label>
            <el-input
              v-model="qualityMinScoreText"
              placeholder="例如：80"
              data-testid="pool-editor-quality-min"
            />
          </div>
          <div class="pool-editor__field">
            <label class="pool-editor__label">最高分 maxScore（可选，含）</label>
            <el-input
              v-model="qualityMaxScoreText"
              placeholder="留空不设上限"
              data-testid="pool-editor-quality-max"
            />
          </div>
        </div>

        <div v-else-if="poolType === 'WINDOW'" class="pool-editor__grid">
          <div class="pool-editor__field">
            <label class="pool-editor__label">
              时间戳属性 <span class="pool-editor__required">*</span>
            </label>
            <el-input
              v-model="windowTimestampProperty"
              placeholder="例如：regWindowAt"
              data-testid="pool-editor-window-ts"
            />
          </div>
          <div class="pool-editor__field">
            <label class="pool-editor__label">
              计数字段 <span class="pool-editor__required">*</span>
            </label>
            <el-input
              v-model="windowCountProperty"
              placeholder="例如：regWindowCount"
              data-testid="pool-editor-window-cnt"
            />
          </div>
          <div class="pool-editor__field">
            <label class="pool-editor__label">
              时间窗口（毫秒） <span class="pool-editor__required">*</span>
            </label>
            <el-input
              v-model="windowMillisText"
              placeholder="60000"
              data-testid="pool-editor-window-ms"
            />
            <div class="pool-editor__presets">
              <button
                v-for="preset in WINDOW_PRESETS"
                :key="preset.ms"
                type="button"
                class="pool-editor__preset-btn"
                @click="windowMillisText = String(preset.ms)"
              >
                {{ preset.label }}
              </button>
            </div>
          </div>
          <div class="pool-editor__field">
            <label class="pool-editor__label">
              窗口次数上限 maxCount <span class="pool-editor__required">*</span>
            </label>
            <el-input
              v-model="windowMaxCountText"
              placeholder="10"
              data-testid="pool-editor-window-max"
            />
          </div>
        </div>

        <div v-else-if="poolType === 'TARGET'" class="pool-editor__target">
          <div class="pool-editor__subhead">
            <span>属性维度（最多 6 个，可留空仅用条件）</span>
            <el-button
              size="small"
              :icon="Plus"
              :disabled="dimensions.length >= 6"
              data-testid="pool-editor-add-dim"
              @click="addDimension"
            >
              添加维度
            </el-button>
          </div>
          <div
            v-for="(dim, idx) in dimensions"
            :key="dim.key"
            class="pool-editor__dim-row"
          >
            <el-input
              v-model="dim.name"
              size="small"
              placeholder="维度名（如 country）"
              :data-testid="`pool-editor-dim-name-${idx}`"
            />
            <el-select v-model="dim.source" size="small" style="width: 112px">
              <el-option label="worker" value="worker" />
              <el-option label="platform" value="platform" />
            </el-select>
            <el-input
              v-model="dim.propertyKey"
              size="small"
              placeholder="属性 Key"
              :data-testid="`pool-editor-dim-key-${idx}`"
            />
            <el-switch v-model="dim.required" active-text="必填" size="small" />
            <el-switch
              v-model="dim.multiValue"
              active-text="集合"
              size="small"
              title="属性值为 JSON 字符串数组，与查询值有交集即匹配"
              :data-testid="'pool-editor-multi-value-' + idx"
            />
            <el-button
              size="small"
              type="danger"
              text
              :icon="Delete"
              @click="removeDimension(dim.key)"
            />
          </div>

          <div class="pool-editor__toggle-block">
            <div class="pool-editor__toggle-row">
              <span>组合质量阈值（PlatformProperties）</span>
              <el-switch
                v-model="targetEnableQuality"
                data-testid="pool-editor-target-quality-toggle"
              />
            </div>
            <div v-if="targetEnableQuality" class="pool-editor__grid">
              <div class="pool-editor__field pool-editor__field--full">
                <el-input
                  v-model="qualityScoreProperty"
                  size="small"
                  placeholder="评分属性（如 qualityScore）"
                  data-testid="pool-editor-target-quality-prop"
                />
              </div>
              <div class="pool-editor__field">
                <el-input
                  v-model="qualityMinScoreText"
                  size="small"
                  placeholder="最低分 minScore"
                  data-testid="pool-editor-target-quality-min"
                />
              </div>
              <div class="pool-editor__field">
                <el-input
                  v-model="qualityMaxScoreText"
                  size="small"
                  placeholder="最高分 maxScore（可选）"
                />
              </div>
            </div>
          </div>

          <div class="pool-editor__toggle-block">
            <div class="pool-editor__toggle-row">
              <span>组合固定窗口限额（PlatformProperties）</span>
              <el-switch
                v-model="targetEnableWindow"
                data-testid="pool-editor-target-window-toggle"
              />
            </div>
            <div v-if="targetEnableWindow" class="pool-editor__grid">
              <div class="pool-editor__field">
                <el-input
                  v-model="windowTimestampProperty"
                  size="small"
                  placeholder="时间戳属性"
                />
              </div>
              <div class="pool-editor__field">
                <el-input
                  v-model="windowCountProperty"
                  size="small"
                  placeholder="计数字段"
                />
              </div>
              <div class="pool-editor__field">
                <el-input
                  v-model="windowMillisText"
                  size="small"
                  placeholder="窗口毫秒数"
                />
              </div>
              <div class="pool-editor__field">
                <el-input
                  v-model="windowMaxCountText"
                  size="small"
                  placeholder="次数上限"
                />
              </div>
            </div>
          </div>

          <div class="pool-editor__field">
            <label class="pool-editor__label"
              >冷却截止属性（可选，PlatformProperties）</label
            >
            <el-input
              v-model="targetCooldownProperty"
              size="small"
              placeholder="例如：checkCooldownUntil（留空不启用冷却）"
              data-testid="pool-editor-target-cooldown"
            />
          </div>
        </div>
      </section>

      <section class="pool-editor__section">
        <div class="pool-editor__subhead">
          <span>API 请求预览（POST /api/v1/pools）</span>
          <el-button
            size="small"
            link
            type="primary"
            @click="showJsonPreview = !showJsonPreview"
          >
            {{ showJsonPreview ? "收起 JSON" : "展开 JSON" }}
          </el-button>
        </div>
        <pre
          v-if="showJsonPreview"
          class="pool-editor__json"
          data-testid="pool-editor-preview"
          >{{ previewJson }}</pre
        >
      </section>
    </div>

    <template #footer>
      <div class="pool-editor__footer">
        <el-button :disabled="saving" @click="emit('update:modelValue', false)"
          >取消</el-button
        >
        <el-button
          type="primary"
          :loading="saving"
          data-testid="pool-editor-submit"
          @click="handleSubmit"
        >
          确认注册 Pool
        </el-button>
      </div>
    </template>
  </el-drawer>
</template>

<style scoped>
.pool-editor {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.pool-editor__section {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  background: var(--el-fill-color-blank);
}

.pool-editor__section-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.pool-editor__field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.pool-editor__field--full {
  grid-column: 1 / -1;
}

.pool-editor__label {
  font-size: 12px;
  font-weight: 500;
  color: var(--el-text-color-regular);
}

.pool-editor__required {
  color: var(--el-color-danger);
}

.pool-editor__hint {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}

.pool-editor__type-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.pool-editor__type-card {
  text-align: left;
  padding: 10px;
  border: 1px solid var(--el-border-color);
  border-radius: 8px;
  background: var(--el-bg-color);
  cursor: pointer;
  transition:
    border-color 0.15s,
    background-color 0.15s;
}

.pool-editor__type-card:hover {
  border-color: var(--el-color-primary-light-5);
}

.pool-editor__type-card.is-active {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}

.pool-editor__type-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 4px;
}

.pool-editor__type-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.pool-editor__type-desc {
  margin: 0;
  font-size: 11px;
  line-height: 1.45;
  color: var(--el-text-color-secondary);
}

.pool-editor__grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.pool-editor__presets {
  display: flex;
  gap: 6px;
  margin-top: 2px;
}

.pool-editor__preset-btn {
  padding: 2px 8px;
  font-size: 11px;
  border: 1px solid var(--el-border-color);
  border-radius: 4px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-regular);
  cursor: pointer;
}

.pool-editor__preset-btn:hover {
  border-color: var(--el-color-primary);
  color: var(--el-color-primary);
}

.pool-editor__target {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.pool-editor__subhead {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  font-weight: 500;
  color: var(--el-text-color-regular);
}

.pool-editor__dim-row {
  display: grid;
  grid-template-columns: 1fr 112px 1fr auto auto auto;
  gap: 6px;
  align-items: center;
}

.pool-editor__toggle-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
}

.pool-editor__toggle-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  font-weight: 500;
}

.pool-editor__json {
  margin: 0;
  padding: 10px;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  font-size: 11px;
  line-height: 1.45;
  overflow-x: auto;
}

.pool-editor__footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
</style>
