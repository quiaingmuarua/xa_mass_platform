<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef } from "vue";
import { ElDialog } from "element-plus";
import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { useWorkspaceApi } from "../shared/api";
import type { Model } from "../shared/observations";
import {
  modelLibrary,
  downloadJSON,
  directorySchema,
  type Directory
} from "./definitions";
import { SupplyFailure } from "./managed";
import { validId, validModel } from "./summary";
import { makers } from "./references";
import type { Pair } from "./onboarding";
import ModelPicker from "../reference/ModelPicker.vue";
import { useReference } from "../reference/catalog";
import {
  libraryPath,
  parseDocument,
  type Review,
  type ModelDocument
} from "../reference/library";
import { quickFill } from "./quickFill";

const props = defineProps<{
  base: string;
  directory: Directory;
  catalog: Model[];
  aliases: string[];
  personal: boolean;
  initial: { maker: string; json?: string };
}>();
const emit = defineEmits<{
  changed: [Directory];
  close: [];
  done: [maker: string];
}>();
const { supply, transport } = useWorkspaceApi();
const controller = new AbortController();
const { signal } = controller;
const library = modelLibrary(props.base, signal, transport);
onBeforeUnmount(() => controller.abort());
const directory = shallowRef(props.directory);
const known = computed(() => directory.value.modelProviders);
const catalog = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
const aliases = computed(() => new Set(props.aliases));
const paste = ref(false);
const json = ref(props.initial.json !== undefined);
const pasteError = ref("");
const selected = ref(new Map<string, string>());
const video = ref(false);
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
const busy = ref(false),
  complete = ref(false),
  failure = ref(""),
  recheckRequired = ref(false);
const review = shallowRef<Review>();
const proposal = shallowRef<ModelDocument>();
const started = computed(() => !!review.value || busy.value);
const raw = ref(props.initial.json ?? "");
const duplicates = ref(0);
const changed = computed(
  () => review.value?.changes.filter((c) => c.operation !== "unchanged") ?? []
);
const operations = { create: "新增", update: "更新", unchanged: "无变化" };
const summary = computed(() =>
  Object.entries(operations)
    .map(([op, label]) => [
      label,
      review.value?.changes.filter((c) => c.operation === op).length
    ])
    .filter(([, n]) => n)
    .map(([label, n]) => label + " " + n)
    .join(" · ")
);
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
  if (/^\s*\{/.test(raw.value) && /"schemaVersion"\s*:/.test(raw.value)) {
    if (selected.value.size) {
      pasteError.value = "请先清空登记清单，再导入完整文档。";
      return;
    }
    json.value = true;
    return;
  }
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
const blocked = computed(
  () =>
    busy.value ||
    recheckRequired.value ||
    (json.value
      ? !raw.value.trim()
      : !!makerError.value ||
        !!raw.value.trim() ||
        !!conflicts.value.length ||
        !pending.value.length)
);
function rowStatus(id: string, skip: boolean) {
  return skip ? "已登记 · 跳过" : catalog.value.has(id) ? "确认厂商归属" : "待登记";
}
function leave() {
  return (
    !busy.value &&
    (complete.value ||
      (raw.value === (props.initial.json ?? "") &&
        !pending.value.length &&
        !conflicts.value.length) ||
      window.confirm("放弃尚未确认的资料？"))
  );
}
onBeforeRouteLeave((to) => to.name === "login" || leave());
onBeforeRouteUpdate(leave);
function close() {
  if (!leave()) return;
  if (complete.value) emit("done", maker.value);
  else emit("close");
}

const example = {
  schemaVersion: 1,
  modelProviders: [{ id: "Lab", displayName: "Lab" }],
  models: [
    {
      id: "lab-v1",
      modelProvider: "Lab",
      displayName: "Lab V1",
      kind: "chat",
      profile: {
        inputModalities: ["text"],
        outputModalities: ["text"],
        specifications: { contextWindow: 32768 },
        capabilities: { toolCalling: true }
      }
    }
  ]
};
async function file(event: Event) {
  const input = event.target as HTMLInputElement;
  const selected = input.files?.[0];
  if (!selected) return;
  input.value = "";
  if (selected.size > 131072) {
    failure.value = "每批最多 128 KiB，请拆分后导入。";
    return;
  }
  busy.value = true;
  try {
    raw.value = await selected.text();
    failure.value = "";
  } catch {
    failure.value = "无法读取所选文件。";
  } finally {
    busy.value = false;
  }
}
async function schema() {
  busy.value = true;
  try {
    const data = await supply(props.base, signal, libraryPath + "/schema");
    if (signal.aborted) return;
    if (!data || typeof data !== "object" || !("$schema" in data)) throw new Error();
    downloadJSON("xa-llm-model-library.v1.schema.json", JSON.stringify(data, null, 2));
  } catch {
    failure.value = "读取格式定义失败，请重新加载。";
  } finally {
    busy.value = false;
  }
}
function draft(): ModelDocument {
  if (json.value) return parseDocument(raw.value);
  return {
    schemaVersion: 1,
    modelProviders: registered.value
      ? []
      : [{ id: maker.value, displayName: title.value }],
    models: pending.value.map(({ id, name }) => ({
      id,
      modelProvider: maker.value,
      displayName: name.trim() || id,
      kind: video.value ? "video" : "chat"
    }))
  };
}
function back() {
  review.value = undefined;
  proposal.value = undefined;
  failure.value = "";
}
async function check(reload = false) {
  if (busy.value || (!reload && blocked.value)) return;
  let document: ModelDocument;
  try {
    document = reload && proposal.value ? proposal.value : draft();
  } catch (e) {
    failure.value = e instanceof Error ? e.message : "请核对模型文档。";
    return;
  }
  if (!document.models.length && !document.modelProviders?.length) {
    failure.value = "请提供至少一个模型或厂商。";
    return;
  }
  failure.value = "";
  busy.value = true;
  proposal.value = document;
  try {
    if (reload) {
      const current = directorySchema.parse(
        await supply(props.base, signal, "/definitions")
      );
      if (signal.aborted) return;
      directory.value = current;
      emit("changed", current);
      review.value = undefined;
      recheckRequired.value = false;
    }
    const result = await library.review(directory.value, document);
    if (!json.value && result.changes.some((c) => c.operation === "update")) {
      // A quick registration never changes an existing definition, even after a conflicting create.
      back();
      failure.value = "部分型号已被其他人登记，请核对最新清单。";
      return;
    }
    review.value = result;
    if (!changed.value.length) complete.value = true;
  } catch (e) {
    recheckRequired.value =
      !!review.value || (e instanceof SupplyFailure && e.code === "revision_conflict");
    failure.value =
      e instanceof SupplyFailure
        ? (e.path ? e.path + " · " : "") + e.message
        : "无法核对模型资料，请检查后重试。";
  } finally {
    busy.value = false;
  }
}
async function save() {
  if (
    !proposal.value ||
    !review.value ||
    !changed.value.length ||
    complete.value ||
    busy.value ||
    recheckRequired.value
  )
    return;
  busy.value = true;
  try {
    const result = await library.apply(proposal.value, review.value);
    directory.value = result;
    complete.value = true;
    emit("changed", result);
  } catch (e) {
    failure.value =
      e instanceof SupplyFailure && e.code === "revision_conflict"
        ? "资料已更新，请重新核对。"
        : "保存结果未确认，请重新读取后核对。";
    recheckRequired.value = true;
  } finally {
    busy.value = false;
  }
}
function valueAt(object: unknown, field: string): string {
  const v = field
    .split(".")
    .reduce<unknown>(
      (obj, key) =>
        obj && typeof obj === "object" && Object.hasOwn(obj, key)
          ? (obj as Record<string, unknown>)[key]
          : undefined,
      object
    );
  return v == null ? "—" : Array.isArray(v) ? v.join("、") : String(v);
}

const changes = computed(() => {
  const d = directory.value;
  const proposed = new Map(proposal.value?.models.map((m) => [m.id, m]));
  const providers = new Map(proposal.value?.modelProviders?.map((m) => [m.id, m]));
  return (
    review.value?.changes.map(({ id, type, operation, fields }) => {
      const before = type === "model" ? d.actualModels[id] : d.modelProviders[id];
      const after = type === "model" ? proposed.get(id) : providers.get(id);
      const added = operation === "create";
      const title =
        added && after && "modelProvider" in after
          ? [
              after.displayName,
              after.modelProvider,
              after.kind === "video" ? "视频" : "对话"
            ].join(" · ")
          : added && after?.displayName !== id
            ? after?.displayName
            : undefined;
      const lines = fields
        .filter((f) => !added || f.startsWith("profile."))
        .map((field) => {
          const label = field.replace(/^profile\./, "");
          const next = valueAt(after, field);
          if (complete.value || added) return label + " · " + next;
          return label + " · " + valueAt(before, field) + " → " + next;
        });
      return { id, type, operation, title, lines };
    }) ?? []
  );
});
</script>
<template>
  <ElDialog
    :title="
      review ? (complete ? '核对结果' : '核对变更') : json ? '导入模型资料' : '添加模型'
    "
    class="xa-detail xa-form-dialog model-batch"
    width="min(680px,96vw)"
    top="min(5vh,44px)"
    :model-value="true"
    :close-on-click-modal="false"
    :before-close="close"
    :show-close="!busy"
  >
    <div class="llm editor batch-body">
      <section v-if="review">
        <div
          v-for="c in changes"
          :key="c.type + ':' + c.id"
          class="change"
          :class="c.operation"
        >
          <span>{{ operations[c.operation] }}</span>
          <div>
            <b>{{ c.type === "model" ? "模型" : "厂商" }} · {{ c.id }}</b>
            <small v-if="c.title">{{ c.title }}</small>
            <details v-if="c.lines.length > 3">
              <summary>{{ c.lines.length }} 项资料</summary>
              <small>{{ c.lines.join("\n") }}</small>
            </details>
            <small v-else-if="c.lines.length">{{ c.lines.join("\n") }}</small>
          </div>
        </div>
        <p v-if="!complete" class="notice">
          仅保存以上变更，渠道、调用权限和价格保持原样。
        </p>
      </section>
      <section v-else-if="json">
        <div class="line">
          <b>模型资料 · JSON v1</b>
          <div class="detail-actions">
            <button type="button" class="llm-text" :disabled="busy" @click="schema">
              下载 Schema
            </button>
            <button
              type="button"
              class="llm-text"
              :disabled="!!raw.trim() || busy"
              @click="
                raw = JSON.stringify(example, null, 2);
                failure = '';
              "
            >
              填入示例
            </button>
            <input
              ref="fileInput"
              type="file"
              hidden
              accept=".json,application/json"
              aria-label="选择 JSON 文件"
              @change="file"
            />
            <button
              type="button"
              class="llm-text"
              :disabled="busy"
              @click="($refs.fileInput as HTMLInputElement).click()"
            >
              选择文件
            </button>
          </div>
        </div>
        <textarea
          v-model="raw"
          spellcheck="false"
          autocomplete="off"
          class="document"
          aria-label="模型资料 JSON"
          placeholder="粘贴模型文档或选择 JSON 文件"
          :disabled="busy"
          @input="failure = ''"
          @keydown.ctrl.enter.prevent="check()"
        />
        <small
          >省略保留原值，null 清除本地资料。每批最多 100 个模型、100 个厂商，合计 128
          KiB。请勿填入凭据。</small
        >
      </section>
      <template v-else>
        <section>
          <label
            >模型类型<select v-model="video" aria-label="模型类型">
              <option :value="false">对话</option>
              <option :value="true">视频 · Seedance</option>
            </select></label
          >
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
        <section>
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
            <strong>登记清单 · {{ rows.length }}</strong>
            <button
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
              v-if="!row.skip && !busy"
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
              v-if="!busy"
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
          <template v-if="!registered && title">将同时登记厂商 {{ title }}。</template>
          登记后即可配置渠道。账号和用户组授权需要单独配置。
          <template v-if="personal"
            >确认后厂商归属将锁定，请核对已有 Key 的适用范围。</template
          >
        </p>
      </template>
    </div>
    <template #footer>
      <p v-if="failure" role="alert" class="issue">{{ failure }}</p>
      <div class="detail-actions batch-actions">
        <div role="status">
          <template v-if="complete">已完成 · {{ summary }}</template>
          <template v-else-if="review">{{ summary }}</template>
          <template v-else-if="json">确认后整批保存</template>
          <template v-else-if="!selection">选择一个厂商，可同时添加多个型号</template>
          <template v-else-if="makerError">{{ makerError }}</template>
          <template v-else-if="raw.trim()">请先将内容加入清单</template>
          <template v-else-if="!rows.length">请选择型号或粘贴清单</template>
          <template v-else-if="!pending.length && !conflicts.length"
            >清单中的模型均已登记</template
          >
          <template v-else-if="conflicts.length"
            >{{ conflicts.length }} 项冲突，请移除后继续</template
          >
          <template v-else>{{ title }} · 待登记 {{ pending.length }} 个模型</template>
        </div>
        <button
          v-if="!complete"
          type="button"
          class="llm-text"
          :disabled="busy"
          @click="review && !recheckRequired ? back() : close()"
        >
          {{ review && !recheckRequired ? "返回编辑" : "取消" }}
        </button>
        <button
          v-if="recheckRequired"
          type="button"
          class="solid-action"
          :disabled="busy"
          @click="check(true)"
        >
          重新核对
        </button>
        <button v-else-if="complete" type="button" class="solid-action" @click="close">
          完成
        </button>
        <button
          v-else-if="review"
          type="button"
          class="solid-action"
          :disabled="busy"
          @click="save"
        >
          {{ busy ? "保存中…" : json ? "确认导入" : "确认登记" }}
        </button>
        <button
          v-else
          type="button"
          class="solid-action"
          :disabled="blocked"
          @click="check()"
        >
          {{ busy ? "核对中…" : "核对变更" }}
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
  gap: 14px;
  overflow-wrap: anywhere;
}
.line {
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
.document {
  height: clamp(180px, 45vh, 450px);
  background: var(--rv-bg);
  font:
    13px/1.6 ui-monospace,
    monospace;
  tab-size: 2;
}
.change {
  display: flex;
  align-items: baseline;
  gap: 12px;
  padding: 10px 0;
  border-bottom: 1px solid var(--rv-border);
  font-size: 14px;
}
.change span {
  flex: none;
  color: var(--rv-text-secondary);
}
.change.create span {
  color: var(--rv-success);
}
.change.update span {
  color: var(--rv-primary);
}
.change summary {
  cursor: pointer;
  color: var(--rv-primary);
  font-size: 12px;
  margin-top: 6px;
}
.change small {
  display: block;
  white-space: pre-line;
  margin-top: 5px;
  line-height: 1.6;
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
