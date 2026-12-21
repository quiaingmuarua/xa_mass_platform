<script setup lang="ts">
import { computed, inject, ref, onBeforeUnmount } from "vue";
import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { ElDrawer } from "element-plus";
import { Plus, Close } from "@element-plus/icons-vue";
import type { Directory } from "./definitions";
import { desktopChange, saveDesktop } from "./desktop";
import { validModel } from "./summary";
import { SupplyFailure } from "./managed";
import { demoKey } from "../preview/key";
import CopyValue from "../resources/CopyValue.vue";

const props = defineProps<{
  directory: Directory;
  base: string;
  channelId: string;
  personal: boolean;
  published?: string[];
}>();
const emit = defineEmits<{ saved: [value: Directory]; close: [] }>();
const demo = inject(demoKey, null),
  abort = new AbortController();
onBeforeUnmount(() => abort.abort());

// One revision per edit. The server replaces the maker's full, ordered map.
const snapshot = props.directory;
const channel = props.channelId ? snapshot.apiProviders[props.channelId] : undefined;
const options = new Map<string, string[]>();
if (!channel)
  for (const id of Object.keys(snapshot.modelProviders)) options.set(id, []);
for (const model of Object.keys(channel?.modelMapping ?? snapshot.actualModels)) {
  const id = snapshot.actualModels[model].modelProvider;
  if (!id) continue;
  const list = options.get(id) ?? [];
  list.push(model);
  options.set(id, list);
}
const maker = ref(""),
  enabled = ref(false),
  saving = ref(false),
  error = ref("");
const rows = ref<{ name: string; target: string; locked: boolean }[]>([]);
const editable = computed(() => rows.value.filter((r) => !r.locked));
const preserved = computed(() => rows.value.filter((r) => r.locked));
const original = computed(() => snapshot.desktopMappings?.[maker.value]);
const entries = computed(() => Object.entries(original.value?.models ?? {}));
const targets = computed(() => options.get(maker.value) ?? []);
const url = computed(() => props.base + "/desktop/" + maker.value);
// A new, empty suggestion alone does not require a discard confirmation.
const dirty = computed(
  () =>
    !!original.value?.enabled !== enabled.value ||
    rows.value.length < entries.value.length ||
    rows.value.some((row, i) => {
      const entry = entries.value[i];
      return entry ? row.name !== entry[0] || row.target !== entry[1] : !!row.name;
    })
);
const blank = computed(() => editable.value.some((row) => !row.name));
const issue = computed(() => {
  if (snapshot.revision !== props.directory.revision)
    return "定义已更新，请关闭后刷新再编辑。";
  if (enabled.value && !rows.value.length) return "启用前请添加至少一个映射。";
  if (rows.value.length > 100) return "每个厂商最多配置 100 个客户端请求名。";
  const names = new Set<string>();
  for (const r of rows.value) {
    if (!validModel(r.name) || (!r.locked && !targets.value.includes(r.target)))
      return "请填写有效的客户端请求名并选择实际模型。";
    if (names.has(r.name))
      return "同一厂商的客户端请求名不能重复，请同时核对保留的映射。";
    names.add(r.name);
  }
  return "";
});
const impact = computed(() =>
  desktopChange(
    snapshot,
    maker.value,
    Object.fromEntries(rows.value.map((r) => [r.name, r.target])),
    enabled.value,
    props.channelId
  )
);
const toggled = computed(() => enabled.value !== !!original.value?.enabled);

function open(id: string) {
  maker.value = id;
  enabled.value = !!original.value?.enabled;
  rows.value = entries.value.map(([name, target]) => ({
    name,
    target,
    locked: !targets.value.includes(target)
  }));
  error.value = "";
}
open(options.keys().next().value ?? "");
function add() {
  const target =
    targets.value.find((id) => !rows.value.some((r) => r.target === id)) ??
    targets.value[0];
  rows.value.push({ name: "", target, locked: false });
}
let saved = false;
function canLeave() {
  return (
    saved ||
    (!saving.value &&
      (!dirty.value ||
        window.confirm("放弃未保存的兼容入口修改？已保存的渠道会保留。")))
  );
}
onBeforeRouteUpdate(canLeave);
onBeforeRouteLeave((to) => to.name === "login" || canLeave());
function choose(event: Event) {
  const select = event.target as HTMLSelectElement;
  if (canLeave()) open(select.value);
  else select.value = maker.value;
}
async function save() {
  if (saving.value || issue.value || !dirty.value || !maker.value) return;
  const { delta, confirmChange, others } = impact.value;
  if (
    (confirmChange || (toggled.value && preserved.value.length)) &&
    !window.confirm(
      [
        "将修改 " + maker.value + " 的共享兼容入口。",
        ...delta,
        ...(others.length ? ["相关渠道还包括 " + others.join("、")] : []),
        ...(toggled.value && preserved.value.length
          ? ["入口开关同时影响保留的 " + preserved.value.length + " 个名称。"]
          : []),
        "后续请求可能改变模型及计费条件，请通知使用者新建会话。确认保存？"
      ].join("\n")
    )
  )
    return;
  saving.value = true;
  error.value = "";
  try {
    const next = await saveDesktop(
      props.base,
      abort.signal,
      demo,
      snapshot,
      impact.value
    );
    if (abort.signal.aborted) return;
    saved = true;
    emit("saved", next);
  } catch (e) {
    error.value =
      e instanceof SupplyFailure ? e.message : "未确认配置是否生效，请刷新核对。";
  } finally {
    saving.value = false;
  }
}
</script>
<template>
  <ElDrawer
    :model-value="true"
    class="xa-detail"
    size="min(660px,100%)"
    :title="channel ? '兼容入口 · ' + channel.displayName : '兼容入口设置'"
    :close-on-click-modal="false"
    :before-close="() => emit('close')"
  >
    <div class="llm editor desktop-form">
      <p v-if="!options.size" class="llm-empty">
        {{
          channel
            ? "此渠道没有已归属厂商的模型。"
            : "请先在「厂商与模型」中登记厂商和实际模型。"
        }}
      </p>
      <template v-else>
        <p v-if="!personal" class="llm-warning">
          当前部署使用平台登录凭据。可预先配置入口，启用个人 API Key 模式后才能使用。
        </p>
        <div class="maker-settings">
          <label
            >模型厂商
            <select
              :value="maker"
              aria-label="入口模型厂商"
              :disabled="saving"
              @change="choose"
            >
              <option v-for="id in options.keys()" :key="id" :value="id">
                {{ snapshot.modelProviders[id].displayName
                }}{{ snapshot.modelProviders[id].displayName === id ? "" : " · " + id }}
                ·
                {{
                  snapshot.desktopMappings?.[id]?.enabled
                    ? "已启用"
                    : snapshot.desktopMappings?.[id]
                      ? "已停用"
                      : "未配置"
                }}
              </option>
            </select>
          </label>
          <label class="choice"
            ><input
              v-model="enabled"
              type="checkbox"
              :disabled="saving"
            />启用厂商共享入口</label
          >
        </div>
        <div class="desktop-url">
          <code>{{ url }}</code
          ><CopyValue label="厂商入口" :value="url" />
        </div>
        <p>
          Claude Desktop 等客户端可使用此 Messages 兼容入口。个人 Key 决定实际渠道。{{
            channel ? "这里只编辑本渠道支持的模型。" : "这里可以维护该厂商的完整映射。"
          }}非 Claude 目标属实验性兼容。原生 Messages 仍使用目录 ID 或原有别名。
        </p>
        <div class="section-title">
          <b>客户端名称映射</b>
          <button
            type="button"
            class="llm-text"
            :disabled="saving || rows.length >= 100 || !targets.length"
            @click="add"
          >
            <Plus />新增映射
          </button>
        </div>
        <small v-if="!targets.length">请先登记此厂商的实际模型。</small>
        <small v-else-if="!editable.length"
          >还没有对应名称。添加映射后，客户端能否发现模型还取决于型号、版本和用户授权。</small
        >
        <div v-for="(row, i) in editable" :key="i" class="mapping-row">
          <label
            >客户端请求名
            <input
              v-model.trim="row.name"
              :disabled="saving"
              placeholder="客户端请求名称"
              maxlength="128"
            />
          </label>
          <label
            >实际模型
            <select v-model="row.target" :disabled="saving">
              <option v-for="target in targets" :key="target" :value="target">
                {{ target
                }}{{ published && !published.includes(target) ? " · 未上架" : "" }}
              </option>
            </select>
          </label>
          <button
            type="button"
            class="llm-text"
            :aria-label="'移除映射 ' + (i + 1)"
            :disabled="saving"
            @click="rows.splice(rows.indexOf(row), 1)"
          >
            <Close />
          </button>
          <button
            type="button"
            class="llm-text use-id"
            :disabled="saving || row.name === row.target"
            @click="row.name = row.target"
          >
            填入同名
          </button>
          <small v-if="channel"
            >上游请求模型 · {{ channel.modelMapping[row.target] }}</small
          >
        </div>
        <details v-if="preserved.length">
          <summary>保留本渠道未覆盖的 {{ preserved.length }} 个名称</summary>
          <p v-for="row in preserved" :key="row.name">
            {{ row.name }} → {{ row.target }}
          </p>
          <small
            >可在 API
            渠道页面的「兼容入口设置」中编辑。切换厂商入口开关同样影响这些名称。</small
          >
        </details>
        <div v-if="dirty" class="impact" role="status">
          <b>本次保存只更新 {{ maker }} 的共享入口</b>
          <p v-if="!enabled && rows.length">
            保存后入口将停用。需要发布名称时，请勾选「启用厂商共享入口」。
          </p>
          <p v-if="impact.others.length">
            {{ channel ? "其他相关渠道" : "相关渠道" }} · {{ impact.others.join("、") }}
          </p>
          <p v-if="toggled && preserved.length">
            开关也会影响保留的 {{ preserved.length }} 个名称。
          </p>
          <template v-if="impact.delta.length">
            <p v-for="line in impact.delta" :key="line">{{ line }}</p>
            <p v-if="impact.confirmChange">
              请告知使用者核对目标并新建会话。历史记录保持不变。
            </p>
          </template>
        </div>
      </template>
    </div>
    <template #footer>
      <p v-if="error || (issue && !blank)" role="alert">{{ error || issue }}</p>
      <small v-else-if="blank">填写客户端名称，或用「填入同名」复制实际模型 ID。</small>
      <div class="llm detail-actions desktop-actions">
        <button
          type="button"
          class="llm-button"
          :disabled="saving"
          @click="emit('close')"
        >
          {{ channel ? "返回渠道" : "取消" }}
        </button>
        <button
          type="button"
          class="solid-action"
          :disabled="!!issue || saving || !dirty || !maker"
          @click="save"
        >
          {{ saving ? "保存中…" : "保存共享入口" }}
        </button>
      </div>
    </template>
  </ElDrawer>
</template>
<style scoped>
.desktop-actions {
  flex-direction: row;
  gap: 10px;
  flex-wrap: wrap;
}
.desktop-actions button:disabled,
.desktop-form button:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.desktop-form {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 16px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.desktop-form p {
  margin: 0;
  font-size: 13px;
}
.desktop-form small,
.desktop-url {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.maker-settings,
.section-title,
.desktop-url,
.desktop-form button {
  display: flex;
  align-items: center;
  gap: 8px;
}
.maker-settings,
.section-title,
.desktop-url {
  justify-content: space-between;
}
.maker-settings {
  align-items: end;
  flex-wrap: wrap;
}
.maker-settings label:first-child {
  flex: 1 1 250px;
  min-width: 0;
}
.desktop-url code {
  overflow-wrap: anywhere;
}
.desktop-form svg {
  width: 16px;
}
.mapping-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) 24px;
  align-items: end;
  gap: 8px 12px;
  border-top: 1px solid var(--rv-border);
  padding-top: 12px;
}
.mapping-row small {
  grid-column: 2 / -1;
}
.mapping-row .use-id {
  justify-self: start;
  font-size: 12px;
}
.desktop-form details,
.impact {
  background: var(--rv-bg);
  border-radius: 8px;
  padding: 12px;
  font-size: 13px;
}
.desktop-form summary {
  cursor: pointer;
}
.impact p {
  margin-top: 4px;
}
@media (max-width: 520px) {
  .mapping-row {
    grid-template-columns: minmax(0, 1fr) auto;
  }
  .mapping-row label:first-child {
    grid-column: 1;
  }
  .mapping-row .use-id {
    grid-column: 2;
    grid-row: 1;
    min-height: 39px;
  }
  .mapping-row small {
    grid-column: 1/-1;
  }
}
</style>
