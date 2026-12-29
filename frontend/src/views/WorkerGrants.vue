<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { ElDialog } from "element-plus";
import { consoleIdentity as identity } from "@/console-identity";
import { roles } from "@/access-policy";
import type { ConsoleUser } from "@/development-users";

const props = defineProps<{ initialUser?: string }>();
const openGroups = ref<readonly string[]>([]);
const filter = ref("");
const search = ref("");
const loading = ref(true);
const saving = ref(false);
const ready = ref(false);
const error = ref("");
const notice = ref("");
const dialog = ref(false);
const editing = ref(false);
const userId = ref("");
const selected = ref<string[]>([]);
let original: string[] = [];
const target = computed(() => identity.users.find((u) => u.userId === userId.value));
const suppliers = computed(() =>
  identity.users.filter((u) => u.workerGroupIds?.length)
);
const editable = (u: ConsoleUser) =>
  u.userId !== identity.current.value?.userId &&
  roles[u.role]?.permissions.includes("workers.provide");
const candidates = computed(() =>
  identity.users.filter((u) => editable(u) && !u.workerGroupIds?.length)
);
const filterOptions = computed(() =>
  [
    ...new Set([
      ...openGroups.value,
      ...suppliers.value.flatMap((u) => u.workerGroupIds ?? [])
    ])
  ].sort()
);
const rows = computed(() =>
  suppliers.value.filter(
    (u) =>
      (!filter.value || u.workerGroupIds?.includes(filter.value)) &&
      (u.displayName + " " + u.userId)
        .toLowerCase()
        .includes(search.value.trim().toLowerCase())
  )
);
const retained = computed(
  () =>
    target.value?.workerGroupIds?.filter((id) => !openGroups.value.includes(id)) ?? []
);
const usable = computed(() =>
  selected.value.filter((id) => openGroups.value.includes(id))
);
const clearing = computed(
  () => Boolean(target.value?.workerGroupIds?.length) && !selected.value.length
);
const unchanged = computed(
  () =>
    !target.value ||
    (selected.value.length === (target.value.workerGroupIds?.length ?? 0) &&
      selected.value.every((id) => target.value?.workerGroupIds?.includes(id)))
);
async function load(refresh = false) {
  loading.value = true;
  ready.value = false;
  error.value = "";
  try {
    if (!(await identity.loadDirectory(refresh))) throw new Error("用户目录刷新失败");
    openGroups.value = await identity.providerGroups();
    ready.value = true;
  } catch (e) {
    error.value = e instanceof Error ? e.message : "无法读取供给组";
  } finally {
    loading.value = false;
  }
}
function open(user?: ConsoleUser) {
  if (user && !editable(user)) return;
  editing.value = !!user;
  userId.value = user?.userId ?? "";
  original = [...(user?.workerGroupIds ?? [])];
  selected.value = [...original];
  notice.value = error.value = "";
  dialog.value = true;
}
async function save() {
  if (!target.value || !editable(target.value) || saving.value || unchanged.value)
    return;
  saving.value = true;
  const id = userId.value,
    ids = [...selected.value].sort();
  try {
    await identity.replaceWorkerGroups(id, ids, original);
    notice.value = ids.length
      ? id + " 已授权 " + ids.length + " 个组"
      : id + " 的 Worker 授权已全部撤销";
    dialog.value = false;
    filter.value = search.value = "";
  } catch (e) {
    dialog.value = false;
    await load(true);
    if (ready.value) {
      const updated = identity.users.find((u) => u.userId === id);
      if (
        updated &&
        JSON.stringify(updated.workerGroupIds ?? []) === JSON.stringify(ids)
      )
        notice.value = "已重新读取用户目录，授权与提交内容一致。";
      else
        error.value = e instanceof Error ? e.message : "保存结果未确认，请刷新核对。";
    }
  } finally {
    saving.value = false;
  }
}
onMounted(async () => {
  await load();
  const user = identity.users.find((u) => u.userId === props.initialUser);
  if (ready.value && user && (openGroups.value.length || user.workerGroupIds?.length))
    open(user);
});
</script>
<template>
  <header class="heading">
    <div>
      <h1>Worker 授权</h1>
      <p>选择用户可以注册 Worker 的组。已注册的 Worker 可继续重连和接单。</p>
    </div>
    <div class="actions">
      <el-button :loading="loading" @click="load(true)">刷新</el-button>
      <el-button
        type="primary"
        :disabled="!ready || !openGroups.length || !candidates.length"
        @click="open()"
        >新增授权</el-button
      >
    </div>
  </header>
  <el-alert v-if="error" type="error" :title="error" :closable="false" />
  <el-alert v-if="notice" type="success" :title="notice" @close="notice = ''" />
  <el-alert
    v-if="ready && !openGroups.length"
    type="info"
    title="当前部署尚未开放外部 Worker 供给组，已有授权仅可移除。"
    :closable="false"
  />
  <div class="toolbar">
    <el-input
      v-model="search"
      clearable
      placeholder="搜索用户名称或 ID"
      aria-label="搜索供给用户"
    />
    <el-select
      v-model="filter"
      clearable
      filterable
      placeholder="全部 WorkerGroup"
      aria-label="按 WorkerGroup 筛选"
    >
      <el-option
        v-for="group in filterOptions"
        :key="group"
        :value="group"
        :label="group"
      />
    </el-select>
    <span>{{ rows.length }} 位供给用户</span>
  </div>
  <el-table
    :data="rows"
    row-key="userId"
    :empty-text="
      loading
        ? '正在加载…'
        : search || filter
          ? '没有符合条件的用户'
          : '暂无 Worker 授权'
    "
  >
    <el-table-column label="用户" min-width="158"
      ><template #default="{ row }">
        <strong>{{ row.displayName }}</strong
        ><small>{{ row.userId }}</small>
      </template></el-table-column
    >
    <el-table-column label="角色" min-width="116"
      ><template #default="{ row }">{{
        roles[row.role]?.label ?? row.role
      }}</template></el-table-column
    >
    <el-table-column label="已授权 WorkerGroup" min-width="260"
      ><template #default="{ row }">
        <el-tag
          v-for="id in row.workerGroupIds"
          :key="id"
          :type="ready && !openGroups.includes(id) ? 'info' : 'primary'"
          >{{ id }}{{ ready && !openGroups.includes(id) ? " · 暂不可用" : "" }}</el-tag
        >
      </template></el-table-column
    >
    <el-table-column label="访问密钥" min-width="100"
      ><template #default="{ row }">{{
        row.hasAccessKey ? "已签发" : "未签发"
      }}</template></el-table-column
    >
    <el-table-column label="操作" width="138"
      ><template #default="{ row }">
        <el-button
          v-if="editable(row)"
          :disabled="!ready"
          link
          type="primary"
          :aria-label="'编辑授权 ' + row.userId"
          @click="open(row)"
          >编辑授权</el-button
        >
        <span v-else>当前登录用户</span>
      </template></el-table-column
    >
  </el-table>
  <el-dialog
    v-model="dialog"
    :title="target?.workerGroupIds?.length ? '编辑 Worker 授权' : '新增 Worker 授权'"
    width="min(480px, 94vw)"
    :close-on-click-modal="false"
    :show-close="!saving"
    :close-on-press-escape="!saving"
    destroy-on-close
  >
    <div class="fields">
      <label
        >用户
        <strong v-if="editing">{{ target?.displayName }} · {{ userId }}</strong>
        <el-select
          v-else
          v-model="userId"
          aria-label="选择供给用户"
          filterable
          placeholder="选择已有用户"
          :disabled="saving"
        >
          <el-option
            v-for="u in candidates"
            :key="u.userId"
            :value="u.userId"
            :label="u.displayName + ' · ' + u.userId"
          />
        </el-select>
      </label>
      <fieldset>
        <legend>WorkerGroup</legend>
        <label v-for="id in [...openGroups, ...retained]" :key="id" class="choice">
          <input
            v-model="selected"
            type="checkbox"
            :value="id"
            :disabled="saving"
            :aria-label="id"
          />
          {{ id }}<small v-if="retained.includes(id)">暂不可用</small>
        </label>
      </fieldset>
      <p v-if="clearing" class="warning">
        保存后将不能再注册 Worker。已注册的 Worker、访问密钥和 Project 权限保持不变。
      </p>
      <p v-else-if="target && !target.hasAccessKey">
        该用户尚未签发访问密钥。签发后可注册 Worker。
      </p>
      <p v-else>
        可在 {{ usable.length }} 个组注册 Worker。修改授权不影响已注册的 Worker。
      </p>
    </div>
    <template #footer
      ><el-button :disabled="saving" @click="dialog = false">取消</el-button>
      <el-button
        :type="clearing ? 'danger' : 'primary'"
        :disabled="unchanged"
        :loading="saving"
        @click="save"
        >{{ clearing ? "撤销全部授权" : "保存授权" }}</el-button
      >
    </template>
  </el-dialog>
</template>
<style scoped>
.heading,
.toolbar,
.actions {
  display: flex;
  align-items: center;
  gap: 12px;
}
.heading,
.toolbar {
  flex-wrap: wrap;
}
.heading {
  justify-content: space-between;
}
.actions {
  gap: 0;
}
h1 {
  font-size: 24px;
  margin: 0 0 8px;
}
p,
small,
.toolbar span {
  color: var(--rv-muted);
  margin: 0;
  line-height: 1.6;
}
small {
  display: block;
  font-size: 13px;
}
.toolbar :is(.el-input, .el-select) {
  width: min(256px, 100%);
}
.el-tag {
  margin: 3px 6px 3px 0;
}
.fields,
.fields > label {
  display: grid;
  gap: 12px;
}
.fields {
  gap: 20px;
}
fieldset {
  margin: 0;
  border: 1px solid var(--el-border-color);
  border-radius: 8px;
  padding: 8px 14px;
  max-height: 40vh;
  overflow: auto;
}
.choice {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 0;
  overflow-wrap: anywhere;
  cursor: pointer;
}
input {
  accent-color: var(--el-color-primary);
  width: 16px;
  height: 16px;
  flex-shrink: 0;
}
.warning {
  color: var(--el-color-danger);
}
</style>
