<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { Refresh } from "@element-plus/icons-vue";
import {
  applyCheckTypeToDraft,
  applyGroupBindingsToDraft,
  applyPoolSelectionToDraft,
  buildCheckEntryFromDraft,
  defaultParametersForType,
  dimensionPresetsFor,
  listHostPoolOptions,
  validateEditorDraft,
  type CheckEditorDraft,
  type CheckEntry,
  type EditorPoolMode
} from "./editor";
import {
  buildCheckMappings,
  type CheckMappingView,
  type GroupBindingsLookupEntry
} from "./mapping";
import { rangeExamples, seedTypeLabel } from "./model";
import {
  formatConfigurationDocument,
  SIMULATED_CONTRACT,
  type BatchCheckConfigurationView
} from "./settings";

const props = defineProps<{
  open: boolean;
  initialDraft?: CheckEditorDraft;
  snapshot: BatchCheckConfigurationView;
  availableGroupIds: string[];
  groupBindingsEntry: (groupId: string) => GroupBindingsLookupEntry | undefined;
  saving: boolean;
  submitError: string;
}>();

const emit = defineEmits<{
  close: [];
  save: [checkId: string, entry: CheckEntry, activateNow: boolean];
  applyToJson: [checkId: string, entry: CheckEntry];
  selectGroup: [groupId: string];
  refreshGroup: [groupId: string];
}>();

const CUSTOM_SENTINEL = "__custom__";
const draft = ref<CheckEditorDraft | undefined>();
const customGroupInput = ref(false);
const customEventInput = ref(false);

watch(
  () => [props.open, props.initialDraft] as const,
  ([isOpen, incoming]) => {
    if (!isOpen || !incoming) {
      draft.value = undefined;
      customGroupInput.value = false;
      customEventInput.value = false;
      return;
    }
    draft.value = JSON.parse(JSON.stringify(incoming)) as CheckEditorDraft;
    customGroupInput.value =
      !!incoming.workerGroupId &&
      !props.availableGroupIds.includes(incoming.workerGroupId);
    const groupEntry = incoming.workerGroupId
      ? props.groupBindingsEntry(incoming.workerGroupId)
      : undefined;
    const declared = groupEntry?.snapshot?.workerGroup?.eventCodes ?? [];
    customEventInput.value =
      declared.length > 0 &&
      !!incoming.eventCode &&
      !declared.includes(incoming.eventCode);
    if (incoming.workerGroupId) {
      emit("selectGroup", incoming.workerGroupId);
    }
  },
  { immediate: true }
);

const currentGroupEntry = computed(() =>
  draft.value?.workerGroupId
    ? props.groupBindingsEntry(draft.value.workerGroupId)
    : undefined
);
const currentBindings = computed(() => currentGroupEntry.value?.snapshot);
const declaredEvents = computed(
  () => currentBindings.value?.workerGroup?.eventCodes ?? []
);
const hostPoolOptions = computed(() => listHostPoolOptions(currentBindings.value));

// When bindings arrive asynchronously for a freshly-picked group in create mode, fill empty event/pool
watch(currentBindings, (bindings) => {
  if (!draft.value || !bindings) return;
  if (draft.value.workerGroupId !== bindings.workerGroupId) return;
  if (draft.value.mode === "create" && !draft.value.eventCode) {
    draft.value = applyGroupBindingsToDraft(
      draft.value,
      bindings.workerGroupId,
      bindings
    );
  }
});

const selectedContract = computed(() =>
  props.snapshot.checkTypes.find((c) => c.id === draft.value?.checkType)
);
const typeDefaults = computed(
  () => props.snapshot.saved.configuration.common.typeDefaults
);
const hasTypeDefault = computed(
  () =>
    !!draft.value &&
    Object.prototype.hasOwnProperty.call(typeDefaults.value, draft.value.checkType)
);
const existingCheckIds = computed(() =>
  Object.keys(props.snapshot.saved.configuration.checks)
);

const selectedTargetPoolOption = computed(() => {
  if (!draft.value || draft.value.poolMode !== "target_pool") return undefined;
  return hostPoolOptions.value.find(
    (opt) =>
      opt.mode === "target_pool" && opt.poolName === draft.value!.selectedPoolName
  );
});

const validationErrors = computed(() => {
  if (!draft.value) return [];
  return validateEditorDraft(
    draft.value,
    existingCheckIds.value,
    props.snapshot.checkTypes,
    typeDefaults.value
  );
});

const liveEntryResult = computed<{ entry?: CheckEntry; error?: string }>(() => {
  if (!draft.value) return {};
  try {
    return { entry: buildCheckEntryFromDraft(draft.value) };
  } catch (err) {
    return { error: err instanceof Error ? err.message : "配置格式无效" };
  }
});

const liveMapping = computed<CheckMappingView | undefined>(() => {
  if (!draft.value || !liveEntryResult.value.entry) return undefined;
  const previewId = draft.value.checkId.trim() || "__preview__";
  const syntheticView: BatchCheckConfigurationView = {
    saved: {
      fingerprint: props.snapshot.saved.fingerprint,
      configuration: {
        common: props.snapshot.saved.configuration.common,
        checks: { [previewId]: liveEntryResult.value.entry }
      }
    },
    effective: props.snapshot.effective,
    restartRequired: true,
    checkTypes: props.snapshot.checkTypes
  };
  return buildCheckMappings(syntheticView, props.groupBindingsEntry).checks[0];
});

const drawerTitle = computed(() => {
  if (!draft.value) return "配置检查能力";
  if (draft.value.mode === "create") return "新增检查能力";
  if (draft.value.mode === "duplicate") return "复制检查能力";
  return `编辑检查能力 · ${draft.value.checkId}`;
});

function onCheckTypeChange(nextType: string) {
  if (!draft.value) return;
  draft.value = applyCheckTypeToDraft(
    draft.value,
    nextType,
    props.snapshot.checkTypes,
    typeDefaults.value
  );
}

function onGroupSelectChange(value: string) {
  if (!draft.value) return;
  if (value === CUSTOM_SENTINEL) {
    customGroupInput.value = true;
    draft.value.workerGroupId = "";
    return;
  }
  customGroupInput.value = false;
  const targetBindings = props.groupBindingsEntry(value)?.snapshot;
  draft.value = applyGroupBindingsToDraft(draft.value, value, targetBindings);
  customEventInput.value = false;
  emit("selectGroup", value);
}

function onCustomGroupInput(value: string) {
  if (!draft.value) return;
  draft.value.workerGroupId = value;
  const trimmed = value.trim();
  if (trimmed) emit("selectGroup", trimmed);
}

function onEventSelectChange(value: string) {
  if (!draft.value) return;
  if (value === CUSTOM_SENTINEL) {
    customEventInput.value = true;
    draft.value.eventCode = "";
    return;
  }
  customEventInput.value = false;
  draft.value.eventCode = value;
}

function selectPool(mode: EditorPoolMode, poolName: string) {
  if (!draft.value) return;
  draft.value = applyPoolSelectionToDraft(
    draft.value,
    mode,
    poolName,
    currentBindings.value
  );
}

function pinnedValuesFor(dimName: string): string[] {
  return draft.value?.pinnedTargetDimensions[dimName] ?? [];
}

function togglePinnedDimensionValue(dimName: string, value: string) {
  if (!draft.value) return;
  const current = new Set(pinnedValuesFor(dimName));
  if (current.has(value)) current.delete(value);
  else current.add(value);
  const next = { ...draft.value.pinnedTargetDimensions };
  if (current.size === 0) delete next[dimName];
  else next[dimName] = [...current].sort();
  draft.value.pinnedTargetDimensions = next;
}

function updatePinnedDimensionInput(dimName: string, raw: string) {
  if (!draft.value) return;
  const tokens = raw
    .split(/[,，\s]+/)
    .map((item) => item.trim())
    .filter(Boolean);
  const next = { ...draft.value.pinnedTargetDimensions };
  if (tokens.length === 0) delete next[dimName];
  else next[dimName] = [...new Set(tokens)].sort();
  draft.value.pinnedTargetDimensions = next;
}

function toggleBasicCountry(code: string) {
  if (!draft.value) return;
  const set = new Set(draft.value.basicCountryFilter);
  if (set.has(code)) set.delete(code);
  else set.add(code);
  draft.value.basicCountryFilter = [...set].sort();
}

function applySimulationPreset(presetName: string) {
  if (!draft.value) return;
  const ranges = rangeExamples[presetName];
  if (!ranges) return;
  draft.value.useTypeDefaultParameters = false;
  draft.value.parametersJson = formatConfigurationDocument({
    ranges,
    delayMs: [10, 50]
  });
}

function fillContractExampleParameters() {
  if (!draft.value) return;
  draft.value.useTypeDefaultParameters = false;
  draft.value.parametersJson = formatConfigurationDocument(
    defaultParametersForType(
      draft.value.checkType,
      props.snapshot.checkTypes,
      typeDefaults.value
    )
  );
}

function submitSave(activateNow: boolean) {
  if (
    !draft.value ||
    validationErrors.value.length > 0 ||
    !liveEntryResult.value.entry
  ) {
    return;
  }
  emit("save", draft.value.checkId.trim(), liveEntryResult.value.entry, activateNow);
}

function submitToJson() {
  if (
    !draft.value ||
    validationErrors.value.length > 0 ||
    !liveEntryResult.value.entry
  ) {
    return;
  }
  emit("applyToJson", draft.value.checkId.trim(), liveEntryResult.value.entry);
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === "Escape" && !props.saving) emit("close");
}
</script>

<template>
  <div
    v-if="open && draft"
    class="checks-editor-backdrop"
    data-testid="batch-check-editor-drawer"
    @click.self="!saving && emit('close')"
    @keydown="onKeydown"
  >
    <aside
      class="checks-editor-drawer"
      role="dialog"
      aria-modal="true"
      aria-labelledby="checks-editor-title"
    >
      <header class="checks-editor-drawer__head">
        <div>
          <h2 id="checks-editor-title">{{ drawerTitle }}</h2>
          <p class="checks-hint">
            复用当前宿主已装配的 Group、Event 与 Pool
            组合业务检查项；校验通过后可直接热生效。
          </p>
        </div>
        <button
          type="button"
          class="checks-link"
          :disabled="saving"
          aria-label="关闭编辑器"
          @click="emit('close')"
        >
          关闭
        </button>
      </header>

      <div class="checks-editor-drawer__body">
        <!-- Section 1: Basic identity & contract -->
        <section class="checks-editor-section" aria-label="基本信息与契约">
          <h3>1. 基本信息与契约类型</h3>
          <div class="checks-editor-grid">
            <label class="checks-editor-field">
              <span>checkId（唯一标识）</span>
              <input
                v-model="draft.checkId"
                type="text"
                aria-label="检查能力 ID"
                :disabled="draft.mode === 'edit' || saving"
                placeholder="例如 app-a-us-ios"
              />
              <small v-if="draft.mode === 'edit'" class="checks-hint">
                编辑模式锁定 checkId；如需改名请使用「复制」。
              </small>
            </label>
            <label class="checks-editor-field">
              <span>显示名称（label）</span>
              <input
                v-model="draft.label"
                type="text"
                aria-label="检查显示名称"
                :disabled="saving"
                placeholder="例如 App A 美国 iOS 注册检测"
              />
            </label>
            <label class="checks-editor-field">
              <span>契约类型（checkType）</span>
              <select
                :value="draft.checkType"
                aria-label="契约类型"
                :disabled="saving"
                @change="onCheckTypeChange(($event.target as HTMLSelectElement).value)"
              >
                <option
                  v-for="contract in snapshot.checkTypes"
                  :key="contract.id"
                  :value="contract.id"
                >
                  {{ contract.label }}（{{ contract.id }}）
                </option>
              </select>
              <small v-if="selectedContract" class="checks-hint">
                种子：{{ seedTypeLabel(selectedContract.seedType) }} · 单项最多
                {{ selectedContract.maxSeedsPerItem }} 种子
              </small>
            </label>
            <div class="checks-editor-inline-nums">
              <label class="checks-editor-field">
                <span>单价（积分/种子）</span>
                <input
                  v-model.number="draft.unitPrice"
                  type="number"
                  min="1"
                  step="1"
                  aria-label="积分单价"
                  :disabled="saving"
                />
              </label>
              <label class="checks-editor-field">
                <span>每项种子数</span>
                <input
                  v-model.number="draft.seedsPerItem"
                  type="number"
                  min="1"
                  :max="selectedContract?.maxSeedsPerItem ?? 100"
                  step="1"
                  aria-label="每项种子数"
                  :disabled="saving"
                />
              </label>
            </div>
          </div>
        </section>

        <!-- Section 2: Host Group & Event reuse -->
        <section class="checks-editor-section" aria-label="目标 Group 与事件绑定">
          <div class="checks-editor-section__head">
            <h3>2. 复用宿主 WorkerGroup 与 Event</h3>
            <el-button
              v-if="draft.workerGroupId.trim()"
              size="small"
              :icon="Refresh"
              :loading="currentGroupEntry?.loading ?? false"
              :disabled="saving"
              @click="emit('refreshGroup', draft.workerGroupId.trim())"
            >
              刷新 Group 绑定
            </el-button>
          </div>
          <div class="checks-editor-grid">
            <label class="checks-editor-field">
              <span>目标 WorkerGroup</span>
              <select
                v-if="availableGroupIds.length"
                :value="customGroupInput ? CUSTOM_SENTINEL : draft.workerGroupId"
                aria-label="目标 WorkerGroup"
                :disabled="saving"
                @change="
                  onGroupSelectChange(($event.target as HTMLSelectElement).value)
                "
              >
                <option value="" disabled>请选择宿主 Group</option>
                <option v-for="gid in availableGroupIds" :key="gid" :value="gid">
                  {{ gid }}
                </option>
                <option :value="CUSTOM_SENTINEL">自定义 Group ID…</option>
              </select>
              <input
                v-if="customGroupInput || !availableGroupIds.length"
                :value="draft.workerGroupId"
                type="text"
                aria-label="自定义 WorkerGroup"
                :disabled="saving"
                placeholder="输入宿主已注册的 workerGroupId"
                @input="onCustomGroupInput(($event.target as HTMLInputElement).value)"
              />
              <small v-if="currentGroupEntry?.error" class="checks-error">
                {{ currentGroupEntry.error }}
              </small>
            </label>

            <label class="checks-editor-field">
              <span>事件代码（eventCode）</span>
              <select
                v-if="declaredEvents.length"
                :value="customEventInput ? CUSTOM_SENTINEL : draft.eventCode"
                aria-label="事件代码"
                :disabled="saving"
                @change="
                  onEventSelectChange(($event.target as HTMLSelectElement).value)
                "
              >
                <option value="" disabled>请选择该 Group 已声明事件</option>
                <option v-for="ev in declaredEvents" :key="ev" :value="ev">
                  {{ ev }}
                </option>
                <option :value="CUSTOM_SENTINEL">自定义事件代码…</option>
              </select>
              <input
                v-if="customEventInput || !declaredEvents.length"
                v-model="draft.eventCode"
                type="text"
                aria-label="自定义事件代码"
                :disabled="saving"
                placeholder="例如 extension.worker.app.registration.check"
              />
              <small
                v-if="
                  declaredEvents.length &&
                  draft.eventCode &&
                  !declaredEvents.includes(draft.eventCode)
                "
                class="checks-hint"
              >
                提示：当前事件不在该 Group 已注册 eventCodes 列表中。
              </small>
            </label>
          </div>
        </section>

        <!-- Section 3: Pool / TargetPool dimensions / Refill -->
        <section class="checks-editor-section" aria-label="调度 Pool 与目标维度">
          <h3>3. 调度 Pool、查询函数与固定维度</h3>
          <div class="checks-editor-pool-grid">
            <button
              v-for="opt in hostPoolOptions"
              :key="opt.mode + ':' + opt.poolName"
              type="button"
              class="checks-editor-pool-card"
              :class="{
                'is-active':
                  draft.poolMode === opt.mode && draft.selectedPoolName === opt.poolName
              }"
              :disabled="saving"
              @click="selectPool(opt.mode, opt.poolName)"
            >
              <strong>{{ opt.label }}</strong>
              <small>{{ opt.detail }}</small>
            </button>
            <button
              v-if="!hostPoolOptions.length"
              type="button"
              class="checks-editor-pool-card"
              :class="{
                'is-active':
                  draft.poolMode === 'basic_pool' && draft.selectedPoolName === 'any'
              }"
              :disabled="saving"
              @click="selectPool('basic_pool', 'any')"
            >
              <strong>any（基础 Pool）</strong>
              <small>worker.any · 无额外属性筛选</small>
            </button>
            <button
              type="button"
              class="checks-editor-pool-card"
              :class="{ 'is-active': draft.poolMode === 'custom' }"
              :disabled="saving"
              @click="selectPool('custom', '')"
            >
              <strong>自定义 JSON（高级）</strong>
              <small>多条 refill 或自定义 workerSelector</small>
            </button>
          </div>

          <template v-if="draft.poolMode !== 'custom'">
            <div class="checks-editor-grid">
              <label class="checks-editor-field">
                <span>调度 Pool / 查询函数（自动联动）</span>
                <div class="checks-editor-readonly-pill">
                  <code>{{ draft.selectedPoolName }}</code> →
                  <code>{{ draft.selectedFunctionName }}</code>
                </div>
              </label>
              <label class="checks-editor-field">
                <span>补给目标水位（refill.count）</span>
                <input
                  v-model.number="draft.refillCount"
                  type="number"
                  min="1"
                  max="1000"
                  step="1"
                  aria-label="补给水位"
                  :disabled="saving"
                />
              </label>
            </div>

            <!-- TargetPool dimensions pinning -->
            <div
              v-if="
                draft.poolMode === 'target_pool' &&
                selectedTargetPoolOption?.dimensions.length
              "
              class="checks-editor-dims"
            >
              <p class="checks-hint">
                <strong>能力级固定维度（可选）</strong
                >：留空表示开放给任务创建页由操作员按次勾选；此处固定后将同时写入
                <code>refill.target</code> 与
                <code>workerSelector.input</code>，创建页不可覆盖。
              </p>
              <div class="checks-target-dims">
                <div
                  v-for="dim in selectedTargetPoolOption.dimensions"
                  :key="dim.name"
                  class="checks-target-dim"
                >
                  <div class="checks-target-dim__label">
                    <strong>{{ dim.name }}</strong>
                    <code>{{ dim.source }}.{{ dim.propertyKey }}</code>
                  </div>
                  <div class="checks-target-dim__controls">
                    <div
                      v-if="dimensionPresetsFor(dim.name).length"
                      class="checks-target-dim__chips"
                    >
                      <button
                        v-for="preset in dimensionPresetsFor(dim.name)"
                        :key="preset"
                        type="button"
                        class="checks-target-chip"
                        :class="{
                          'is-selected': pinnedValuesFor(dim.name).includes(preset)
                        }"
                        :aria-pressed="pinnedValuesFor(dim.name).includes(preset)"
                        :disabled="saving"
                        @click="togglePinnedDimensionValue(dim.name, preset)"
                      >
                        {{ preset }}
                      </button>
                    </div>
                    <input
                      type="text"
                      class="checks-target-dim__input"
                      :aria-label="`固定维度 ${dim.name}`"
                      :disabled="saving"
                      :value="pinnedValuesFor(dim.name).join(', ')"
                      placeholder="留空不固定，多值用逗号分隔"
                      @change="
                        updatePinnedDimensionInput(
                          dim.name,
                          ($event.target as HTMLInputElement).value
                        )
                      "
                    />
                  </div>
                </div>
              </div>
            </div>

            <!-- Basic country pool filter -->
            <div
              v-else-if="
                draft.poolMode === 'basic_pool' && draft.selectedPoolName === 'country'
              "
              class="checks-editor-dims"
            >
              <p class="checks-hint">country Pool 国家筛选（留空表示任意国家）：</p>
              <div class="checks-target-dim__chips">
                <button
                  v-for="code in ['CN', 'US', 'GB']"
                  :key="code"
                  type="button"
                  class="checks-target-chip"
                  :class="{ 'is-selected': draft.basicCountryFilter.includes(code) }"
                  :disabled="saving"
                  @click="toggleBasicCountry(code)"
                >
                  {{ code }}
                </button>
              </div>
            </div>
          </template>

          <template v-else>
            <div class="checks-editor-grid">
              <label class="checks-editor-field">
                <span>自定义 refill JSON</span>
                <textarea
                  v-model="draft.customRefillJson"
                  class="checks-editor-json-area"
                  aria-label="自定义 refill JSON"
                  spellcheck="false"
                  :disabled="saving"
                />
              </label>
              <label class="checks-editor-field">
                <span>自定义 workerSelector JSON</span>
                <textarea
                  v-model="draft.customSelectorJson"
                  class="checks-editor-json-area"
                  aria-label="自定义 workerSelector JSON"
                  spellcheck="false"
                  :disabled="saving"
                />
              </label>
            </div>
          </template>
        </section>

        <!-- Section 4: Contract Parameters -->
        <section class="checks-editor-section" aria-label="契约参数">
          <h3>4. 契约参数（parameters）</h3>
          <label class="checks-editor-checkbox">
            <input
              v-model="draft.useTypeDefaultParameters"
              type="checkbox"
              aria-label="沿用类型默认参数"
              :disabled="!hasTypeDefault || saving"
            />
            <span>
              沿用 <code>common.typeDefaults[{{ draft.checkType }}]</code> 默认参数
            </span>
          </label>
          <div v-if="!draft.useTypeDefaultParameters" class="checks-editor-params-box">
            <div class="checks-editor-param-presets">
              <template v-if="draft.checkType === SIMULATED_CONTRACT">
                <span class="checks-hint">快捷预设：</span>
                <button
                  v-for="presetName in Object.keys(rangeExamples)"
                  :key="presetName"
                  type="button"
                  class="checks-target-chip"
                  :disabled="saving"
                  @click="applySimulationPreset(presetName)"
                >
                  {{ presetName }}
                </button>
              </template>
              <button
                v-else
                type="button"
                class="checks-link"
                :disabled="saving"
                @click="fillContractExampleParameters"
              >
                填入契约示例参数
              </button>
            </div>
            <textarea
              v-model="draft.parametersJson"
              class="checks-editor-json-area"
              aria-label="契约参数 JSON"
              spellcheck="false"
              :disabled="saving"
            />
          </div>
        </section>

        <!-- Section 5: Live 4-stage preflight check & JSON preview -->
        <section class="checks-editor-section" aria-label="实时体检与预览">
          <h3>5. 实时宿主对齐体检</h3>
          <div v-if="liveMapping" class="checks-editor-preflight">
            <span
              v-if="
                liveMapping.diagnostics.length === 0 &&
                liveMapping.bindingsStatus === 'ready'
              "
              class="checks-diag-pill is-ok"
            >
              宿主绑定已对齐（0 告警）
            </span>
            <span
              v-else-if="liveMapping.bindingsStatus !== 'ready'"
              class="checks-hint"
            >
              {{
                liveMapping.bindingsStatus === "loading"
                  ? "正在读取宿主绑定以执行体检…"
                  : "未接入宿主绑定视图，保存后由服务端启动期校验资源依赖。"
              }}
            </span>
            <ul v-if="liveMapping.diagnostics.length" class="checks-editor-diag-list">
              <li v-for="diag in liveMapping.diagnostics" :key="diag.code + diag.title">
                <strong>{{ diag.title }}</strong
                >：{{ diag.detail }}
              </li>
            </ul>
          </div>
          <details class="checks-auxiliary">
            <summary>查看将写入的检查项 JSON 预览</summary>
            <pre v-if="liveEntryResult.entry" class="checks-json">{{
              formatConfigurationDocument(liveEntryResult.entry)
            }}</pre>
            <p v-else class="checks-error">{{ liveEntryResult.error }}</p>
          </details>
        </section>

        <ul
          v-if="validationErrors.length"
          class="checks-error checks-editor-errors"
          role="alert"
        >
          <li v-for="err in validationErrors" :key="err">{{ err }}</li>
        </ul>
        <p v-if="submitError" class="checks-error" role="alert">{{ submitError }}</p>
      </div>

      <footer class="checks-editor-drawer__foot">
        <el-button :disabled="saving" @click="emit('close')">取消</el-button>
        <el-button
          :disabled="saving || validationErrors.length > 0"
          @click="submitToJson"
        >
          写入 JSON 草稿
        </el-button>
        <el-button
          :disabled="saving || validationErrors.length > 0"
          @click="submitSave(false)"
        >
          仅保存（暂不生效）
        </el-button>
        <el-button
          type="primary"
          :loading="saving"
          :disabled="saving || validationErrors.length > 0"
          @click="submitSave(true)"
        >
          保存并立即生效
        </el-button>
      </footer>
    </aside>
  </div>
</template>
