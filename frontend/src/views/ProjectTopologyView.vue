<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { ElAlert, ElButton, ElInput, ElTag } from "element-plus";
import "element-plus/es/components/alert/style/css";
import "element-plus/es/components/button/style/css";
import "element-plus/es/components/input/style/css";
import "element-plus/es/components/tag/style/css";
import { RefreshRight, Search } from "@element-plus/icons-vue";
import { consoleIdentity } from "@/console-identity";
import { useRuntimeViewerConfig } from "@/runtime-context";
import {
  createWorkerGroupBindingsDirectoryLoader,
  type ProjectTopology,
  type WorkerGroupBindingsDirectory
} from "@/runtime-viewer/worker-group-bindings";

type OwnershipFilter = "all" | "platform" | "scenario";

const config = useRuntimeViewerConfig();
const loadDirectory = createWorkerGroupBindingsDirectoryLoader(config);

const directory = ref<WorkerGroupBindingsDirectory>();
const loading = ref(false);
const error = ref("");
const searchText = ref("");
const filter = ref<OwnershipFilter>("all");

const isAdmin = computed(() => consoleIdentity.current.value?.role === "admin");
const allProjects = computed<ProjectTopology[]>(() => directory.value?.projects ?? []);

const counts = computed(() => {
  const list = allProjects.value;
  const groups = new Set<string>();
  const pools = new Set<string>();
  let scenario = 0;
  let platform = 0;
  for (const item of list) {
    if (item.exclusiveInputOwner) scenario++;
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
    if (filter.value === "platform" && item.exclusiveInputOwner) return false;
    if (filter.value === "scenario" && !item.exclusiveInputOwner) return false;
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

function grantedOperators(projectId: string) {
  if (!isAdmin.value) return [];
  return consoleIdentity.users.filter(
    (entry) => entry.role !== "admin" && entry.projectIds.includes(projectId)
  );
}

function scenarioRoute(owner: string | null): { path: string; label: string } | null {
  if (owner === "batch-checks") return { path: "/batch-checks", label: "前往批量检查" };
  if (owner === "message-campaigns" || owner === "messages")
    return { path: "/messages", label: "前往 Messages" };
  if (owner === "sms") return { path: "/sms", label: "前往 SMS" };
  return null;
}

let activeRequest: AbortController | undefined;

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

onMounted(refresh);
onBeforeUnmount(() => {
  activeRequest?.abort();
  activeRequest = undefined;
});
</script>

<template>
  <section class="pt-page" aria-label="Project 资源拓扑" data-testid="project-topology">
    <header class="pt-header">
      <div>
        <h1>Project 配置与资源拓扑</h1>
        <p class="pt-muted">
          展示当前进程已声明的 Project 归属、Pool 策略绑定与无 Pool
          定向调度授权（只读快照）；绑定仅控制任务准入范围，不代表 Worker 在线或已入池。
        </p>
      </div>
      <div class="pt-header__actions">
        <span v-if="directory" class="pt-read-at">
          最近读取 {{ new Date(directory.readAt).toLocaleString() }} ·
          {{ config.mode === "mock" ? "Mock 演示" : "当前进程快照" }}
        </span>
        <el-button :icon="RefreshRight" :loading="loading" @click="refresh">
          刷新拓扑
        </el-button>
      </div>
    </header>

    <div class="pt-kpis">
      <div class="pt-kpi">
        <span>已声明 Project</span>
        <strong>{{ counts.total }}</strong>
      </div>
      <div class="pt-kpi">
        <span>平台通用 / Scenario</span>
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
            <el-tag
              size="small"
              effect="light"
              :type="project.exclusiveInputOwner ? 'warning' : 'info'"
            >
              {{
                project.exclusiveInputOwner
                  ? `Scenario 托管 (${project.exclusiveInputOwner})`
                  : "平台配置"
              }}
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
          <div v-if="grantedOperators(project.projectId).length > 0" class="pt-chips">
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
.pt-binding-row__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px 14px;
}
.pt-header__actions,
.pt-card__identity {
  justify-content: flex-start;
  gap: 8px;
}
.pt-header h1 {
  margin: 0;
  font-size: 22px;
  font-weight: 700;
  letter-spacing: -0.02em;
}
.pt-header p {
  margin: 4px 0 0;
}
.pt-muted {
  color: var(--rv-text-secondary, var(--el-text-color-secondary));
  font-size: 12px;
  line-height: 1.5;
}
.pt-read-at {
  font-size: 12px;
  color: var(--rv-text-muted, var(--el-text-color-secondary));
  font-variant-numeric: tabular-nums;
}
.pt-kpis {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}
.pt-kpi {
  display: grid;
  gap: 4px;
  padding: 12px 14px;
  background: var(--rv-surface, var(--el-bg-color));
  border: 1px solid var(--rv-border, var(--el-border-color-light));
  border-radius: 10px;
}
.pt-kpi span {
  font-size: 12px;
  color: var(--rv-text-muted, var(--el-text-color-secondary));
}
.pt-kpi strong {
  font-size: 20px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  color: var(--rv-text, var(--el-text-color-primary));
}
.pt-search {
  width: 340px;
  max-width: 100%;
}
.pt-segment {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px;
  background: var(--rv-bg, var(--el-fill-color-light));
  border: 1px solid var(--rv-border, var(--el-border-color-light));
  border-radius: 8px;
}
.pt-segment button {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  font-size: 12px;
  color: var(--rv-text-secondary, var(--el-text-color-secondary));
  background: transparent;
  border: 0;
  border-radius: 6px;
  cursor: pointer;
}
.pt-segment button span {
  font-size: 11px;
  color: var(--rv-text-muted, var(--el-text-color-placeholder));
}
.pt-segment button.is-active {
  color: var(--rv-text, var(--el-text-color-primary));
  font-weight: 600;
  background: var(--rv-surface, var(--el-bg-color));
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06);
}
.pt-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(360px, 1fr));
  gap: 14px;
}
.pt-card {
  display: grid;
  gap: 12px;
  padding: 16px;
  background: var(--rv-surface, var(--el-bg-color));
  border: 1px solid var(--rv-border, var(--el-border-color-light));
  border-radius: 10px;
  box-shadow: var(--rv-shadow, none);
  align-content: start;
}
.pt-card__id {
  font-size: 14px;
  font-weight: 700;
  color: var(--rv-text, var(--el-text-color-primary));
}
.pt-card__section {
  display: grid;
  gap: 6px;
}
.pt-card__label {
  font-size: 11px;
  font-weight: 600;
  color: var(--rv-text-muted, var(--el-text-color-secondary));
}
.pt-binding-list {
  display: grid;
  gap: 8px;
}
.pt-binding-row {
  display: grid;
  gap: 6px;
  padding: 8px 10px;
  background: var(--rv-bg, var(--el-fill-color-lighter));
  border: 1px solid var(--rv-border, var(--el-border-color-lighter));
  border-radius: 8px;
}
.pt-pool-name {
  font-size: 12px;
  font-weight: 700;
  color: var(--rv-text, var(--el-text-color-primary));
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
  font-family: var(--el-font-family-monospace, ui-monospace, Consolas, monospace);
  font-size: 12px;
  color: var(--rv-text, var(--el-text-color-primary));
  text-decoration: none;
  background: var(--rv-surface, var(--el-bg-color));
  border: 1px solid var(--rv-border, var(--el-border-color));
  border-radius: 6px;
  transition:
    border-color 0.15s ease,
    color 0.15s ease;
}
.pt-group-chip:hover {
  color: var(--rv-primary, var(--el-color-primary));
  border-color: var(--rv-primary, var(--el-color-primary));
}
.pt-card__foot {
  padding-top: 10px;
  border-top: 1px solid var(--rv-border, var(--el-border-color-lighter));
  justify-content: flex-start;
  gap: 14px;
}
.pt-link {
  font-size: 12px;
  font-weight: 500;
  color: var(--rv-primary, var(--el-color-primary));
  text-decoration: none;
}
.pt-link:hover {
  text-decoration: underline;
}
.pt-empty {
  padding: 20px;
  text-align: center;
  background: var(--rv-surface, var(--el-bg-color));
  border: 1px dashed var(--rv-border-strong, var(--el-border-color));
  border-radius: 10px;
}
@media (max-width: 900px) {
  .pt-kpis {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
