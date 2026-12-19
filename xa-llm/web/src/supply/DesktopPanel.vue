<script setup lang="ts">
import { computed, inject, ref, onBeforeUnmount } from "vue";
import { ElDrawer } from "element-plus";
import { Plus, Close } from "@element-plus/icons-vue";
import { directorySchema, type Directory } from "./definitions";
import { validModel } from "./summary";
import { supplyRequest, SupplyFailure } from "./managed";
import { demoKey } from "../preview/key";
import CopyValue from "../resources/CopyValue.vue";

const props = defineProps<{
  directory: Directory;
  base: string;
  published?: string[];
}>();
const emit = defineEmits<{ changed: [value: Directory] }>();
const demo = inject(demoKey, null),
  abort = new AbortController();
onBeforeUnmount(() => abort.abort());
const maker = ref(""),
  enabled = ref(false),
  revision = ref(-1),
  saving = ref(false),
  error = ref("");
const rows = ref<{ name: string; target: string }[]>([]);
const entries = (id: string) => props.directory.desktopMappings?.[id];
const targets = computed(() =>
  Object.keys(props.directory.actualModels).filter(
    (k) => props.directory.actualModels[k].modelProvider === maker.value
  )
);
const url = computed(() => props.base + "/desktop/" + maker.value);
const issue = computed(() => {
  if (revision.value !== props.directory.revision)
    return "定义已更新，请关闭后刷新再编辑。";
  if (enabled.value && !rows.value.length) return "启用前请添加至少一个映射。";
  const names = new Set<string>();
  for (const r of rows.value) {
    if (!validModel(r.name) || !targets.value.includes(r.target))
      return "请填写有效名称并选择同厂商的实际模型。";
    if (names.has(r.name)) return "同一厂商的兼容名称不能重复。";
    names.add(r.name);
  }
  return "";
});
const changes = computed(() => {
  const old = entries(maker.value);
  if (!old) return [];
  const next = new Map(rows.value.map((r) => [r.name, r.target]));
  const delta = Object.entries(old.models)
    .filter(([key, value]) => next.get(key) !== value)
    .map(([key, value]) => key + "  " + value + " → " + (next.get(key) || "移除"));
  if (old.enabled && !enabled.value)
    delta.unshift("停用 " + maker.value + " 的 Desktop 入口");
  return delta;
});
function open(id: string) {
  const old = entries(id);
  enabled.value = !!old?.enabled;
  revision.value = props.directory.revision;
  rows.value = Object.entries(old?.models ?? {}).map(([name, target]) => ({
    name,
    target
  }));
  error.value = "";
  maker.value = id;
}
async function save() {
  if (saving.value || issue.value) return;
  const confirmed = changes.value.length > 0;
  if (
    confirmed &&
    !window.confirm(
      changes.value.join("\n") +
        "\n后续请求可能改变模型及计费条件，旧对话中的工具结果或签名可能不再兼容。请通知使用者新建会话。确认保存？"
    )
  )
    return;
  const models = Object.fromEntries(rows.value.map((r) => [r.name, r.target]));
  saving.value = true;
  error.value = "";
  try {
    let next: Directory;
    if (import.meta.env.DEV && demo) {
      const desktopMappings = { ...props.directory.desktopMappings };
      if (rows.value.length)
        desktopMappings[maker.value] = { enabled: enabled.value, models };
      else delete desktopMappings[maker.value];
      next = directorySchema.parse({
        ...props.directory,
        desktopMappings,
        schemaVersion: 2,
        revision: revision.value + 1
      });
      demo.desktop(next);
    } else {
      next = directorySchema.parse(
        await supplyRequest(
          props.base,
          abort.signal,
          "/definitions/desktop/" + maker.value,
          {
            revision: revision.value,
            enabled: enabled.value,
            models,
            confirmChange: confirmed
          }
        )
      );
    }
    maker.value = "";
    emit("changed", next);
  } catch (e) {
    error.value =
      e instanceof SupplyFailure ? e.message : "未确认配置是否生效，请刷新核对。";
  } finally {
    saving.value = false;
  }
}
</script>
<template>
  <section class="desktop-admin">
    <p>
      按厂商分配客户端识别的模型名称。仅个人消费模式开放已启用的入口。非 Claude
      目标属于实验性兼容。
    </p>
    <div class="llm-panel table-wrap">
      <table>
        <thead>
          <tr>
            <th>模型厂商</th>
            <th>入口状态</th>
            <th>兼容名称</th>
            <th>已上架目标</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(info, id) in directory.modelProviders" :key="id">
            <td>
              <strong>{{ info.displayName }}</strong
              ><code>{{ id }}</code>
            </td>
            <td>
              <span :class="{ live: entries(id)?.enabled }">{{
                entries(id)?.enabled ? "已启用" : entries(id) ? "已停用" : "未配置"
              }}</span>
            </td>
            <td>{{ Object.keys(entries(id)?.models ?? {}).length }}</td>
            <td>
              {{
                published
                  ? new Set(
                      Object.values(entries(id)?.models ?? {}).filter((m) =>
                        published?.includes(m)
                      )
                    ).size
                  : "—"
              }}
            </td>
            <td>
              <button class="llm-button" :aria-label="'配置 ' + id" @click="open(id)">
                配置
              </button>
            </td>
          </tr>
        </tbody>
      </table>
      <p v-if="!Object.keys(directory.modelProviders).length" class="llm-empty">
        请先在全局定义中登记模型厂商和实际模型。
      </p>
    </div>
    <ElDrawer
      :model-value="!!maker"
      size="min(640px,100%)"
      :title="'配置 Desktop · ' + maker"
      :close-on-click-modal="false"
      @close="maker = ''"
    >
      <form class="mapping-form" @submit.prevent="save">
        <label><input v-model="enabled" type="checkbox" /> 启用厂商入口</label>
        <p>Gateway Base URL</p>
        <div>
          <code>{{ url }}</code
          ><CopyValue label="厂商入口" :value="url" />
        </div>
        <h3>兼容名称与实际模型</h3>
        <p>
          名称按下方顺序提供给客户端，是否显示取决于客户端版本。模型能力与计费取决于实际目标和所选渠道。
        </p>
        <div v-for="(row, index) in rows" :key="index" class="mapping-row">
          <label
            >客户端名称<input
              v-model.trim="row.name"
              placeholder="例如 claude-sonnet-5"
              maxlength="128"
          /></label>
          <label
            >实际模型<select v-model="row.target">
              <option value="">请选择模型</option>
              <option v-for="target in targets" :key="target" :value="target">
                {{ target
                }}{{ published && !published.includes(target) ? " · 未上架" : "" }}
              </option>
            </select></label
          >
          <button
            type="button"
            class="llm-button"
            :aria-label="'移除映射 ' + (index + 1)"
            @click="rows.splice(index, 1)"
          >
            <Close />
          </button>
        </div>
        <button
          type="button"
          class="llm-button"
          :disabled="rows.length >= 100 || !targets.length"
          @click="rows.push({ name: '', target: '' })"
        >
          <Plus />新增映射
        </button>
        <p v-if="!targets.length">请先登记该厂商的实际模型。</p>
        <div v-if="changes.length" class="llm-warning">
          变更影响
          <p v-for="line in changes" :key="line">{{ line }}</p>
          请告知使用者核对目标并新建会话。历史记录保持不变。
        </div>
        <p v-if="error || issue" role="alert">{{ error || issue }}</p>
        <footer>
          <button type="button" class="llm-button" @click="maker = ''">取消</button
          ><button
            class="solid-action"
            :disabled="!!issue || saving || (!entries(maker) && !rows.length)"
          >
            检查并保存
          </button>
        </footer>
      </form>
    </ElDrawer>
  </section>
</template>
<style scoped>
.desktop-admin {
  min-width: 0;
}
.desktop-admin p,
.mapping-form p {
  color: var(--rv-text-secondary);
  line-height: 1.65;
}
.table-wrap {
  overflow: auto;
}
table {
  width: 100%;
  min-width: 530px;
  text-align: left;
  border-collapse: collapse;
}
td,
th {
  padding: 14px 18px;
  border-bottom: 1px solid var(--rv-border);
}
th,
td code {
  color: var(--rv-text-secondary);
  font-size: 13px;
}
td code {
  display: block;
  max-width: 240px;
  overflow-wrap: anywhere;
  margin-top: 4px;
}
.live {
  color: var(--el-color-primary);
}
.mapping-form {
  display: grid;
  gap: 16px;
  color: var(--rv-text);
  overflow-wrap: anywhere;
}
.mapping-form p,
.mapping-form h3 {
  margin: 0;
}
.mapping-form h3 {
  margin-top: 10px;
}
.mapping-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto;
  gap: 10px;
  align-items: end;
}
.mapping-row label {
  display: grid;
  gap: 8px;
  min-width: 0;
}
.mapping-row input,
.mapping-row select {
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  background: var(--rv-surface);
  padding: 9px;
  color: inherit;
  min-width: 0;
  max-width: 100%;
}
.mapping-form footer {
  display: flex;
  gap: 12px;
  justify-content: flex-end;
  margin-top: 18px;
}
.mapping-form svg {
  width: 16px;
}
.mapping-form > button {
  justify-self: start;
}
@media (max-width: 520px) {
  .mapping-row {
    grid-template-columns: minmax(0, 1fr) auto;
  }
  .mapping-row label:first-child {
    grid-column: 1/-1;
  }
}
</style>
