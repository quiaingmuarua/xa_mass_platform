<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { ElDialog } from "element-plus";
import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { useWorkspaceApi } from "../shared/api";
import type { Model } from "../shared/observations";
import { definitionWriter, directorySchema, type Directory } from "./definitions";
import { SupplyFailure } from "./managed";
import { validId, validModel } from "./summary";
import { makers } from "./references";
import type { Pair } from "./onboarding";
import PriceFields from "./PriceFields.vue";
import { draft, parseDraft, suggestions, suggested, price } from "./pricing";
import ModelPicker from "../reference/ModelPicker.vue";
import { useReference } from "../reference/catalog";
import { quickFill } from "./quickFill";

const props = defineProps<{
  base: string;
  directory: Directory;
  catalog: Model[];
  aliases: string[];
  personal: boolean;
  initial: { maker: string; model?: string; paste?: boolean };
}>();
const emit = defineEmits<{
  priced: [];
  changed: [Directory];
  close: [];
  done: [maker: string];
}>();
const { transport, supply } = useWorkspaceApi();
const controller = new AbortController();
const { signal } = controller;
onBeforeUnmount(() => controller.abort());
const directory = shallowRef(props.directory);
const known = computed(() => directory.value.modelProviders);
const catalog = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
const aliases = computed(() => new Set(props.aliases));
const paste = ref(!!props.initial.paste);
const pasteError = ref("");
const selected = ref(new Map<string, string>());
const selectedIds = computed(() => new Set(selected.value.keys()));
const selection = ref(props.initial.maker);
const { snapshot } = useReference();
function suggestedNameFor(id: string) {
  const item = snapshot.value?.hints.get(id);
  return item && item.maker === maker.value ? item.name : "";
}
const customName = ref(""),
  customId = ref("");
const maker = computed(() =>
  selection.value === "@new" ? customId.value.trim() : selection.value
);
const title = computed(() =>
  selection.value === "@new"
    ? customName.value.trim()
    : (known.value[maker.value]?.displayName ??
      makers[maker.value as keyof typeof makers]?.name ??
      maker.value)
);
const registered = computed(() => Object.hasOwn(known.value, maker.value));
const makerError = computed(() => {
  if (!selection.value) return "请先选择模型厂商";
  if (!title.value || !validId(maker.value))
    return "请填写厂商名称，ID 使用 1–64 位字母、数字、短横线或下划线";
  if (selection.value === "@new" && registered.value && !started.value)
    return "厂商 ID 已登记，请直接选择已有厂商";
  if (registered.value && known.value[maker.value].displayName !== title.value)
    return "厂商名称已变化，请关闭后重新核对";
  return "";
});
const started = ref(false);
if (props.initial.model) {
  const id = props.initial.model;
  selected.value.set(id, "");
  watch(
    snapshot,
    (db) => {
      const hint = db?.hints.get(id);
      if (!hint || !selected.value.has(id) || started.value) return;
      if (!selection.value) selection.value = hint.maker;
      if (!selected.value.get(id)) selected.value.set(id, suggestedNameFor(id));
    },
    { immediate: true }
  );
}
const raw = ref("");
const duplicates = ref(0);
const saving = ref(false),
  checking = ref(false),
  complete = ref(false),
  failure = ref("");
const current = ref("");
const saved = ref(new Set<string>());
const verified = ref(new Set<string>());
const busy = computed(() => saving.value || checking.value);
function choose(id: string) {
  if (started.value || id === selection.value) return;
  if (
    selection.value &&
    selected.value.size &&
    !window.confirm("切换厂商会清空当前待登记清单，继续？")
  )
    return;
  if (selection.value) {
    selected.value.clear();
    duplicates.value = 0;
  }
  selection.value = id;
  pasteError.value = "";
}
function pick(rows: Pair[], add: boolean) {
  for (const row of rows)
    if (add) selected.value.set(row.actual, row.displayName ?? "");
    else selected.value.delete(row.actual);
}
const suggestedName = ref("");
function fillMaker() {
  const name = customName.value.trim();
  if (!customId.value || customId.value === suggestedName.value) {
    suggestedName.value = validId(name) ? name : "";
    customId.value = suggestedName.value;
  }
}
function include() {
  pasteError.value = "";
  if (!raw.value.trim()) return;
  const rows = new Map<string, string>();
  let repeated = 0;
  if (/^\s*[[{]/.test(raw.value)) {
    try {
      const fill = quickFill(
        raw.value,
        false,
        directory.value,
        props.catalog,
        maker.value
      );
      const owner = fill.rows[0].maker;
      if (owner && maker.value && owner !== maker.value) {
        pasteError.value = "厂商不同，请核对当前厂商后再填入。";
        return;
      }
      if (owner && !maker.value) selection.value = owner;
      for (const row of fill.rows)
        rows.set(
          row.actual,
          row.displayName === row.actual ? "" : (row.displayName ?? "")
        );
    } catch (e) {
      pasteError.value = e instanceof Error ? e.message : "无法读取 JSON。";
      if (pasteError.value.includes("凭据")) raw.value = "";
      return;
    }
  } else {
    if (/(?:^|[\s,])(?:sk-|xak_|Bearer\s)|["{}[\]:]/i.test(raw.value)) {
      pasteError.value = "请只填入模型 ID 或有效 JSON，不要包含凭据。";
      raw.value = "";
      return;
    }
    for (const id of raw.value
      .trim()
      .split(/[\s,，;；]+/u)
      .filter(Boolean)) {
      if (rows.has(id)) repeated++;
      rows.set(id, "");
    }
  }
  if (!selection.value) {
    pasteError.value = "请先选择厂商，或在 JSON 中填写 modelProvider。";
    return;
  }
  if (new Set([...selected.value.keys(), ...rows.keys()]).size > 100) {
    pasteError.value = "一次最多核对 100 个型号，请分批登记。";
    return;
  }
  for (const [id, name] of rows) {
    if (selected.value.has(id)) repeated++;
    else selected.value.set(id, name || suggestedNameFor(id));
  }
  duplicates.value = repeated;
  raw.value = "";
  paste.value = false;
}
function status(id: string) {
  if (!validModel(id) || Object.hasOwn(Object.prototype, id))
    return { error: "ID 格式不正确" };
  if (aliases.value.has(id)) return { error: "已用作客户端别名" };
  const existing = directory.value.actualModels;
  if (Object.hasOwn(existing, id)) {
    const current = existing[id].modelProvider;
    if (current && current !== maker.value) return { error: "已归属 " + current };
    if (current) return { skip: true };
  }
  const owner = catalog.value.get(id)?.modelProvider;
  if (owner && owner !== maker.value) return { error: "目录厂商为 " + owner };
  return {};
}
const rows = computed(() =>
  [...selected.value].map(([id, name]) => ({ id, name, ...status(id) }))
);
const pending = computed(() => rows.value.filter((r) => !r.skip && !r.error));
const conflicts = computed(() => rows.value.filter((r) => r.error));
const single = computed(() => (rows.value.length === 1 ? rows.value[0]?.id : ""));
const offers = computed(() => suggestions(snapshot.value, maker.value, single.value));
const rateForm = ref(draft()),
  withPrice = ref(false),
  pricePending = ref("");
watch(
  [single, maker, snapshot],
  () => {
    if (started.value) return;
    const proposal = suggested(offers.value);
    rateForm.value = draft(proposal);
    withPrice.value = !!proposal;
  },
  { immediate: true }
);
async function savePrice(model: string) {
  const next = parseDraft(rateForm.value);
  if (!next.success) return;
  pricePending.value = model;
  try {
    price.parse(
      await supply(props.base, signal, "/model-prices", {
        modelId: model,
        revision: 0,
        rates: next.data
      })
    );
    pricePending.value = "";
    emit("priced");
  } catch {
    // The separate definition is already durable. A retry cannot overwrite a confirmed price.
  }
}
const blocked = computed(
  () =>
    busy.value ||
    !!makerError.value ||
    !!raw.value.trim() ||
    !!conflicts.value.length ||
    (single.value && withPrice.value && !parseDraft(rateForm.value).success) ||
    !pending.value.length ||
    !!failure.value
);
function rowStatus(id: string, skip: boolean) {
  if (skip) {
    if (saved.value.has(id)) return "已保存";
    return verified.value.has(id) ? "已核对存在" : "已登记 · 跳过";
  }
  if (current.value === id) return saving.value ? "登记中" : "待核对";
  return started.value ? "未执行" : catalog.value.has(id) ? "确认厂商归属" : "待登记";
}
function leave() {
  return (
    !busy.value &&
    (complete.value ||
      (!raw.value.trim() && !pending.value.length && !conflicts.value.length) ||
      window.confirm("放弃未登记的模型？已保存的厂商和模型会保留。"))
  );
}
onBeforeRouteLeave((to) => to.name === "login" || leave());
onBeforeRouteUpdate(leave);
function close() {
  if (!leave()) return;
  if (complete.value) emit("done", maker.value);
  else emit("close");
}

async function save() {
  if (blocked.value) return;
  const write = definitionWriter(props.base, signal, transport);
  const todo = pending.value;
  started.value = true;
  saving.value = true;
  try {
    if (!registered.value) {
      current.value = "@maker";
      const next = await write(
        "model-providers",
        maker.value,
        { displayName: title.value },
        directory.value.revision,
        true
      );
      if (signal.aborted) return;
      if (next.modelProviders[maker.value]?.displayName !== title.value)
        throw new SupplyFailure("unknown");
      directory.value = next;
    }
    for (const row of todo) {
      if (signal.aborted) return;
      current.value = row.id;
      const next = await write(
        "actual-models",
        row.id,
        {
          modelProvider: maker.value,
          ...(directory.value.actualModels[row.id]?.displayName || row.name.trim()
            ? {
                displayName:
                  directory.value.actualModels[row.id]?.displayName || row.name.trim()
              }
            : {})
        },
        directory.value.revision,
        !Object.hasOwn(directory.value.actualModels, row.id),
        catalog.value.get(row.id)?.codingOnly
      );
      if (signal.aborted) return;
      if (next.actualModels[row.id]?.modelProvider !== maker.value)
        throw new SupplyFailure("unknown");
      directory.value = next;
      saved.value.add(row.id);
      if (single.value === row.id && withPrice.value) await savePrice(row.id);
    }
    complete.value = true;
    current.value = "";
  } catch (e) {
    failure.value =
      e instanceof SupplyFailure && e.code === "revision_conflict"
        ? "目录已更新，请重新核对后继续。"
        : "写入结果待核对，已暂停后续登记。";
  } finally {
    if (!signal.aborted && directory.value !== props.directory)
      emit("changed", directory.value);
    saving.value = false;
  }
}
async function recheck() {
  if (busy.value) return;
  checking.value = true;
  try {
    const next = directorySchema.parse(
      await supply(props.base, signal, "/definitions")
    );
    if (signal.aborted) return;
    directory.value = next;
    if (
      current.value &&
      next.actualModels[current.value]?.modelProvider === maker.value
    ) {
      // A matching readback confirms the identity even if a write receipt was lost.
      // Keep it separate from individually acknowledged saves.
      verified.value.add(current.value);
    }
    emit("changed", next);
    failure.value = "";
    current.value = "";
    complete.value =
      registered.value &&
      !makerError.value &&
      !pending.value.length &&
      !conflicts.value.length;
  } catch {
    failure.value = "暂时无法读取模型库，请稍后重新核对。";
  } finally {
    checking.value = false;
  }
}
</script>
<template>
  <ElDialog
    title="添加模型"
    class="xa-detail xa-form-dialog model-batch"
    width="min(680px,96vw)"
    top="min(5vh,44px)"
    :model-value="true"
    :close-on-click-modal="false"
    :before-close="close"
    :show-close="!busy"
  >
    <div class="llm editor batch-body">
      <section v-if="!started">
        <ModelPicker
          :compact="paste"
          :maker="selection"
          :directory="directory"
          :catalog="props.catalog"
          :selected="selectedIds"
          @choose="choose"
          @pick="pick"
        />
        <div v-if="selection === '@new'" class="custom-maker">
          <label
            >厂商名称<input
              v-model="customName"
              maxlength="128"
              placeholder="例如 OpenAI"
              @input="fillMaker"
          /></label>
          <label
            >厂商 ID<input
              v-model.trim="customId"
              maxlength="64"
              placeholder="字母、数字、短横线或下划线"
          /></label>
        </div>
        <small
          v-if="selection === '@new' && makerError && customName"
          class="issue"
          role="alert"
          >{{ makerError }}</small
        >
      </section>
      <section v-else class="result-head">
        <b
          >{{ title }}<template v-if="maker !== title"> · {{ maker }}</template></b
        >
        <span>{{
          registered
            ? "厂商已登记"
            : current === "@maker" && saving
              ? "正在登记厂商"
              : "厂商待核对"
        }}</span>
      </section>
      <section v-if="!started">
        <button v-if="!paste" type="button" class="llm-text" @click="paste = true">
          ＋ 粘贴 JSON 或模型 ID
        </button>
        <template v-else>
          <div class="line">
            <small
              >可粘贴 ID 列表或 JSON。粘贴 /v1/models 返回的 data
              清单前，请先选厂商并核对 ID。</small
            >
            <button
              type="button"
              class="llm-text"
              :disabled="!!raw.trim()"
              @click="
                raw = JSON.stringify(
                  {
                    modelProvider: maker || 'Lab',
                    models: ['model-a', 'model-b']
                  },
                  null,
                  2
                );
                pasteError = '';
              "
            >
              填入示例
            </button>
          </div>
          <div class="paste">
            <textarea
              v-model="raw"
              aria-label="批量粘贴模型 ID 或 JSON"
              rows="5"
              spellcheck="false"
              autocomplete="off"
              maxlength="65536"
              placeholder='{"modelProvider":"Lab","models":["model-a", "model-b"]}'
              @input="pasteError = ''"
              @keydown.ctrl.enter.prevent="include"
            />
            <button
              class="llm-button"
              type="button"
              :disabled="!raw.trim()"
              @click="include"
            >
              加入清单
            </button>
          </div>
          <button
            type="button"
            class="llm-text"
            @click="
              raw = '';
              pasteError = '';
              paste = false;
            "
          >
            取消粘贴
          </button>
          <small v-if="pasteError" role="alert" class="issue">{{ pasteError }}</small>
        </template>
        <small v-if="duplicates" role="status"
          >已忽略 {{ duplicates }} 个重复 ID。</small
        >
      </section>
      <section v-if="rows.length" class="review">
        <div class="line">
          <strong>{{ started ? "登记结果" : "登记清单" }} · {{ rows.length }}</strong>
          <button
            v-if="!started"
            type="button"
            class="llm-text"
            @click="
              selected.clear();
              duplicates = 0;
            "
          >
            清空清单
          </button>
        </div>
        <div
          v-for="row in rows"
          :key="row.id"
          class="model-item"
          :class="{ invalid: row.error, recorded: row.skip }"
        >
          <code>{{ row.id }}</code>
          <input
            v-if="!row.skip && !busy && !failure"
            :aria-label="row.id + ' 显示名称'"
            placeholder="显示名称（可选）"
            :value="row.name"
            maxlength="128"
            @input="selected.set(row.id, ($event.target as HTMLInputElement).value)"
          />
          <span v-else>{{
            row.skip ? directory.actualModels[row.id].displayName || "—" : row.name
          }}</span>
          <small>{{ row.error || rowStatus(row.id, !!row.skip) }}</small>
          <button
            v-if="!busy && !failure && !complete && (!row.skip || !started)"
            type="button"
            class="llm-text"
            :aria-label="'移除 ' + row.id"
            @click="selected.delete(row.id)"
          >
            移除
          </button>
        </div>
      </section>
      <section v-if="single && (pending.length || pricePending)" class="pricing-draft">
        <label v-if="!pricePending"
          ><input type="checkbox" v-model="withPrice" :disabled="busy" /> 保存此标准价格
          {{ offers.length ? "· 可用参考报价" : "" }}</label
        >
        <PriceFields
          v-if="withPrice"
          v-model="rateForm"
          :offers="offers"
          :date="snapshot?.date"
        />
        <p v-if="withPrice && !parseDraft(rateForm).success" role="alert">
          请填写有效的输入和输出单价。
        </p>
        <div v-if="pricePending && !busy" role="alert">
          模型已添加，价格尚未确认。可重试价格保存，或返回模型库核对。
          <button type="button" class="llm-text" @click="savePrice(pricePending)">
            仅重试价格保存
          </button>
        </div>
      </section>
      <p v-if="selection && !complete" class="notice">
        <template v-if="!registered && title">将同时登记厂商 {{ title }}。</template>
        登记后即可配置渠道。账号和用户组授权需要单独配置。
        <template v-if="personal"
          >确认后厂商归属将锁定，请核对已有 Key 的适用范围。</template
        >
      </p>
    </div>
    <template #footer>
      <p v-if="failure" role="alert">{{ failure }} 已保存项会保留。</p>
      <div class="detail-actions batch-actions">
        <div role="status">
          <template v-if="complete"
            >已完成 · 已保存 {{ saved.size }} 个模型<template
              v-if="rows.length > saved.size"
            >
              · 已有 {{ rows.length - saved.size }} 个</template
            ></template
          >
          <template v-else-if="busy || failure"
            >已保存 {{ saved.size }} 个模型 ·
            {{ checking ? "正在核对" : saving ? "正在登记" : "已暂停" }}</template
          >
          <template v-else-if="!selection">选择一个厂商，可同时添加多个型号</template>
          <template v-else-if="makerError">{{ makerError }}</template>
          <template v-else-if="raw.trim()">请先将内容加入清单</template>
          <template v-else-if="!rows.length">请选择型号或粘贴清单</template>
          <template v-else-if="rows.length && !pending.length && !conflicts.length"
            >清单中的模型均已登记</template
          >
          <template v-else-if="conflicts.length"
            >{{ conflicts.length }} 项冲突，请移除后继续</template
          >
          <template v-else
            >{{ title || "新厂商" }} · 待登记 {{ pending.length }} 个模型</template
          >
        </div>
        <button
          v-if="!complete"
          type="button"
          class="llm-text"
          :disabled="busy"
          @click="close"
        >
          取消
        </button>
        <button
          v-if="failure"
          type="button"
          class="solid-action"
          :disabled="busy"
          @click="recheck"
        >
          重新核对
        </button>
        <button v-else-if="complete" type="button" class="solid-action" @click="close">
          完成
        </button>
        <button
          v-else
          type="button"
          class="solid-action"
          :disabled="blocked"
          @click="save"
        >
          {{ saving ? "登记中…" : started ? "确认继续登记" : "确认登记" }}
        </button>
      </div>
    </template>
  </ElDialog>
</template>
<style scoped>
.batch-body,
section {
  display: grid;
  min-width: 0;
  gap: 10px;
  grid-template-columns: minmax(0, 1fr);
}
.batch-body {
  gap: 20px;
  gap: 14px;
  overflow-wrap: anywhere;
}
.line,
.result-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.line button,
.batch-actions,
.paste button {
  font-size: 13px;
}
.custom-maker {
  display: grid;
  gap: 10px;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 180px), 1fr));
}
small,
.notice,
.batch-actions [role="status"] {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.paste {
  display: flex;
  align-items: stretch;
  gap: 10px;
}
textarea {
  min-width: 0;
  flex: 1;
  resize: vertical;
  border: 1px solid var(--rv-border-strong);
  border-radius: 8px;
  color: var(--rv-text);
  padding: 9px 12px;
  background: var(--rv-surface);
  font: inherit;
}
textarea:focus {
  outline: 1px solid var(--rv-primary);
}
.model-item {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) minmax(90px, 0.55fr) 36px;
  align-items: center;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--rv-border);
  font-size: 13px;
}
.model-item code {
  overflow-wrap: anywhere;
}
.model-item small,
.model-item .llm-text {
  text-align: right;
  font-size: 12px;
}
.recorded small {
  color: var(--rv-success);
}
.issue,
.invalid small {
  color: var(--rv-warning);
}
.notice {
  margin: 0;
}
.batch-actions [role="status"] {
  margin-right: auto;
  text-align: left;
  font-size: 13px;
  overflow-wrap: anywhere;
  min-width: 0;
  flex: 1;
}
button:disabled {
  cursor: not-allowed;
  opacity: 0.65;
}
@media (max-width: 600px) {
  .model-item {
    grid-template-columns: minmax(0, 1fr) auto;
  }
  .model-item small {
    grid-row: 1;
    grid-column: 2;
  }
  .paste {
    flex-wrap: wrap;
  }
  .paste textarea {
    flex-basis: 100%;
  }
}
</style>
