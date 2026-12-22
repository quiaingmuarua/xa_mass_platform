<script setup lang="ts">
import { computed, inject, onBeforeUnmount, ref, shallowRef } from "vue";
import { ElDialog } from "element-plus";
import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { demoKey } from "../preview/key";
import type { Model } from "../shared/observations";
import { definitionWriter, directorySchema, type Directory } from "./definitions";
import { supplyRequest, SupplyFailure } from "./managed";
import { validId, validModel } from "./summary";
import { makers, presets, resolveReference } from "./references";

const props = defineProps<{
  base: string;
  directory: Directory;
  catalog: Model[];
  aliases: string[];
  personal: boolean;
  initial: { maker: string; model?: string; items?: [string, string][] };
}>();
const emit = defineEmits<{ changed: [Directory]; close: []; done: [maker: string] }>();
const demo = inject(demoKey, null);
const controller = new AbortController();
const { signal } = controller;
onBeforeUnmount(() => controller.abort());
const directory = shallowRef(props.directory);
const known = computed(() => directory.value.modelProviders);
const catalog = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
const aliases = computed(() => new Set(props.aliases));
const options = computed(() => {
  const choices = new Map(
    Object.entries(known.value).map(([id, m]) => [
      id,
      { name: m.displayName, terms: [id, m.displayName] }
    ])
  );
  if (
    props.initial.maker &&
    !choices.has(props.initial.maker) &&
    !Object.hasOwn(makers, props.initial.maker)
  )
    choices.set(props.initial.maker, {
      name: props.initial.maker,
      terms: [props.initial.maker]
    });
  for (const [id, item] of Object.entries(makers)) {
    const option = choices.get(id) ?? { name: item.name, terms: [id, item.name] };
    option.terms.push(...item.aliases);
    choices.set(id, option);
  }
  for (const model of props.catalog) {
    const maker = model.modelProvider;
    if (maker && !choices.has(maker))
      choices.set(maker, { name: maker, terms: [maker] });
  }
  return choices;
});
const search = ref("");
const visible = computed(() =>
  [...options.value].filter(
    ([id, o]) =>
      id === selection.value ||
      o.terms.some((t) => t.toLowerCase().includes(search.value.trim().toLowerCase()))
  )
);
const selection = ref(props.initial.maker);
const customName = ref(""),
  customId = ref("");
const maker = computed(() =>
  selection.value === "@new" ? customId.value.trim() : selection.value
);
const title = computed(() =>
  selection.value === "@new"
    ? customName.value.trim()
    : (options.value.get(selection.value)?.name ?? selection.value)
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
type Candidate = { id: string; name: string; reason?: string; coding: boolean };
const suggestions = computed(() => {
  const result = new Map<string, Candidate>();
  for (const service of presets) {
    for (const item of service.models) {
      if (item.maker !== maker.value) continue;
      const row = resolveReference(
        item,
        directory.value.actualModels,
        props.catalog,
        service.coding
      );
      result.set(row.actual, {
        id: row.actual,
        name: item.name,
        coding: service.coding,
        reason: row.conflict
      });
    }
  }
  for (const m of props.catalog) {
    if (!maker.value || m.modelProvider !== maker.value || result.has(m.modelId))
      continue;
    result.set(m.modelId, {
      id: m.modelId,
      name: directory.value.actualModels[m.modelId]?.displayName || m.modelId,
      coding: m.codingOnly
    });
  }
  return result;
});
const selected = ref(new Map<string, string>(props.initial.items));
if (props.initial.model) selected.value.set(props.initial.model, "");
const raw = ref("");
const duplicates = ref(0);
const started = ref(false),
  saving = ref(false),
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
    (selected.value.size || raw.value.trim()) &&
    !window.confirm("切换厂商会清空当前待登记清单，继续？")
  )
    return;
  if (selection.value) {
    selected.value.clear();
    raw.value = "";
    duplicates.value = 0;
  }
  selection.value = id;
  search.value = "";
}
function toggle(item: Candidate) {
  if (selected.value.has(item.id)) selected.value.delete(item.id);
  else selected.value.set(item.id, item.name === item.id ? "" : item.name);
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
  const items = raw.value
    .trim()
    .split(/[\s,，;；]+/u)
    .filter(Boolean);
  duplicates.value = 0;
  for (const id of items) {
    if (selected.value.has(id)) {
      duplicates.value++;
      continue;
    }
    const item = suggestions.value.get(id);
    selected.value.set(id, item && !item.reason && item.name !== id ? item.name : "");
  }
  raw.value = "";
}
function status(id: string) {
  if (!validModel(id)) return { error: "ID 格式不正确" };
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
const candidates = computed(() =>
  [...suggestions.value.values()].map((item) => {
    const checked = status(item.id);
    return { ...item, reason: checked.skip ? "已登记" : checked.error || item.reason };
  })
);
const available = computed(() => candidates.value.filter((c) => !c.reason));
const all = computed(
  () =>
    available.value.length > 0 && available.value.every((c) => selected.value.has(c.id))
);
function toggleAll() {
  const remove = all.value;
  for (const c of available.value) if (selected.value.has(c.id) === remove) toggle(c);
}
const rows = computed(() =>
  [...selected.value].map(([id, name]) => ({ id, name, ...status(id) }))
);
const pending = computed(() => rows.value.filter((r) => !r.skip && !r.error));
const conflicts = computed(() => rows.value.filter((r) => r.error));
const blocked = computed(
  () =>
    busy.value ||
    !!makerError.value ||
    !!raw.value.trim() ||
    !!conflicts.value.length ||
    !pending.value.length ||
    !!failure.value
);
function rowStatus(id: string, skip: boolean) {
  if (skip) {
    if (saved.value.has(id)) return "已保存";
    return verified.value.has(id) ? "已核对存在" : "已登记 · 跳过";
  }
  if (current.value === id) return saving.value ? "登记中" : "待核对";
  return started.value
    ? "未执行"
    : catalog.value.has(id)
      ? "已上架 · 确认归属"
      : "待登记";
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
  const write = definitionWriter(props.base, signal, demo);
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
        suggestions.value.get(row.id)?.coding
      );
      if (signal.aborted) return;
      if (next.actualModels[row.id]?.modelProvider !== maker.value)
        throw new SupplyFailure("unknown");
      directory.value = next;
      saved.value.add(row.id);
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
    const next =
      demo?.data.value.directory ??
      directorySchema.parse(await supplyRequest(props.base, signal, "/definitions"));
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
    width="min(840px, 96vw)"
    top="min(5vh,44px)"
    :model-value="true"
    :close-on-click-modal="false"
    :before-close="close"
    :show-close="!busy"
  >
    <div class="llm editor batch-body">
      <section v-if="!started">
        <div class="line">
          <strong>模型厂商</strong>
          <input
            v-if="options.size > 6"
            v-model="search"
            class="search"
            type="search"
            aria-label="搜索厂商"
            placeholder="搜索厂商"
          />
        </div>
        <div class="makers" role="group" aria-label="选择模型厂商">
          <button
            v-for="[id, option] in visible"
            :key="id"
            type="button"
            :value="id"
            :aria-pressed="selection === id"
            @click="choose(id)"
          >
            <b>{{ option.name }}</b>
            <small>{{
              Object.hasOwn(known, id) ? (option.name === id ? "已登记" : id) : "待登记"
            }}</small>
          </button>
          <button
            type="button"
            class="custom"
            :aria-pressed="selection === '@new'"
            @click="choose('@new')"
          >
            ＋ 其他厂商
          </button>
        </div>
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
      <template v-if="selection && !started">
        <section v-if="candidates.length && !initial.items">
          <div class="line">
            <strong>常用型号</strong>
            <button
              v-if="available.length"
              type="button"
              class="llm-text"
              @click="toggleAll"
            >
              {{ all ? "取消全选" : "全选可添加型号" }}
            </button>
          </div>
          <div class="models" role="group" aria-label="常用型号">
            <button
              v-for="item in candidates"
              :key="item.id"
              type="button"
              :disabled="!!item.reason"
              :aria-pressed="selected.has(item.id)"
              @click="toggle(item)"
            >
              <b>{{ item.name }}</b>
              <small>{{
                item.reason || (item.coding ? "仅编码参考 · " : "") + item.id
              }}</small>
            </button>
          </div>
        </section>
        <section>
          <div class="line">
            <strong>自定义模型 ID</strong><small>可批量粘贴，换行或逗号分隔</small>
          </div>
          <div class="paste">
            <textarea
              v-model="raw"
              aria-label="批量粘贴模型 ID"
              rows="2"
              placeholder="model-a, model-b, organization/model-c"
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
          <small v-if="duplicates" role="status"
            >本次已忽略 {{ duplicates }} 个重复 ID。</small
          >
          <small v-if="raw.includes('/') || rows.some((r) => r.id.includes('/'))"
            >命名空间可以保留。渠道专用名称请填入渠道的上游映射。</small
          >
        </section>
      </template>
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
      <p v-if="selection && !complete" class="notice">
        <template v-if="!registered">先登记厂商，再逐个登记所选模型。</template>
        已登记的模型会跳过。{{
          demo
            ? "模拟目录默认启用新模型，供给和渠道授权需另行配置。"
            : "此操作不会上架模型、增加供给或更改授权。"
        }}<template v-if="personal"
          >厂商归属将锁定，请核对已有个人 Key 的适用范围。</template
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
          <template v-else-if="raw.trim()">请先将输入的 ID 加入清单</template>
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
  line-height: 1.45;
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
.xa-detail .editor .line .search {
  width: min(200px, 100%);
  font-size: 13px;
  padding-block: 6px;
  min-height: 32px;
}
.makers,
.models,
.custom-maker {
  display: grid;
  gap: 8px;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 155px), 1fr));
}
.makers,
.models {
  max-height: 215px;
  overflow: auto;
  padding: 2px;
  margin: -2px;
}
.makers button,
.models button {
  display: grid;
  text-align: left;
  position: relative;
  color: var(--rv-text);
  gap: 3px;
  padding: 11px 14px;
  border: 1px solid var(--rv-border);
  background: var(--rv-surface);
  border-radius: 10px;
  cursor: pointer;
  font: inherit;
  align-content: center;
  min-width: 0;
  overflow-wrap: anywhere;
}
.models {
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 208px), 1fr));
}
.makers .custom {
  color: var(--rv-primary);
  border-style: dashed;
  text-align: center;
}
.makers b,
.models b {
  font-weight: 550;
  padding-right: 13px;
}
.makers button:hover,
.models button:enabled:hover {
  border-color: var(--rv-primary);
}
.models button:disabled {
  background: var(--rv-bg);
  cursor: not-allowed;
  color: var(--rv-text-secondary);
}
button[aria-pressed="true"] {
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
}
button[aria-pressed="true"]::after {
  content: "✓";
  position: absolute;
  top: 10px;
  right: 10px;
  font-weight: 600;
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
  .makers,
  .models {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .makers button,
  .models button {
    padding: 9px;
  }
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
