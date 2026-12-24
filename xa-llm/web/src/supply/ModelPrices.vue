<script setup lang="ts">
import { computed, ref, onBeforeUnmount, onMounted, watch } from "vue";
import { ElDrawer } from "element-plus";
import { useWorkspaceApi } from "../shared/api";
import { useReference } from "../reference/catalog";
import type { Directory } from "./definitions";
import {
  draft,
  parseDraft,
  price,
  priceList,
  label,
  suggested,
  suggestions,
  type Price,
  type Rates
} from "./pricing";
import PriceFields from "./PriceFields.vue";
const props = defineProps<{ base: string; directory: Directory }>();
const prices = defineModel<Record<string, Price>>("prices", { required: true });
const { supply } = useWorkspaceApi();
const { snapshot } = useReference();
const ctrl = new AbortController();
onBeforeUnmount(() => ctrl.abort());
const { signal } = ctrl;
const phase = ref<"loading" | "unavailable" | "ready">("loading");
const opened = ref(false),
  id = ref(""),
  form = ref(draft()),
  busy = ref(false),
  error = ref("");
const selected = ref<string[]>([]);
const current = computed(() => prices.value[id.value]);
const offers = computed(() =>
  suggestions(
    snapshot.value,
    props.directory.actualModels[id.value]?.modelProvider,
    id.value
  )
);
const rows = computed(() =>
  Object.entries(props.directory.actualModels).map(([model, m]) => {
    const choices = suggestions(snapshot.value, m.modelProvider, model);
    const r = suggested(choices),
      old = prices.value[model]?.rates;
    return {
      model,
      old,
      r,
      condition: choices.some((c) => c.conditional),
      state: !r
        ? "无唯一参考价"
        : !old
          ? "未配置"
          : label(r) === label(old)
            ? "一致"
            : "存在差异"
    };
  })
);
let generation = 0;
async function refresh() {
  const attempt = ++generation;
  phase.value = "loading";
  try {
    const data = priceList.parse(await supply(props.base, signal, "/model-prices"));
    if (signal.aborted || attempt !== generation) return;
    prices.value = data.prices;
    phase.value = "ready";
  } catch {
    if (attempt === generation) phase.value = "unavailable";
  }
}
onMounted(refresh);
watch(
  () => props.directory,
  () => {
    if (!opened.value) void refresh();
  }
);
function open(key = "") {
  if (phase.value !== "ready") return;
  id.value = key;
  error.value = "";
  form.value = draft(current.value?.rates ?? suggested(offers.value));
  selected.value = rows.value.filter((r) => r.r && !r.old).map((r) => r.model);
  opened.value = true;
}
defineExpose({ open, refresh, phase });
async function write(key: string, rates?: Rates) {
  const updated = price.parse(
    await supply(props.base, signal, "/model-prices", {
      modelId: key,
      revision: prices.value[key]?.revision ?? 0,
      ...(rates ? { rates } : { clear: true })
    })
  );
  prices.value = { ...prices.value, [key]: updated };
}
async function save(clear = false) {
  if (busy.value || phase.value !== "ready") return;
  busy.value = true;
  try {
    if (id.value) {
      if (clear && !window.confirm("清除当前价格后，后续调用将标为未计价。确认清除？"))
        return;
      const next = parseDraft(form.value);
      if (!clear && !next.success) {
        error.value = "请填写非负单价，最多 6 位小数。";
        return;
      }
      await write(id.value, clear ? undefined : next.data);
    } else {
      for (const row of rows.value)
        if (row.r && selected.value.includes(row.model)) await write(row.model, row.r);
    }
    opened.value = false;
  } catch {
    error.value =
      "价格修订冲突或保存结果未确认。已暂停后续写入，请重新读取当前价格后核对。";
    phase.value = "unavailable";
  } finally {
    busy.value = false;
  }
}
async function reload() {
  await refresh();
  if (phase.value === "ready") open(id.value);
}
</script>
<template>
  <button
    v-if="phase === 'unavailable'"
    type="button"
    class="llm-text"
    @click="refresh"
  >
    价格不可用 · 重新读取
  </button>
  <button
    v-else
    type="button"
    class="llm-text"
    :disabled="phase !== 'ready'"
    @click="open()"
  >
    批量核对参考价格
  </button>
  <ElDrawer
    v-model="opened"
    :title="id ? '调整标准价格' : '批量核对参考价格'"
    class="xa-detail"
    :size="id ? 'min(520px,100%)' : 'min(800px,100%)'"
    :close-on-click-modal="false"
    :before-close="
      (done) => {
        if (!busy) done();
      }
    "
  >
    <div class="llm price-review" :inert="busy">
      <p>
        USD / 1M Tokens ·
        依次为普通输入、输出、缓存读取、缓存写入。调价只影响后续请求，不产生扣款。
      </p>
      <template v-if="id">
        <h3>{{ directory.actualModels[id]?.displayName || id }}</h3>
        <code>{{ id }}</code>
        <p>当前价格 {{ label(current?.rates) }}</p>
        <PriceFields v-model="form" :offers="offers" :date="snapshot?.date" />
        <button
          v-if="current?.rates"
          type="button"
          class="llm-text"
          @click="save(true)"
        >
          清除当前价格
        </button>
      </template>
      <template v-else>
        <p>
          models.dev · {{ snapshot?.date ?? "正在读取" }}。默认仅勾选可补齐的模型。带 *
          的报价可能存在其他条件，请按固定基础价核对。
        </p>
        <label v-for="r of rows" :key="r.model" class="rate-row">
          <input
            v-model="selected"
            type="checkbox"
            :value="r.model"
            :disabled="!r.r || r.state === '一致'"
          />
          <span
            ><b>{{ r.model }}</b
            ><small>当前 {{ label(r.old) }}</small>
            <small v-if="r.r"
              >参考 {{ label(r.r) }} {{ r.condition ? "*" : "" }}</small
            ></span
          ><span>{{ r.state }}</span>
        </label>
      </template>
      <p v-if="error" role="alert">{{ error }}</p>
    </div>
    <template #footer>
      <div class="llm detail-actions">
        <button
          type="button"
          class="llm-button"
          :disabled="busy"
          @click="opened = false"
        >
          取消
        </button>
        <button
          v-if="phase !== 'ready'"
          type="button"
          class="solid-action"
          :disabled="phase === 'loading'"
          @click="reload"
        >
          重新读取
        </button>
        <button
          v-else
          type="button"
          class="solid-action"
          :disabled="busy || (!id && !selected.length)"
          @click="save()"
        >
          {{
            busy
              ? "正在保存"
              : id
                ? "保存标准价格"
                : "应用已选价格 (" + selected.length + ")"
          }}
        </button>
      </div>
    </template>
  </ElDrawer>
</template>
<style scoped>
.price-review {
  display: grid;
  gap: 12px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.rate-row {
  display: grid;
  grid-template-columns: 24px minmax(0, 1fr) auto;
  gap: 10px;
  padding: 12px 0;
  border-bottom: 1px solid var(--rv-border);
  align-items: center;
}
.rate-row small {
  display: block;
  font-variant-numeric: tabular-nums;
}
.price-review [role="alert"] {
  color: var(--el-color-danger);
}
</style>
