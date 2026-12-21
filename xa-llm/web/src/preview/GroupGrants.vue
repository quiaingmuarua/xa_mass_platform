<script setup lang="ts">
import { computed, inject, onMounted, ref, shallowRef } from "vue";
import { coversService, type GroupStart } from "../consumption/groups";
import type { Choices, KeySeed } from "../consumption/keys";
import { ElDialog } from "element-plus";
import { demoKey } from "./key";

const demo = inject(demoKey)!;
const props = defineProps<{ start?: GroupStart }>();
const emit = defineEmits<{ saved: []; consumed: []; issue: [seed: KeySeed] }>();
const start = props.start;
const requested = demo.keyGroups.find((g) => g.id === start?.group && g.enabled);
const user = ref(
  demo.groupUsers.find((u) => u.id === start?.user) ?? demo.groupUsers[0]
);
const service = start?.service;
let version = demo.groups.version;
const search = ref("");
onMounted(() => emit("consumed"));
const original = shallowRef(demo.grantsFor(user.value.id));
const draft = ref([...(original.value.groups ?? [])]);
const direct = ref([...original.value.channels]);
const dropped = computed(() =>
  original.value.channels.filter((id) => !direct.value.includes(id))
);
const review = ref(false);
function suggest() {
  if (requested && !draft.value.includes(requested.id)) draft.value.push(requested.id);
}
if (start?.user) suggest();
const canIssue = computed(() => {
  if (!service || user.value.id !== "1000" || dirty.value) return false;
  const models = demo.choicesFor(user.value.id, original.value)[service.channel]
    ?.models;
  return !!models && service.models.some((model) => Object.hasOwn(models, model));
});
const message = ref("");
const groups = computed(() =>
  demo.keyGroups.map((group) => {
    const choices = demo.choicesFor(user.value.id, {
      revision: 0,
      groups: [group.id],
      channels: []
    });
    return {
      ...group,
      suggested:
        requested?.id === group.id ||
        (!!service && coversService(group, service, demo.data.value.directory)),
      makers: Object.keys(group.assignments),
      count: Object.values(choices).reduce(
        (sum, c) => sum + Object.keys(c.models).length,
        0
      )
    };
  })
);
const added = computed(() =>
  groups.value.filter(
    (g) => draft.value.includes(g.id) && !original.value.groups?.includes(g.id)
  )
);
const removed = computed(() =>
  groups.value.filter(
    (g) => !draft.value.includes(g.id) && original.value.groups?.includes(g.id)
  )
);
const dirty = computed(
  () => !!(added.value.length || removed.value.length || dropped.value.length)
);
const shown = computed(() =>
  groups.value
    .filter((g) =>
      [g.name, ...g.makers]
        .join(" ")
        .toLowerCase()
        .includes(search.value.trim().toLowerCase())
    )
    .sort((a, b) => Number(b.suggested) - Number(a.suggested))
);

function pairs(choices: Choices) {
  const rows = new Map<
    string,
    { maker: string; channel: string; label: string; models: string[] }
  >();
  for (const [channel, choice] of Object.entries(choices)) {
    for (const [model, maker] of Object.entries(choice.models)) {
      const key = maker + "/" + channel;
      if (!rows.has(key))
        rows.set(key, { maker, channel, label: choice.displayName, models: [] });
      rows.get(key)!.models.push(model);
    }
  }
  return rows;
}
const previous = computed(() => pairs(demo.choicesFor(user.value.id, original.value)));
const active = computed(() =>
  pairs(
    demo.choicesFor(user.value.id, {
      ...original.value,
      groups: draft.value,
      channels: direct.value
    })
  )
);
const rows = computed(() =>
  [...new Map([...active.value, ...previous.value])]
    .map(([id, row]) => ({
      ...row,
      id,
      sources: groups.value
        .filter(
          (g) =>
            g.enabled &&
            (active.value.has(id) ? draft.value : original.value.groups)?.includes(
              g.id
            ) &&
            g.assignments[row.maker] === row.channel
        )
        .map((g) => g.name),
      state: !active.value.has(id)
        ? "removed"
        : !previous.value.has(id)
          ? "added"
          : "kept"
    }))
    .sort((a, b) => a.maker.localeCompare(b.maker))
);
const modelCount = computed(
  () => new Set([...active.value.values()].flatMap((r) => r.models)).size
);
function restore() {
  version = demo.groups.version;
  original.value = demo.grantsFor(user.value.id);
  direct.value = [...original.value.channels];
  draft.value = [...(original.value.groups ?? [])];
  message.value = "";
}
function choose(next: typeof user.value) {
  if (next.id === user.value.id) return;
  if (dirty.value && !window.confirm("放弃当前用户尚未保存的授权变更？")) return;
  user.value = next;
  restore();
  search.value = "";
  if (!start?.user) suggest();
}
function save() {
  review.value = false;
  try {
    demo.saveGroups(
      user.value.id,
      original.value.revision,
      draft.value,
      direct.value,
      version
    );
    restore();
    emit("saved");
    message.value = user.value.name + "的分组授权已保存";
  } catch {
    restore();
    message.value = "授权状态已变化，已重新读取。请核对后再保存。";
  }
}
</script>
<template>
  <section class="grants">
    <header>
      <h2>用户授权</h2>
      <p>同一用户可以加入多个分组。每把个人 Key 为每个厂商选择一个渠道。</p>
    </header>
    <div class="people" role="group" aria-label="选择演示用户">
      <button
        v-for="person in demo.groupUsers"
        :key="person.id"
        type="button"
        :aria-pressed="user.id === person.id"
        @click="choose(person)"
      >
        {{ person.name }} <small>{{ person.id }}</small>
      </button>
    </div>
    <p v-if="requested" class="hint">
      目标分组 · {{ requested.name }}。{{
        draft.includes(requested.id)
          ? original.groups?.includes(requested.id)
            ? "当前用户已获授权。"
            : "请核对完整范围后保存。"
          : "勾选分组可加入本次授权。"
      }}
    </p>
    <p v-else-if="service" class="hint">
      目标渠道 ·
      {{
        demo.data.value.directory.apiProviders[service.channel]?.displayName
      }}。请核对推荐分组的完整范围。
    </p>
    <div class="grant-layout">
      <section class="llm-panel options">
        <header>
          <h3>
            模型分组 <small>已选 {{ draft.length }} / {{ groups.length }}</small>
          </h3>
          <button
            type="button"
            class="llm-text"
            :disabled="!draft.length"
            @click="
              draft = [];
              message = '';
            "
          >
            清空选择
          </button>
        </header>
        <input
          v-if="groups.length > 6"
          v-model="search"
          type="search"
          class="search"
          aria-label="查找分组"
          placeholder="搜索分组或厂商"
        />
        <p v-if="!shown.length">没有匹配的分组</p>
        <label
          v-for="g in shown"
          :key="g.id"
          :class="{ selected: draft.includes(g.id) }"
        >
          <input
            v-model="draft"
            type="checkbox"
            :value="g.id"
            :disabled="!g.enabled && !original.groups?.includes(g.id)"
            :aria-label="g.name"
            @change="message = ''"
          />
          <span>
            <strong>{{ g.name }}</strong>
            <small v-if="g.suggested">目标分组</small>
            <small>{{ g.makers.join(" · ") }}</small>
          </span>
          <small>{{
            !g.enabled ? "已停用" : g.count ? g.count + " 个模型" : "暂无可用模型"
          }}</small>
        </label>
        <details v-if="original.channels.length" class="legacy">
          <summary>历史直接授权 · {{ original.channels.length }} 个渠道</summary>
          <p>取消勾选可永久移除旧直授。分组提供的相同资格仍然保留。</p>
          <label v-for="id in original.channels" :key="id">
            <input
              v-model="direct"
              type="checkbox"
              :value="id"
              @change="message = ''"
            />
            {{ demo.data.value.directory.apiProviders[id]?.displayName || id }}
          </label>
        </details>
      </section>
      <section class="llm-panel impact">
        <header>
          <h3>{{ user.name }} · 授权预览</h3>
          <small>{{ modelCount }} 个模型</small>
        </header>
        <p>按厂商和渠道合并。展开可查看授权来源及模型。</p>
        <p v-if="direct.length" class="extra">
          保留单独授权的渠道 · {{ direct.join("、") }}
        </p>
        <p v-if="!active.size" class="empty">
          未选择可用渠道，个人 Key 暂时无法调用模型。
        </p>
        <details v-for="row in rows" :key="row.id" :class="row.state">
          <summary>
            <span>{{ row.maker }} <span class="arrow">→</span> {{ row.label }}</span>
            <small v-if="row.state === 'added'">新增</small>
            <small v-else-if="row.state === 'removed'">移除</small>
            <small v-else-if="dirty">保留</small>
            <small v-else>{{
              row.sources.length > 1
                ? row.sources.length + " 组共享"
                : row.models.length + " 个模型"
            }}</small>
          </summary>
          <div class="evidence">
            <span>渠道 ID · {{ row.channel }}</span>
            <span v-if="row.sources.length"
              >{{ row.state === "removed" ? "原授权来自" : "来自" }}
              {{ row.sources.join("、") }}</span
            >
            <span v-if="direct.includes(row.channel)">单独授权</span>
            <code>{{ row.models.join(" · ") }}</code>
          </div>
        </details>
      </section>
    </div>
    <footer class="llm-panel">
      <span role="status">
        <template v-if="dirty"
          >新增 {{ added.length }} 组 · 移除 {{ removed.length }} 组<template
            v-if="dropped.length"
          >
            · 撤销 {{ dropped.length }} 项直授</template
          ></template
        >
        <template v-else>{{ message || "仅在当前预览中生效" }}</template>
      </span>
      <button
        v-if="canIssue && service"
        type="button"
        class="solid-action"
        @click="emit('issue', service)"
      >
        为此服务创建个人 Key
      </button>
      <button type="button" class="llm-button" :disabled="!dirty" @click="restore">
        还原
      </button>
      <button
        type="button"
        class="solid-action"
        :disabled="!dirty"
        @click="review = true"
      >
        保存授权
      </button>
    </footer>
    <ElDialog
      v-model="review"
      title="确认分组授权"
      width="min(440px,94vw)"
      :close-on-click-modal="false"
      destroy-on-close
    >
      <div class="review">
        <strong>{{ user.name }} · {{ user.id }}</strong>
        <p v-if="added.length">新增 · {{ added.map((g) => g.name).join("、") }}</p>
        <p v-if="removed.length">移除 · {{ removed.map((g) => g.name).join("、") }}</p>
        <p v-if="dropped.length">明确撤销历史直授 · {{ dropped.join("、") }}</p>
        <p v-if="!active.size">保存后，当前用户的个人 Key 将无法调用任何模型。</p>
        <p>
          已有 Key
          的分配保持不变。失去授权的渠道将停止接受新请求，恢复授权后原分配可再次使用。
        </p>
      </div>
      <template #footer>
        <button type="button" class="llm-button" @click="review = false">取消</button>
        <button type="button" class="solid-action" @click="save">确认保存</button>
      </template>
    </ElDialog>
  </section>
</template>
<style scoped>
.hint,
.legacy {
  padding: 10px;
  background: var(--rv-bg);
  border-radius: 8px;
}
.legacy {
  margin-top: 12px;
}
.legacy summary {
  cursor: pointer;
}
.search {
  width: 100%;
  min-width: 0;
  box-sizing: border-box;
  background: var(--rv-bg);
  padding: 8px 10px;
  color: inherit;
  border-radius: 8px;
  border: 1px solid var(--rv-border);
  margin-top: 10px;
}
.options label:has(input:disabled) {
  opacity: 0.55;
  cursor: not-allowed;
}
.grants {
  max-width: 1120px;
  display: grid;
  gap: 16px;
  font-size: 14px;
  overflow-wrap: anywhere;
}
.grants h2,
.grants h3,
.grants p {
  margin: 0;
}
.grants h2 {
  font-size: 20px;
}
.grants h3 {
  font-size: 16px;
}
.grants p,
.grants small,
.arrow,
.evidence,
footer span {
  color: var(--rv-text-secondary);
  font-weight: 400;
  font-size: 13px;
  line-height: 1.6;
}
.grants p {
  margin-top: 6px;
}
.people,
footer,
.grant-layout header,
.options label {
  display: flex;
  align-items: center;
  gap: 10px;
}
.people {
  flex-wrap: wrap;
}
.people button {
  border: 1px solid var(--rv-border);
  border-radius: 9px;
  color: var(--rv-text);
  background: var(--rv-surface);
  padding: 10px 14px;
  cursor: pointer;
  font: inherit;
}
.people button[aria-pressed="true"],
.options label.selected {
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
  color: var(--rv-primary);
}
.people small,
.options h3 small {
  margin-left: 6px;
}
.grant-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}
.grant-layout section {
  padding: 18px;
}
.grant-layout header {
  justify-content: space-between;
}
.options label {
  margin-top: 10px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--rv-border);
  cursor: pointer;
}
.options label:hover,
.people button:hover {
  border-color: var(--rv-primary);
}
.options input {
  width: 16px;
  height: 16px;
  margin: 0;
  flex: none;
  accent-color: var(--rv-primary);
}
.options label span,
footer span {
  flex: 1;
  min-width: 0;
}
.options label span small {
  display: block;
}
.impact details {
  border-top: 1px solid var(--rv-border);
}
.impact details:first-of-type {
  margin-top: 14px;
}
.impact summary {
  cursor: pointer;
  padding: 13px 0;
}
.impact summary small {
  float: right;
  margin-left: 6px;
}
.impact .removed summary,
.impact .removed small {
  color: var(--el-color-danger);
}
.impact .added small {
  color: var(--rv-success);
}
.evidence {
  display: grid;
  gap: 4px;
  padding: 0 10px 12px 16px;
}
.extra,
.empty,
.review p {
  padding: 10px;
  border-radius: 8px;
  background: var(--rv-bg);
}
footer {
  position: sticky;
  bottom: 0;
  padding: 12px 16px;
  z-index: 1;
}
.grants button:disabled {
  cursor: default;
  opacity: 0.5;
}
@media (max-width: 970px) {
  .grant-layout {
    grid-template-columns: minmax(0, 1fr);
  }
  .grant-layout section {
    padding: 14px;
  }
  .people button {
    padding: 8px 10px;
  }
  footer {
    flex-wrap: wrap;
  }
}
</style>
