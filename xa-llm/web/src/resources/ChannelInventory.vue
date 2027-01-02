<script setup lang="ts">
import { computed, ref } from "vue";
import { ArrowRight, Connection, Plus, Search } from "@element-plus/icons-vue";
import { useJourney } from "../shared/journey";
import { resourceLink } from "../pages";
import { coordinate, type Inventory } from "./inventory";
import type { Directory } from "../supply/definitions";
import type { Start } from "../supply/onboarding";
import { nativeName } from "../shared/protocols";
import { presets } from "../supply/references";
import { states, type Management, type EditSupply } from "../supply/managed";
import { serviceInventory } from "./serviceInventory";

const props = defineProps<{
  inventory: Inventory;
  directory: Directory;
  strict: boolean;
  managed?: Management;
  busy: boolean;
  failed: boolean;
}>();
const emit = defineEmits<{
  connect: [start: Start];
  magpie: [];
  deploy: [definition?: string];
  createFileService: [preset: Start["preset"]];
  manage: [edit: EditSupply];
}>();
const journey = useJourney();
const filters = journey.filters.services;
const increment = 20;
function toggle(id: string) {
  if (filters.expanded.delete(id)) sharing.value = "";
  else filters.expanded.set(id, increment);
}
const sharing = ref("");
const services = computed(() =>
  serviceInventory(props.inventory, props.directory, props.strict, props.managed)
);
const connected = computed(() => services.value.filter((s) => s.rows.length > 0));
const unused = computed(() => services.value.filter((s) => !s.rows.length));
const filtered = computed(() => {
  const q = filters.search.toLowerCase().trim();
  const includes = (value: string) => value.toLowerCase().includes(q);
  const modelMatches = (id: string) =>
    includes(id) || includes(props.directory.actualModels[id]?.displayName ?? "");
  return (q ? services.value : connected.value).flatMap((s) => {
    const all = !q || includes(s.name) || includes(s.id);
    const matches = all
      ? s.rows
      : s.rows.filter(
          (r) => includes(r.host) || includes(r.id) || r.models.some(modelMatches)
        );
    if (!all && !matches.length && !s.models.some(modelMatches)) return [];
    const limit = filters.expanded.get(s.id) ?? 0;
    return [
      {
        ...s,
        total: matches.length,
        visible: matches.slice(0, limit),
        remaining: matches.length - limit
      }
    ];
  });
});
const managedHere = computed(() => !!props.managed?.available);
const empty = computed(
  () =>
    !connected.value.length &&
    props.inventory.observed &&
    !props.inventory.unassigned &&
    !props.inventory.ownerReviews.size &&
    !props.inventory.unassociated.length
);
const startHere = computed(
  () =>
    empty.value || (managedHere.value && !Object.keys(props.managed!.providers).length)
);
const adding = ref(false);
const available = computed(() =>
  presets.filter((p) => !Object.hasOwn(props.directory.apiProviders, p.id))
);
function addAccount(id: string) {
  // Only the unambiguous, locally managed account can supply suggested settings.
  const accounts = Object.entries(props.managed?.providers ?? {}).filter(
    ([, a]) => props.managed!.apiProviders[a.apiProvider]?.definitionId === id
  );
  const channels = Object.values(props.managed?.apiProviders ?? {}).filter(
    (c) => c.definitionId === id
  );
  if (accounts.length === 1 && channels.length === 1) {
    const [predecessor, p] = accounts[0];
    emit("connect", { definition: id, predecessor, channel: p.apiProvider });
  } else emit("connect", { definition: id });
}
function create(preset: NonNullable<Start["preset"]>) {
  if (managedHere.value) emit("connect", { preset });
  else emit("createFileService", preset);
}
</script>
<template>
  <section class="service-directory" aria-label="模型服务">
    <header class="service-line">
      <div>
        <h2>{{ empty && !busy && !failed ? "接入模型服务" : "上游服务" }}</h2>
        <p v-if="busy">正在核对部署方式…</p>
        <p v-else-if="failed">暂时无法确认管理能力。请刷新，已读取的资源仍可查看。</p>
        <p v-else-if="managedHere">
          可在线添加上游 Key，凭据由 {{ managed!.hostKey }} 加密保管。
        </p>
        <p v-else>使用文件部署。请将上游 Key 保存在运行服务的主机上。</p>
      </div>
      <div class="detail-actions">
        <button
          v-if="!startHere"
          class="solid-action"
          :disabled="busy || failed"
          :aria-expanded="adding"
          @click="adding = !adding"
        >
          <Plus />{{ adding ? "收起接入选项" : "接入服务" }}
        </button>
      </div>
    </header>
    <div v-if="(startHere || adding) && !failed && !busy" class="service-picker">
      <button
        v-for="s in unused"
        :key="s.id"
        @click="
          managedHere ? emit('connect', { definition: s.id }) : emit('deploy', s.id)
        "
      >
        <b>{{ s.name }}</b
        ><small
          >{{ s.models.length }} 个型号 ·
          {{ managedHere ? "添加账号" : "生成配置" }}</small
        ><ArrowRight />
      </button>
      <button v-for="p in available" :key="p.id" @click="create(p.id)">
        <b>{{ p.name }}</b
        ><small>{{ p.description }}</small
        ><ArrowRight />
      </button>
      <button @click="create('custom')">
        <b>自定义服务</b
        ><small>Messages · Responses{{ managedHere ? " · Seedance" : "" }}</small
        ><ArrowRight />
      </button>
      <button v-if="managedHere" @click="emit('magpie')">
        <b>Magpie</b><small>发现网关渠道</small><ArrowRight />
      </button>
    </div>
    <div class="service-line">
      <label v-if="connected.length" class="gateway-search">
        <Search /><input
          v-model="filters.search"
          aria-label="搜索服务"
          type="search"
          placeholder="搜索服务、模型或账号"
        />
      </label>
      <button class="llm-button" @click="emit('deploy')">
        <Connection />连接独立 Host
      </button>
    </div>
    <div v-if="!filtered.length && filters.search" class="llm-empty">
      没有匹配的服务。<button class="llm-text" @click="filters.search = ''">
        清除搜索
      </button>
    </div>
    <article v-for="g in filtered" :key="g.id" class="llm-panel" :aria-label="g.name">
      <header>
        <span class="service-mark">{{
          g.id ? g.name.charAt(0).toUpperCase() : "?"
        }}</span>
        <div class="name">
          <h3>{{ g.name }}</h3>
          <small
            >{{
              g.rows.length
                ? g.rows.length + " 个账号 · " + g.hosts + " 台 Host"
                : "仅有渠道定义，未观察到账号"
            }}
            <template v-if="g.managed">
              · 内置已启用 {{ g.enabled }} / {{ g.managed }}</template
            >
            <template v-if="g.rows.length">
              · {{ g.budget == null ? "总容量未知" : "声明并发 " + g.budget }}</template
            >
          </small>
        </div>
        <div v-if="g.id" class="detail-actions">
          <router-link :to="resourceLink('api-providers', undefined, g.id)"
            >详情</router-link
          >
          <button
            v-if="!failed"
            class="llm-button primary-action"
            :disabled="busy"
            @click="managedHere ? addAccount(g.id) : emit('deploy', g.id)"
          >
            <Plus />{{ managedHere ? "添加账号" : "生成部署配置" }}
          </button>
        </div>
      </header>
      <div v-if="g.models.length" class="models">
        <span v-for="model in g.models.slice(0, 4)" :key="model">{{
          directory.actualModels[model]?.displayName || model
        }}</span>
        <router-link
          v-if="g.id && g.models.length > 4"
          :to="resourceLink('api-providers', undefined, g.id)"
          >全部 {{ g.models.length }} 个型号</router-link
        >
        <span v-else-if="g.models.length > 4">另 {{ g.models.length - 4 }} 个型号</span>
      </div>
      <div v-if="g.rows.length" class="accounts">
        <button
          class="disclose"
          :aria-expanded="filters.expanded.has(g.id)"
          @click="toggle(g.id)"
        >
          <ArrowRight />账号和执行情况
          <span v-if="g.total !== g.rows.length">匹配 {{ g.total }} 个账号</span>
        </button>
        <template v-if="filters.expanded.has(g.id)">
          <template v-for="r in g.visible" :key="coordinate(r.host, r.id)">
            <div class="account-row">
              <div>
                <router-link :to="resourceLink('instances', r.host, r.id)"
                  >{{ r.host }} / {{ r.id }}</router-link
                >
                <small v-if="r.installed?.modelsByProtocol && !r.installed.video">
                  {{
                    Object.keys(r.installed.modelsByProtocol)
                      .map(nativeName)
                      .join(" · ")
                  }}
                  · {{ r.installed.activeExecutions }} 个执行中
                </small>
                <small>{{ r.models.join("、") }}</small>
                <small v-if="r.installed?.video"
                  >Seedance ·
                  {{
                    !r.installed.enabled
                      ? "已停用 · "
                      : r.installed.video.stopped
                        ? "已停止接单 · "
                        : ""
                  }}
                  {{ r.installed.video.queued }} 排队 ·
                  {{ r.installed.video.running }} 生成中 ·
                  {{ r.installed.video.uncertain }} 待核对
                  <template v-if="r.installed.video.checkedAt">
                    · 最近查询
                    {{
                      new Date(r.installed.video.checkedAt).toLocaleTimeString()
                    }}</template
                  >
                </small>
              </div>
              <span>{{ r.count == null ? "容量未知" : r.count + " 并发" }}</span>
              <template v-if="r.installed">
                <span
                  >{{ states[r.installed.state] }} · 已安装
                  {{ r.installed.installedWorkers }}</span
                >
                <button
                  class="llm-text"
                  @click="emit('manage', { action: 'configure', id: r.id })"
                >
                  {{ r.installed.video ? "接单与并发" : "调整并发" }}
                </button>
              </template>
              <template v-else>
                <span>{{
                  r.conflict
                    ? "归属冲突"
                    : r.samples
                      ? "已核验样本 " + r.samples
                      : "未观察到核验属性"
                }}</span>
                <router-link :to="resourceLink('hosts', r.host)">查看 Host</router-link>
              </template>
              <div class="account-options">
                <template
                  v-if="
                    r.installed &&
                    !r.installed.verifying &&
                    !['enabling', 'draining'].includes(r.installed.state)
                  "
                >
                  <button
                    v-if="!r.installed.enabled"
                    class="llm-text"
                    @click="emit('manage', { action: 'verify', id: r.id })"
                  >
                    验证上游
                  </button>
                  <button
                    class="llm-text"
                    @click="
                      emit('manage', {
                        action: r.installed.enabled ? 'disable' : 'enable',
                        id: r.id
                      })
                    "
                  >
                    {{ r.installed.enabled ? "停用" : "启用" }}
                  </button>
                </template>
                <button
                  v-if="r.installed?.video"
                  class="llm-text"
                  :aria-label="'查看视频任务 ' + r.host + ' / ' + r.id"
                  @click="journey.videoFor?.(r.host, r.id)"
                >
                  查看视频任务
                </button>
                <button
                  v-else
                  class="llm-text"
                  @click="journey.traceFor({ host: r.host, instance: r.id })"
                >
                  查看全局调用
                </button>
                <button
                  v-if="r.installed && r.local"
                  class="llm-text"
                  @click="emit('connect', { channel: r.local, predecessor: r.id })"
                >
                  按此账号添加
                </button>
                <button
                  v-if="r.canShare && $slots.access"
                  class="llm-text"
                  :aria-expanded="sharing === coordinate(r.host, r.id)"
                  @click="
                    sharing =
                      sharing === coordinate(r.host, r.id)
                        ? ''
                        : coordinate(r.host, r.id)
                  "
                >
                  使用与授权
                </button>
              </div>
            </div>
            <slot
              v-if="r.canShare && sharing === coordinate(r.host, r.id)"
              name="access"
              :service="{
                channel: g.id,
                models: r.models,
                modelsByProtocol: r.modelsByProtocol
              }"
            />
          </template>
          <button
            v-if="g.remaining > 0"
            class="llm-text more"
            @click="filters.expanded.set(g.id, g.visible.length + increment)"
          >
            更多账号 · 剩余 {{ g.remaining }}
          </button>
        </template>
      </div>
    </article>
    <small v-if="connected.length"
      >型号来自配置声明或本次样本。账号并发由多个模型共享，样本和已安装数量不代表空闲容量。
      <router-link :to="resourceLink('overview')">查看资源总览</router-link>
    </small>
  </section>
</template>
<style scoped>
.service-directory {
  display: grid;
  gap: 16px;
  min-width: 0;
  font-size: 14px;
  overflow-wrap: anywhere;
}
.service-directory h2 {
  font-size: 22px;
  letter-spacing: -0.03em;
}
.service-directory h3,
.service-directory p {
  margin: 0;
}
.service-directory h3 {
  font-size: 16px;
}
.service-directory p {
  margin-top: 6px;
  color: var(--rv-text-secondary);
  line-height: 1.6;
}
.service-picker {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(185px, 100%), 1fr));
  gap: 10px;
}
.service-picker button {
  position: relative;
  text-align: left;
  cursor: pointer;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border-strong);
  border-radius: 12px;
  color: inherit;
  font: inherit;
  padding: 18px 30px 18px 16px;
}
.service-picker button:hover {
  color: var(--rv-primary);
  border-color: currentColor;
}
.service-picker svg {
  position: absolute;
  right: 12px;
  top: calc(50% - 7px);
  width: 14px;
}
article {
  padding: 18px 20px 0;
}
.service-line {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
article > header,
.models {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.name {
  flex: 1 1 190px;
  min-width: 0;
}
.service-mark {
  display: grid;
  place-items: center;
  font-size: 19px;
  font-weight: 650;
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
  width: 42px;
  height: 42px;
  border-radius: 13px;
}
small {
  display: block;
  line-height: 1.55;
  margin-top: 4px;
}
.models {
  margin-top: 14px;
  gap: 6px;
  font-size: 12px;
}
.models span {
  background: var(--rv-bg);
  color: var(--rv-text-secondary);
  padding: 5px 9px;
  border-radius: 6px;
}
article > :last-child:not(.accounts) {
  margin-bottom: 18px;
}
.accounts {
  margin-top: 14px;
  border-top: 1px solid var(--rv-border);
}
.disclose {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 12px 0;
  width: 100%;
  font: inherit;
  font-size: 13px;
  color: var(--rv-text-secondary);
  border: 0;
  background: none;
  cursor: pointer;
}
.disclose svg {
  width: 12px;
}
.disclose[aria-expanded="true"] svg {
  transform: rotate(90deg);
}
.more {
  margin-bottom: 14px;
}
.account-row {
  display: grid;
  align-items: center;
  grid-template-columns: minmax(0, 1fr) auto auto auto;
  gap: 16px;
  padding: 12px 0;
  border-top: 1px solid var(--rv-border);
  font-size: 13px;
}
.account-options {
  grid-column: 1/-1;
  display: flex;
  gap: 10px 18px;
  flex-wrap: wrap;
}
@media (max-width: 700px) {
  .account-row {
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 6px 10px;
  }
  article {
    padding-inline: 14px;
  }
}
</style>
