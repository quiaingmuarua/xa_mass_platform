<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import {
  ElDrawer,
  ElSelect,
  ElOption,
  ElButton,
  ElSwitch,
  ElTag,
  ElInputNumber,
  ElAlert
} from "element-plus";
import "element-plus/es/components/input-number/style/css";
import "element-plus/es/components/drawer/style/css";
import { Delete, Plus, RefreshRight } from "@element-plus/icons-vue";
import axios from "axios";
import { consoleIdentity } from "@/console-identity";
import { useRuntimeViewerConfig } from "@/runtime-context";
import type { WorkerPoolSummaryEntry } from "@/runtime-viewer/worker-pool-observation";
import {
  keyOf,
  requestRefill,
  ruleError,
  type RefillPolicy,
  type RefillView,
  type Target
} from "@/runtime-viewer/pool-refill";
import { refillPreview, scenes } from "@/runtime-viewer/pool-refill-preview";

const props = defineProps<{ entry: WorkerPoolSummaryEntry }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const config = useRuntimeViewerConfig();
const mock = config.mode === "mock";
const scene = ref(2);
const view = ref<RefillView>();
const draft = ref<RefillPolicy>();
const busy = ref(false);
const blocked = ref(false);
const error = ref("");
const notice = ref("");
const visible = ref(true);
const edited = computed(
  () => JSON.stringify(view.value?.policy) !== JSON.stringify(draft.value)
);
const writable = computed(
  () => !!view.value?.writable && !busy.value && !blocked.value
);
const editing = computed(() => writable.value && !!draft.value?.enabled);
const validation = computed(() =>
  draft.value ? ruleError(draft.value, view.value?.options) : ""
);
const observed = computed(
  () => new Map(view.value?.coverage.targets.map((t) => [keyOf(t.target), t]))
);
const effective = computed(
  () => new Map(view.value?.effectiveDemand.map((t) => [keyOf(t.target), t.count]))
);
const status = computed(() => {
  const data = view.value;
  if (!data) return "";
  if (!data.compatible) return "配置不可用，已恢复应用默认";
  if (data.active === false) return "当前无活跃需求";
  if (data.observedRevision !== data.policy.revision) return "等待下一轮采用";
  return "已采用";
});
const stock = computed(() => view.value?.coverage.stock);
const opts = computed(() => view.value?.options);
const channelList = computed(() => Object.entries(opts.value?.primary ?? {}));
function modelList(t: Target) {
  const channel = t.apiProvider?.[0];
  return Object.entries(opts.value?.secondary ?? {}).filter(
    ([id]) => !channel || opts.value?.supported[channel]?.includes(id)
  );
}
function change(t: Target, dim: string, value: string | undefined) {
  if (value) t[dim] = [value];
  else delete t[dim];
  if (t.model && !modelList(t).some(([id]) => id === t.model[0])) delete t.model;
}
function update(data: RefillView) {
  view.value = data;
  draft.value = structuredClone(data.policy);
  blocked.value = false;
  error.value = "";
}
function reset() {
  const data = refillPreview(scene.value);
  data.writable = consoleIdentity.current.value?.role === "admin";
  update(data);
  notice.value = "";
}
const controller = new AbortController();
async function request(save = false) {
  if (busy.value) return;
  busy.value = true;
  notice.value = "";
  error.value = "";
  try {
    const input = save ? draft.value : undefined;
    const data = mock
      ? refillPreview(
          scene.value,
          input ? { ...input, revision: input.revision + 1 } : undefined
        )
      : await requestRefill(config, props.entry, controller.signal, input);
    if (controller.signal.aborted) return;
    if (mock) data.writable = consoleIdentity.current.value?.role === "admin";
    update(data);
    if (save) {
      notice.value = mock
        ? "模拟策略已采用，仅在本次演示中有效。"
        : "策略已保存。刷新可查看补给轮次和库存。";
      if (!mock) emit("saved");
    }
  } catch (e) {
    if (controller.signal.aborted) return;
    const code = axios.isAxiosError(e) ? e.response?.status : undefined;
    blocked.value = code !== 400;
    error.value =
      code === 409
        ? "修订已变化或目录只读，请重新读取后再编辑。"
        : code === 403
          ? "权限不足，请检查平台和应用权限。"
          : code === 400
            ? "请核对渠道、型号和目标数量。"
            : save
              ? "保存结果未知，请重新读取核对，未自动重发。"
              : "读取失败，请重新读取。";
  } finally {
    busy.value = false;
  }
}
onMounted(() => request());
onBeforeUnmount(() => controller.abort());
watch(consoleIdentity.current, () => emit("close"));
</script>

<template>
  <el-drawer
    v-model="visible"
    title="补给策略"
    size="min(800px, 100vw)"
    :close-on-click-modal="!busy"
    :close-on-press-escape="!busy"
    :show-close="!busy"
    @closed="emit('close')"
  >
    <div class="refill">
      <header>
        <div>
          <b>{{ view?.service }}</b>
          <p>{{ entry.workerGroupId }} / {{ entry.poolName }}</p>
        </div>
        <div v-if="mock" class="actions">
          <span>演示</span
          ><el-select
            v-model="scene"
            aria-label="演示场景"
            style="width: 138px"
            @change="reset"
          >
            <el-option v-for="(name, i) in scenes" :key="name" :value="i" :label="name"
          /></el-select>
          <el-button @click="reset">重置</el-button>
        </div>
        <el-button v-else :icon="RefreshRight" :disabled="busy" @click="request()">{{
          blocked ? "重新读取" : edited ? "放弃更改并刷新" : "刷新"
        }}</el-button>
      </header>
      <el-alert
        v-if="error"
        role="alert"
        type="error"
        :title="error"
        :closable="false"
      />
      <el-alert v-if="notice" type="success" :title="notice" :closable="false" />
      <template v-if="view && draft && stock">
        <header>
          <div class="actions">
            <el-switch
              v-model="draft.enabled"
              :disabled="!writable"
              aria-label="启用运营管理"
            /><b>{{ draft.enabled ? "运营管理" : "应用默认" }}</b>
          </div>
          <span class="muted">修订 {{ view.policy.revision }} · {{ status }}</span>
        </header>
        <p v-if="!view.writable">
          当前只读。保存需要平台管理员、应用权限和可写控制面数据库。
        </p>
        <section class="stock">
          <div>
            <b>{{ stock.readyEntries }}</b> 就绪
          </div>
          <div>
            <b>{{ stock.deferredEntries }}</b> 延迟
          </div>
          <div>
            <b>{{ stock.expiredPendingEntries }}</b> 待清理
          </div>
          <div>
            <b>{{ stock.remainingCapacity }}</b> 剩余容量
          </div>
        </section>
        <el-alert
          v-if="stock.remainingCapacity === 0"
          type="warning"
          :closable="false"
          title="库存容量受限。未覆盖的目标需等待可用空间，已有候选不会被主动移除。"
        />
        <header>
          <div>
            <b>共享水位</b>
            <p>应用默认 {{ view.defaultCount }} · 所有合格候选均可计入</p>
          </div>
          <el-input-number
            v-if="draft.enabled"
            v-model="draft.sharedCount"
            aria-label="共享水位"
            :min="1"
            :max="1000"
            :precision="0"
            :disabled="!editing"
          />
          <b v-else>{{ view.defaultCount }}</b>
        </header>
        <p
          v-if="
            stock.readyEntries > (draft.enabled ? draft.sharedCount : view.defaultCount)
          "
        >
          当前就绪数量高于目标。已有库存继续按正常领取和过期规则消化。
        </p>
        <p v-if="effective.get('[]') !== undefined">
          最近一轮合并后的共享目标为 {{ effective.get("[]") }}，就绪缺口
          {{ Math.max(0, (effective.get("[]") ?? 0) - stock.readyEntries) }}。
        </p>
        <header>
          <b>渠道和模型目标</b
          ><el-button
            :icon="Plus"
            type="primary"
            plain
            :disabled="!editing || draft.targets.length >= 99"
            @click="draft.targets.push({ enabled: true, target: {}, count: 1 })"
            >添加目标</el-button
          >
        </header>
        <p v-if="!draft.enabled">
          应用默认生效时保留运营配置。开启运营管理后可调整各目标。
        </p>
        <p v-if="!draft.targets.length">
          尚无附加目标。可以按渠道、实际模型或两者组合补给。
        </p>
        <div v-for="(row, i) in draft.targets" :key="i" class="rule">
          <label
            >API 渠道<el-select
              :model-value="row.target.apiProvider?.[0]"
              placeholder="全部渠道"
              :disabled="!editing"
              filterable
              clearable
              @change="change(row.target, 'apiProvider', $event)"
            >
              <el-option
                v-for="[id, name] in channelList"
                :key="id"
                :value="id"
                :label="name + ' · ' + id" /></el-select
          ></label>
          <label
            >实际模型<el-select
              :model-value="row.target.model?.[0]"
              placeholder="全部型号"
              filterable
              clearable
              :disabled="!editing"
              @change="change(row.target, 'model', $event)"
            >
              <el-option
                v-for="[id, name] in modelList(row.target)"
                :key="id"
                :value="id"
                :label="name + ' · ' + id" /></el-select
          ></label>
          <label
            >目标<el-input-number
              v-model="row.count"
              :precision="0"
              :min="1"
              :max="1000"
              controls-position="right"
              :disabled="!editing"
          /></label>
          <div class="actions">
            <el-switch
              v-model="row.enabled"
              aria-label="启用当前目标"
              :disabled="!editing"
            /><el-button
              link
              :icon="Delete"
              aria-label="移除目标"
              :disabled="!editing"
              @click="draft.targets.splice(i, 1)"
            />
          </div>
          <div class="line">
            <template
              v-if="Object.keys(row.target).length && observed.has(keyOf(row.target))"
            >
              <span>就绪 {{ observed.get(keyOf(row.target))?.ready }}</span>
              <span>延迟 {{ observed.get(keyOf(row.target))?.deferred }}</span>
              <span v-if="effective.has(keyOf(row.target))"
                >最近合并目标 {{ effective.get(keyOf(row.target)) }}</span
              >
              <el-tag v-if="!draft.enabled || !row.enabled" type="info">已停用</el-tag>
              <el-tag
                v-else-if="row.count > (observed.get(keyOf(row.target))?.ready ?? 0)"
                type="warning"
                >缺口
                {{ row.count - (observed.get(keyOf(row.target))?.ready ?? 0) }}</el-tag
              >
              <el-tag v-else type="success">已覆盖</el-tag>
            </template>
            <span v-else>当前快照未统计此条件</span>
          </div>
        </div>
        <p>
          一份候选可同时满足多个目标，实际只能领取一次。目标不预留并发，停用规则不会禁止渠道执行。
        </p>
        <details>
          <summary>其他 Task 的补给需求（{{ view.otherDemand.length }}）</summary>
          <p>相同条件取最大值。其他 Task 仍可维持更高水位。</p>
          <p v-for="row in view.otherDemand" :key="keyOf(row.target)">
            {{ Object.keys(row.target).length ? JSON.stringify(row.target) : "共享" }} ·
            {{ row.count }}
          </p>
        </details>
        <details>
          <summary>计数与采用记录</summary>
          <p>
            库存观察于
            {{ new Date(view.coverage.observedAtMillis).toLocaleString() }}。{{
              view.coverage.cooldown
                ? "补给按就绪候选计数。"
                : "补给按驻留条目计数，可能含待清理条目。"
            }}
            页面缺口按就绪数量计算。
          </p>
          <p v-if="view.observedAtMillis">
            最近一轮 {{ new Date(view.observedAtMillis).toLocaleString() }} · 修订
            {{ view.observedRevision }}
          </p>
          <p v-if="view.modifiedBy">
            更新人 {{ view.modifiedBy }} ·
            {{ new Date(view.modifiedAt).toLocaleString() }}
          </p>
        </details>
      </template>
    </div>
    <template #footer
      ><div v-if="validation" role="alert" class="invalid">{{ validation }}</div>
      <el-button :disabled="busy" @click="visible = false">{{
        view?.writable ? "取消" : "关闭"
      }}</el-button>
      <el-button
        v-if="view?.writable"
        type="primary"
        :loading="busy"
        :disabled="!writable || !!validation || !edited"
        @click="request(true)"
        >保存策略</el-button
      ></template
    >
  </el-drawer>
</template>
<style scoped>
.refill {
  display: grid;
  gap: 18px;
  line-height: 1.55;
  color: var(--el-text-color-primary);
  font-size: 14px;
  overflow-wrap: anywhere;
}
header,
.actions,
.line,
.stock {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
header,
.stock {
  justify-content: space-between;
}
p,
.muted,
.line,
label {
  color: var(--el-text-color-secondary);
  font-size: 13px;
  margin: 0;
}
.stock {
  border-radius: 10px;
  background: var(--el-fill-color-light);
  padding: 18px;
}
.stock b {
  font-size: 21px;
  font-variant-numeric: tabular-nums;
  margin-right: 4px;
}
.rule {
  display: grid;
  grid-template-columns: 1fr 1fr 105px auto;
  gap: 10px;
  align-items: end;
  border-top: 1px solid var(--el-border-color-lighter);
  padding-top: 12px;
}
.rule label {
  min-width: 0;
  display: grid;
  gap: 5px;
}
.rule .el-input-number {
  width: 100%;
}
.line {
  grid-column: 1/-1;
  gap: 14px;
}
summary {
  cursor: pointer;
}
.invalid {
  color: var(--el-color-danger);
  margin-bottom: 8px;
}
@media (max-width: 640px) {
  .rule {
    grid-template-columns: 1fr 1fr;
  }
  .stock {
    display: grid;
    grid-template-columns: 1fr 1fr;
  }
  .actions {
    justify-content: flex-end;
  }
}
</style>
