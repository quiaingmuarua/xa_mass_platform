<script setup lang="ts">
import { can } from "@/access-policy";
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { ElAlert, ElButton, ElInput, ElMessageBox, ElTag } from "element-plus";
import "element-plus/es/components/alert/style/css";
import "element-plus/es/components/button/style/css";
import "element-plus/es/components/input/style/css";
import "element-plus/es/components/message-box/style/css";
import "element-plus/es/components/tag/style/css";
import { Edit, Plus, RefreshRight, Search } from "@element-plus/icons-vue";
import { captureTaskCaller, consoleIdentity } from "@/console-identity";
import { useRuntimeViewerConfig } from "@/runtime-context";
import ProjectEditorDrawer from "@/components/ProjectEditorDrawer.vue";
import { createWorkerGroupManagementSource } from "@/runtime-viewer/worker-group-management";
import {
  createProjectDirectoryMutator,
  createWorkerGroupBindingsDirectoryLoader,
  type PoolBindingInput,
  type ProjectTopology,
  type TargetedBindingInput,
  type WorkerGroupBindingsDirectory
} from "@/runtime-viewer/worker-group-bindings";

type OwnershipFilter = "all" | "platform" | "scenario";

const config = useRuntimeViewerConfig();
const loadDirectory = createWorkerGroupBindingsDirectoryLoader(config);
const mutator = createProjectDirectoryMutator(config);
const groupManagement = createWorkerGroupManagementSource(config);

const directory = ref<WorkerGroupBindingsDirectory>();
const registeredGroupIds = ref<string[]>([]);
const loading = ref(false);
const error = ref("");
const notice = ref("");
const showGrantLink = ref(false);
const removing = ref("");
const searchText = ref("");
const filter = ref<OwnershipFilter>("all");

const editorOpen = ref(false);
const editorMode = ref<"create" | "edit">("create");
const editingProject = ref<ProjectTopology>();
const editorSaving = ref(false);
const editorError = ref("");

const isAdmin = computed(() => can(consoleIdentity.current.value, "platform.manage"));
const allProjects = computed<ProjectTopology[]>(() => directory.value?.projects ?? []);
const directoryWritable = computed(
  () => directory.value?.projectDirectoryWritable ?? false
);
const availablePools = computed(() => directory.value?.availablePools ?? []);
const groupTargetedCapabilities = computed(
  () => directory.value?.groupTargetedCapabilities ?? []
);
const knownGroupIds = computed(() =>
  [
    ...new Set([
      ...(directory.value?.workerGroupIds ?? []),
      ...registeredGroupIds.value
    ])
  ].sort()
);
const existingProjectIds = computed(() => allProjects.value.map((p) => p.projectId));

const counts = computed(() => {
  const list = allProjects.value;
  const groups = new Set<string>();
  const pools = new Set<string>();
  let scenario = 0;
  let platform = 0;
  for (const item of list) {
    if (item.exclusiveInputOwner || item.source === "module") scenario++;
    else platform++;
    for (const g of item.workerGroupIds) groups.add(g);
    for (const binding of item.poolBindings) pools.add(binding.poolName);
  }
  return {
    total: list.length,
    platform,
    scenario,
    pools: pools.size,
    groups: groups.size
  };
});

const filteredProjects = computed(() => {
  const query = searchText.value.trim().toLowerCase();
  return allProjects.value.filter((item) => {
    const isScenarioOwned =
      Boolean(item.exclusiveInputOwner) || item.source === "module";
    if (filter.value === "platform" && isScenarioOwned) return false;
    if (filter.value === "scenario" && !isScenarioOwned) return false;
    if (!query) return true;
    return (
      item.projectId.toLowerCase().includes(query) ||
      (item.exclusiveInputOwner ?? "").toLowerCase().includes(query) ||
      item.workerGroupIds.some((g) => g.toLowerCase().includes(query)) ||
      item.poolBindings.some((b) => b.poolName.toLowerCase().includes(query)) ||
      item.targetedBindings.some((b) =>
        b.functions.some((fn) => fn.toLowerCase().includes(query))
      )
    );
  });
});

function sourceTag(project: ProjectTopology): {
  label: string;
  type: "warning" | "success" | "info";
} {
  if (project.exclusiveInputOwner) {
    return { label: `Scenario 托管 (${project.exclusiveInputOwner})`, type: "warning" };
  }
  if (project.source === "module") {
    return { label: "模块声明（只读）", type: "info" };
  }
  if (project.editable) {
    return { label: "控制面管理", type: "success" };
  }
  return { label: "启动配置（只读）", type: "info" };
}

function grantedOperators(projectId: string) {
  if (!isAdmin.value) return [];
  return consoleIdentity.users.filter(
    (entry) => !entry.allProjects && entry.projectIds.includes(projectId)
  );
}

function scenarioRoute(owner: string | null): { path: string; label: string } | null {
  if (owner === "batch-checks") return { path: "/batch-checks", label: "前往批量检查" };
  if (owner === "message-campaigns" || owner === "messages")
    return { path: "/messages", label: "前往 Messages" };
  return null;
}

let activeGroupsRequest: AbortController | undefined;

async function refreshRegisteredGroups() {
  if (!isAdmin.value || !directoryWritable.value) return;
  const caller = captureTaskCaller();
  if (!caller) return;
  activeGroupsRequest?.abort();
  const current = new AbortController();
  activeGroupsRequest = current;
  try {
    const page = await groupManagement.list(caller, "0", 100, current.signal);
    if (activeGroupsRequest === current) {
      registeredGroupIds.value = page.groups.map((g) => g.workerGroupId);
    }
  } catch {
    // Best-effort: fallback cleanly to startup directory + manual entry.
  } finally {
    if (activeGroupsRequest === current) {
      activeGroupsRequest = undefined;
    }
  }
}

function openCreate() {
  editorMode.value = "create";
  editingProject.value = undefined;
  editorError.value = "";
  notice.value = "";
  editorOpen.value = true;
  void refreshRegisteredGroups();
}

function openEdit(project: ProjectTopology) {
  editorMode.value = "edit";
  editingProject.value = project;
  editorError.value = "";
  notice.value = "";
  editorOpen.value = true;
  void refreshRegisteredGroups();
}

async function handleEditorSubmit(payload: {
  projectId: string;
  poolBindings: PoolBindingInput[];
  targetedBindings: TargetedBindingInput[];
}) {
  if (editorSaving.value) return;
  editorSaving.value = true;
  editorError.value = "";
  try {
    if (editorMode.value === "create") {
      await mutator.create(payload);
      notice.value = `Project "${payload.projectId}" 已创建并持久化；新绑定已对后续请求生效。`;
    } else {
      await mutator.update(payload.projectId, {
        poolBindings: payload.poolBindings,
        targetedBindings: payload.targetedBindings
      });
      notice.value = `Project "${payload.projectId}" 绑定已更新；新绑定已对后续请求生效。`;
    }
    showGrantLink.value = true;
    editorOpen.value = false;
    await refresh();
  } catch (cause) {
    editorError.value = cause instanceof Error ? cause.message : "保存 Project 失败";
  } finally {
    editorSaving.value = false;
  }
}

let activeRequest: AbortController | undefined;
let disposed = false;

async function removeProject(projectId: string) {
  if (removing.value || !isAdmin.value) return;
  const generation = consoleIdentity.generation.value;
  const currentSession = () =>
    !disposed && generation === consoleIdentity.generation.value;
  removing.value = projectId;
  try {
    await ElMessageBox.prompt(
      `请输入完整 Project ID「${projectId}」确认删除。删除前请先撤销显式授权，关闭 RPC 并等待任务热数据回收。`,
      "删除 Project",
      {
        confirmButtonText: "删除",
        cancelButtonText: "取消",
        type: "warning",
        inputValidator: (value) =>
          value === projectId || "请输入与目标完全一致的 Project ID"
      }
    );
    if (!currentSession()) return;
    await mutator.remove(projectId);
    if (!currentSession()) return;
    showGrantLink.value = false;
    notice.value = `Project "${projectId}" 已删除。`;
    await refresh();
  } catch (cause) {
    if (!currentSession() || cause === "cancel" || cause === "close") return;
    notice.value = "";
    error.value = cause instanceof Error ? cause.message : "删除 Project 失败";
  } finally {
    removing.value = "";
  }
}

async function refresh() {
  activeRequest?.abort();
  const current = new AbortController();
  activeRequest = current;
  loading.value = true;
  try {
    const value = await loadDirectory(current.signal);
    if (activeRequest === current) {
      directory.value = value;
      error.value = "";
    }
  } catch {
    if (activeRequest === current) {
      error.value = "Project 目录读取失败；保留上次快照，已过期。";
    }
  } finally {
    if (activeRequest === current) {
      loading.value = false;
      activeRequest = undefined;
    }
  }
}

onMounted(() => {
  void refresh();
  if (isAdmin.value) void consoleIdentity.loadDirectory();
});
onBeforeUnmount(() => {
  disposed = true;
  activeRequest?.abort();
  activeRequest = undefined;
  activeGroupsRequest?.abort();
  activeGroupsRequest = undefined;
});
</script>

<template>
  <section class="pt-page" aria-label="Project 资源拓扑" data-testid="project-topology">
    <header class="pt-header">
      <div>
        <h1>Project 配置与资源拓扑</h1>
        <p class="pt-muted">
          管理并查看当前进程的 Project 归属、Pool 策略绑定与无 Pool
          定向调度授权；绑定仅控制任务准入范围，不代表 Worker 在线或已入池。
        </p>
      </div>
      <div class="pt-header__actions">
        <span v-if="directory" class="pt-read-at">
          最近读取 {{ new Date(directory.readAt).toLocaleString() }} ·
          {{
            config.mode === "mock"
              ? "Mock 演示"
              : directoryWritable
                ? "控制面可写"
                : "只读快照"
          }}
        </span>
        <el-button
          v-if="isAdmin"
          type="primary"
          :icon="Plus"
          :disabled="!directoryWritable"
          data-testid="create-project-btn"
          @click="openCreate"
        >
          新增 Project
        </el-button>
        <el-button :icon="RefreshRight" :loading="loading" @click="refresh">
          刷新拓扑
        </el-button>
      </div>
    </header>

    <el-alert
      v-if="isAdmin && directory && !directoryWritable && config.mode !== 'mock'"
      type="info"
      :closable="false"
      show-icon
      title="当前 Project 目录只读。"
    />

    <el-alert
      v-if="notice"
      type="success"
      show-icon
      :title="notice"
      data-testid="project-mutation-notice"
      @close="notice = ''"
    >
      <template v-if="showGrantLink && isAdmin" #default>
        <router-link class="pt-link" to="/?view=users">
          前往用户管理为普通操作员分配该 Project 权限
        </router-link>
      </template>
    </el-alert>

    <div class="pt-kpis">
      <div class="pt-kpi">
        <span>已声明 Project</span>
        <strong>{{ counts.total }}</strong>
      </div>
      <div class="pt-kpi">
        <span>平台配置 / Scenario</span>
        <strong>{{ counts.platform }} / {{ counts.scenario }}</strong>
      </div>
      <div class="pt-kpi">
        <span>关联 Pool 策略</span>
        <strong>{{ counts.pools }}</strong>
      </div>
      <div class="pt-kpi">
        <span>关联 WorkerGroup</span>
        <strong>{{ counts.groups }}</strong>
      </div>
    </div>

    <div class="pt-toolbar">
      <el-input
        v-model="searchText"
        class="pt-search"
        clearable
        :prefix-icon="Search"
        aria-label="筛选 Project"
        placeholder="按 Project ID、Pool 策略、Scenario 或 WorkerGroup 筛选"
      />
      <div class="pt-segment" role="group" aria-label="Project 归属筛选">
        <button
          type="button"
          :class="{ 'is-active': filter === 'all' }"
          @click="filter = 'all'"
        >
          全部 <span>{{ counts.total }}</span>
        </button>
        <button
          type="button"
          :class="{ 'is-active': filter === 'platform' }"
          @click="filter = 'platform'"
        >
          平台配置 <span>{{ counts.platform }}</span>
        </button>
        <button
          type="button"
          :class="{ 'is-active': filter === 'scenario' }"
          @click="filter = 'scenario'"
        >
          Scenario 托管 <span>{{ counts.scenario }}</span>
        </button>
      </div>
    </div>

    <el-alert
      v-if="error"
      type="error"
      :closable="false"
      show-icon
      :title="error"
      role="alert"
    />

    <div v-if="filteredProjects.length > 0" class="pt-grid">
      <article
        v-for="project in filteredProjects"
        :key="project.projectId"
        class="pt-card"
        :data-testid="`project-card-${project.projectId}`"
      >
        <header class="pt-card__head">
          <div class="pt-card__identity">
            <code class="pt-card__id">{{ project.projectId }}</code>
            <el-tag size="small" effect="light" :type="sourceTag(project).type">
              {{ sourceTag(project).label }}
            </el-tag>
          </div>
          <span class="pt-muted">
            {{ project.poolBindings.length }} 个 Pool ·
            {{ project.workerGroupIds.length }} 个 Group
          </span>
        </header>

        <div class="pt-card__section">
          <span class="pt-card__label">Pool 策略绑定（Pool → 承载 WorkerGroup）</span>
          <div v-if="project.poolBindings.length > 0" class="pt-binding-list">
            <div
              v-for="binding in project.poolBindings"
              :key="binding.poolName"
              class="pt-binding-row"
            >
              <div class="pt-binding-row__head">
                <code class="pt-pool-name">{{ binding.poolName }}</code>
                <el-tag
                  size="small"
                  effect="light"
                  :type="binding.allPoolGroups ? 'success' : 'info'"
                >
                  {{
                    binding.allPoolGroups
                      ? "全池 Group (allPoolGroups)"
                      : `限定 ${binding.workerGroupIds.length} 个 Group`
                  }}
                </el-tag>
              </div>
              <div class="pt-chips">
                <router-link
                  v-for="groupId in binding.workerGroupIds"
                  :key="`${binding.poolName}:${groupId}`"
                  class="pt-group-chip"
                  :to="{
                    path: '/runtime/workers',
                    query: { view: 'groups', bindings: groupId }
                  }"
                >
                  {{ groupId }}
                </router-link>
              </div>
            </div>
          </div>
          <span v-else class="pt-muted">未绑定 Pool 策略</span>
        </div>

        <div class="pt-card__section">
          <span class="pt-card__label">
            无 Pool 定向调度（Targeted · 走调度与租约，区别于 Direct Debug）
          </span>
          <div v-if="project.targetedBindings.length > 0" class="pt-binding-list">
            <div
              v-for="(binding, index) in project.targetedBindings"
              :key="index"
              class="pt-binding-row"
            >
              <div class="pt-chips">
                <router-link
                  v-for="groupId in binding.workerGroupIds"
                  :key="`targeted:${groupId}`"
                  class="pt-group-chip"
                  :to="{
                    path: '/runtime/workers',
                    query: { view: 'groups', bindings: groupId }
                  }"
                >
                  {{ groupId }}
                </router-link>
              </div>
              <div class="pt-chips">
                <template v-if="binding.functions.length > 0">
                  <el-tag
                    v-for="fn in binding.functions"
                    :key="fn"
                    size="small"
                    effect="plain"
                  >
                    {{ fn }}
                  </el-tag>
                </template>
                <el-tag v-else size="small" effect="plain" type="info">
                  全部非 Pool 定向函数（如 workerId）
                </el-tag>
              </div>
            </div>
          </div>
          <span v-else class="pt-muted">未开启无 Pool 定向调度（仅限已绑定 Pool）</span>
        </div>

        <div v-if="isAdmin" class="pt-card__section">
          <div class="pt-card__label-row">
            <span class="pt-card__label">操作员访问授权</span>
            <router-link class="pt-link" to="/?view=users">管理授权</router-link>
          </div>
          <span v-if="!consoleIdentity.directoryReady.value" class="pt-muted">
            <template v-if="consoleIdentity.directoryLoading.value"
              >正在读取授权名单…</template
            >
            <template v-else
              >暂时无法读取授权名单。<el-button
                link
                @click="consoleIdentity.loadDirectory(true)"
                >重试</el-button
              ></template
            >
          </span>
          <div
            v-else-if="grantedOperators(project.projectId).length > 0"
            class="pt-chips"
          >
            <el-tag
              v-for="op in grantedOperators(project.projectId)"
              :key="op.userId"
              size="small"
              effect="plain"
            >
              {{ op.displayName }} ({{ op.userId }})
            </el-tag>
          </div>
          <span v-else class="pt-muted">仅管理员可访问（未单独授权操作员）</span>
        </div>

        <footer class="pt-card__foot">
          <div class="pt-card__foot-links">
            <router-link
              class="pt-link"
              :to="{ path: '/runtime/tasks', query: { project: project.projectId } }"
            >
              打开 Tasks 工作台
            </router-link>
            <router-link
              v-if="scenarioRoute(project.exclusiveInputOwner)"
              class="pt-link"
              :to="scenarioRoute(project.exclusiveInputOwner)!.path"
            >
              {{ scenarioRoute(project.exclusiveInputOwner)!.label }}
            </router-link>
          </div>
          <div
            v-if="isAdmin && directoryWritable && project.editable"
            class="pt-card__actions"
          >
            <el-button
              size="small"
              :icon="Edit"
              :data-testid="`edit-project-${project.projectId}`"
              @click="openEdit(project)"
            >
              编辑绑定
            </el-button>
            <el-button
              size="small"
              type="danger"
              plain
              :disabled="Boolean(removing)"
              :data-testid="`delete-project-${project.projectId}`"
              @click="removeProject(project.projectId)"
            >
              删除 Project
            </el-button>
          </div>
        </footer>
      </article>
    </div>

    <div v-else-if="!loading" class="pt-empty pt-muted">
      {{
        allProjects.length === 0
          ? "当前进程未声明 Project；请检查宿主机 project-assembly 或启用的 Scenario 配置。"
          : "没有匹配当前筛选条件的 Project。"
      }}
    </div>

    <ProjectEditorDrawer
      v-model="editorOpen"
      :mode="editorMode"
      :project="editingProject"
      :existing-project-ids="existingProjectIds"
      :available-pools="availablePools"
      :group-targeted-capabilities="groupTargetedCapabilities"
      :known-group-ids="knownGroupIds"
      :saving="editorSaving"
      :server-error="editorError"
      @submit="handleEditorSubmit"
    />
  </section>
</template>

<style scoped>
.pt-page {
  display: grid;
  gap: 16px;
  min-width: 0;
  align-content: start;
}
.pt-header,
.pt-header__actions,
.pt-toolbar,
.pt-card__head,
.pt-card__identity,
.pt-card__label-row,
.pt-card__foot,
.pt-card__foot-links,
.pt-binding-row__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.pt-header h1 {
  margin: 0;
  font-size: 20px;
  font-weight: 700;
}
.pt-muted {
  margin: 4px 0 0;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.pt-read-at {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.pt-kpis {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 12px;
}
.pt-kpi {
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-light);
  border-radius: 10px;
  padding: 12px 14px;
  display: grid;
  gap: 4px;
}
.pt-kpi span {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.pt-kpi strong {
  font-size: 20px;
  font-weight: 700;
}
.pt-search {
  max-width: 360px;
}
.pt-segment {
  display: inline-flex;
  border: 1px solid var(--el-border-color);
  border-radius: 8px;
  overflow: hidden;
  background: var(--el-bg-color);
}
.pt-segment button {
  border: 0;
  background: transparent;
  padding: 6px 12px;
  font-size: 13px;
  color: var(--el-text-color-regular);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.pt-segment button + button {
  border-left: 1px solid var(--el-border-color-light);
}
.pt-segment button.is-active {
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
  font-weight: 600;
}
.pt-segment button span {
  font-size: 12px;
  opacity: 0.75;
}
.pt-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: 14px;
}
.pt-card {
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-light);
  border-radius: 12px;
  padding: 16px;
  display: grid;
  gap: 12px;
  align-content: start;
}
.pt-card__id {
  font-size: 15px;
  font-weight: 700;
  color: var(--el-text-color-primary);
}
.pt-card__section {
  display: grid;
  gap: 6px;
}
.pt-card__label {
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-secondary);
}
.pt-binding-list {
  display: grid;
  gap: 8px;
}
.pt-binding-row {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--el-fill-color-lighter);
  border: 1px solid var(--el-border-color-extra-light);
  display: grid;
  gap: 6px;
}
.pt-pool-name {
  font-size: 12px;
  font-weight: 700;
  color: var(--el-text-color-primary);
}
.pt-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.pt-group-chip {
  display: inline-flex;
  align-items: center;
  padding: 3px 9px;
  border-radius: 999px;
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  background: var(--el-fill-color-light);
  border: 1px solid var(--el-border-color-light);
  color: var(--el-text-color-primary);
  text-decoration: none;
}
.pt-group-chip:hover {
  border-color: var(--el-color-primary);
  color: var(--el-color-primary);
}
.pt-card__foot {
  padding-top: 8px;
  border-top: 1px solid var(--el-border-color-extra-light);
}
.pt-link {
  font-size: 13px;
  color: var(--el-color-primary);
  text-decoration: none;
}
.pt-link:hover {
  text-decoration: underline;
}
.pt-empty {
  padding: 32px;
  text-align: center;
  border: 1px dashed var(--el-border-color);
  border-radius: 12px;
}
</style>
