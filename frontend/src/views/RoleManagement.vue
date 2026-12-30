<script setup lang="ts">
import { computed, reactive, ref } from "vue";
import { ElDrawer } from "element-plus";
import { Plus, Refresh, ArrowRight } from "@element-plus/icons-vue";
import {
  commonRoleLabels,
  permissionLabels as labels,
  isRole,
  roles,
  type Permission,
  type RoleDefinition
} from "@/access-policy";
import { consoleIdentity } from "@/console-identity";

const form = reactive({
  id: "",
  label: "",
  model: true,
  member: false,
  observe: false,
  home: "/llm/"
});
const open = ref(false);
const saving = ref(false);
const error = ref("");
const notice = ref("");
const selected = ref<RoleDefinition>();
const advanced = ref(false);
const groups = computed(() => {
  const counts = new Map<string, number>();
  for (const user of consoleIdentity.users)
    counts.set(user.role, (counts.get(user.role) ?? 0) + 1);
  const common = [];
  const advancedRoles = [];
  for (const role of Object.values(roles)) {
    const row = { ...role, count: counts.get(role.id) ?? 0 };
    if (commonRoleLabels.has(role.id)) common.push(row);
    else advancedRoles.push(row);
  }
  return { common, advanced: advancedRoles };
});
const enrollment = computed(() =>
  consoleIdentity.current.value?.access?.permissions.includes("chat.members.create")
);
const chosen = computed(() => {
  const permissions: Permission[] = [];
  if (form.model) permissions.push("chat.use");
  if (form.member) permissions.push("chat.members.create");
  if (form.observe) permissions.push("runtime.view");
  return permissions;
});
const home = computed(() =>
  form.observe ? (form.model ? form.home : "/runtime/workers") : "/llm/"
);
const ready = computed(
  () =>
    isRole(form.id) &&
    form.label.trim() &&
    chosen.value.length &&
    !Object.hasOwn(roles, form.id)
);
function show(role?: RoleDefinition) {
  selected.value = role;
  error.value = "";
  notice.value = "";
  Object.assign(form, {
    id: "",
    label: "",
    model: true,
    member: false,
    observe: false,
    home: "/llm/"
  });
  open.value = true;
}
async function save() {
  if (saving.value || !ready.value) return;
  saving.value = true;
  try {
    const created = await consoleIdentity.createRole({
      id: form.id,
      label: form.label.trim(),
      permissions: chosen.value,
      home: home.value
    });
    notice.value = "已创建「" + created.label + "」，可在用户管理中分配。";
    open.value = false;
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : "创建失败，请刷新核对。";
  } finally {
    saving.value = false;
  }
}
</script>
<template>
  <header class="role-header">
    <div>
      <h1>角色管理</h1>
      <p>
        {{ groups.common.length + groups.advanced.length }} 个角色 ·
        {{ consoleIdentity.users.length }} 个用户
      </p>
    </div>
    <div>
      <el-button
        :icon="Refresh"
        :loading="consoleIdentity.directoryLoading.value"
        @click="consoleIdentity.loadDirectory(true)"
        >刷新</el-button
      >
    </div>
  </header>
  <div class="role-groups">
    <div role="group" aria-label="角色分组">
      <el-button
        aria-label="常用角色"
        :aria-pressed="!advanced"
        :type="!advanced ? 'primary' : 'default'"
        plain
        @click="advanced = false"
      >
        常用角色（{{ groups.common.length }}）
      </el-button>
      <el-button
        aria-label="高级角色"
        :aria-pressed="advanced"
        :type="advanced ? 'primary' : 'default'"
        plain
        @click="advanced = true"
      >
        高级角色（{{ groups.advanced.length }}）
      </el-button>
    </div>
    <el-button v-if="advanced" :icon="Plus" @click="show()">新增角色</el-button>
  </div>
  <el-alert
    v-if="notice"
    type="success"
    :title="notice"
    :closable="false"
    role="status"
  />
  <el-table
    :data="advanced ? groups.advanced : groups.common"
    aria-label="角色列表"
    row-key="id"
    @row-click="show"
  >
    <el-table-column label="角色名称" min-width="188"
      ><template #default="{ row }">
        <button class="role-link" @click.stop="show(row)">{{ row.label }}</button>
        <small
          v-if="
            commonRoleLabels.has(row.id) && row.label !== commonRoleLabels.get(row.id)
          "
        >
          {{ commonRoleLabels.get(row.id) }}
        </small>
      </template></el-table-column
    >
    <el-table-column label="角色 ID" min-width="150"
      ><template #default="{ row }"
        ><code>{{ row.id }}</code></template
      ></el-table-column
    >
    <el-table-column label="模板能力" min-width="252"
      ><template #default="{ row }">
        <div class="tags">
          <el-tag
            v-for="p in row.permissions.slice(0, 3)"
            :key="p"
            :title="p"
            size="small"
            type="info"
            >{{ labels[p as Permission] }}</el-tag
          >
          <small v-if="row.permissions.length > 3"
            >+{{ row.permissions.length - 3 }}</small
          >
        </div>
      </template></el-table-column
    >
    <el-table-column label="默认入口" min-width="132"
      ><template #default="{ row }"
        ><span :title="row.home">{{
          row.home === "/llm/" ? "XA LLM" : row.home
        }}</span></template
      ></el-table-column
    >
    <el-table-column prop="count" label="用户数" align="right" width="88" />
    <el-table-column width="44"
      ><template #default
        ><el-icon><ArrowRight /></el-icon></template
    ></el-table-column>
  </el-table>
  <el-drawer
    v-model="open"
    size="min(470px, 100vw)"
    :title="selected ? '角色详情' : '新增角色'"
    destroy-on-close
    :close-on-click-modal="!saving"
    :show-close="!saving"
    :close-on-press-escape="!saving"
  >
    <section v-if="selected" class="detail">
      <h2>{{ selected.label }}</h2>
      <code>{{ selected.id }}</code>
      <p>默认入口 {{ selected.home }}</p>
      <p v-if="selected.projectScope === 'all'">
        默认只管理账号获授权的 Project，任务限本人。勾选全平台管理后才覆盖全部 Project。
      </p>
      <p v-else>
        {{ selected.taskScope === "all" ? "全部任务" : "本人任务" }} · 仅显式授权的
        Project
      </p>
      <h3>模板能力</h3>
      <p>账号实际权限取决于项目范围与部署授权，请在用户管理中查看。</p>
      <div v-for="p in selected.permissions" :key="p" class="permission">
        <span>{{ labels[p] }}</span
        ><code>{{ p }}</code>
      </div>
    </section>
    <form v-else id="create-role" @submit.prevent="save">
      <label class="field"
        >角色名称<el-input
          v-model="form.label"
          placeholder="例如 AI 团队负责人"
          maxlength="80"
          autofocus
      /></label>
      <label class="field"
        >角色 ID<el-input
          v-model="form.id"
          placeholder="例如 ai-team-lead"
          maxlength="48"
        />
        <small>{{
          Object.hasOwn(roles, form.id)
            ? "该角色 ID 已存在"
            : "3～48 位小写字母、数字或连字符，首位为字母"
        }}</small></label
      >
      <h3>模型服务</h3>
      <label class="choice"
        ><input
          v-model="form.model"
          type="checkbox"
          @change="!form.model && (form.member = false)"
        /><span>使用模型<small>授权模型、Playground、本人用量</small></span></label
      >
      <label class="choice"
        ><input
          v-model="form.member"
          :disabled="!enrollment"
          type="checkbox"
          @change="form.member && (form.model = true)"
        /><span
          >开通普通成员<small>{{
            enrollment
              ? "同时启用模型使用，仅能开通普通成员"
              : "当前管理员没有成员开通能力，请核对应用开关与授权"
          }}</small></span
        ></label
      >
      <h3>运行观测</h3>
      <label class="choice"
        ><input v-model="form.observe" type="checkbox" /><span
          >查看平台运行状态<small>同时授予 Console 入口</small></span
        ></label
      >
      <el-alert
        v-if="form.observe"
        :closable="false"
        type="warning"
        title="可跨 Project 查看 Worker、资源和调度信息。"
      />
      <h3>默认入口</h3>
      <div class="home">
        <label v-if="form.model"
          ><input
            :checked="home === '/llm/'"
            type="radio"
            value="/llm/"
            @change="form.home = '/llm/'"
          />
          XA LLM</label
        >
        <label v-if="form.observe"
          ><input
            :checked="home === '/runtime/workers'"
            type="radio"
            value="/runtime/workers"
            @change="form.home = '/runtime/workers'"
          />
          XA Mass Workers</label
        >
        <small v-if="!chosen.length">至少选择一项能力</small>
      </div>
      <div class="scope">
        <b>访问范围</b>
        <p>
          本人任务 · {{ form.model ? "仅 chat 项目" : "无项目授权" }} · 不提供 Worker
        </p>
        <small>角色创建后暂不支持编辑和删除。</small>
      </div>
      <el-alert
        v-if="error"
        type="error"
        :title="error"
        :closable="false"
        role="alert"
      />
    </form>
    <template v-if="!selected" #footer>
      <el-button :disabled="saving" @click="open = false">取消</el-button>
      <el-button
        type="primary"
        native-type="submit"
        form="create-role"
        :disabled="!ready"
        :loading="saving"
        >创建角色</el-button
      >
    </template>
  </el-drawer>
</template>
<style scoped>
.role-header,
.role-groups,
.permission,
.tags,
.home,
.choice {
  display: flex;
  align-items: center;
  gap: 10px;
}
.role-header,
.role-groups,
.permission {
  justify-content: space-between;
  flex-wrap: wrap;
}
h1 {
  font-size: 24px;
  margin: 0;
}
h2 {
  margin: 0 0 6px;
}
h3 {
  font-size: 14px;
  margin: 18px 0 10px;
}
p {
  margin: 6px 0;
  color: var(--rv-muted);
}
small {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  line-height: 1.6;
}
.role-link {
  background: none;
  border: none;
  color: var(--el-color-primary);
  padding: 0 8px 0 0;
  font-weight: 600;
  cursor: pointer;
  text-align: left;
}
.tags {
  gap: 6px;
  flex-wrap: wrap;
}
:deep(.el-table__row) {
  cursor: pointer;
}
code {
  font-size: 12px;
  overflow-wrap: anywhere;
}
.field {
  display: grid;
  gap: 7px;
  font-size: 14px;
  margin-bottom: 14px;
}
.choice,
.home label {
  cursor: pointer;
  font-size: 14px;
}
.choice {
  padding: 8px 0;
}
.choice small {
  display: block;
  margin-top: 3px;
}
input {
  width: 16px;
  height: 16px;
  margin: 0;
  vertical-align: middle;
  accent-color: var(--el-color-primary);
}
.home {
  gap: 18px;
  flex-wrap: wrap;
}
.scope {
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-fill-color-light);
  border-radius: 8px;
  font-size: 13px;
  padding: 14px;
  margin: 18px 0;
}
.permission {
  padding: 12px 0;
  border-bottom: 1px solid var(--el-border-color-lighter);
  font-size: 14px;
}
</style>
