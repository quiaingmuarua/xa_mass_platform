<script setup lang="ts">
import { computed, inject, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { ElDialog } from "element-plus";
import {
  Check,
  ArrowRight,
  Search,
  Connection,
  View,
  Hide
} from "@element-plus/icons-vue";
import type { Model } from "../shared/observations";
import { demoKey } from "../preview/key";
import { resourceLink } from "../pages";
import type { Directory } from "./definitions";
import { SupplyFailure, type Management } from "./managed";
import {
  discover,
  gatewayOrigin,
  review,
  saveMagpie,
  titleOf,
  type Catalog,
  type Selection
} from "./magpie";
import type { Pair } from "./onboarding";

const props = defineProps<{
  view: Management;
  directory: Directory;
  catalog: Model[];
  personal: boolean;
  base: string;
}>();
const emit = defineEmits<{ close: []; updated: [Management]; changed: [Directory] }>();
const demo = inject(demoKey, null);
const directory = props.directory,
  host = props.view;
const stage = ref(0),
  busy = ref(false),
  problem = ref(""),
  visible = ref(false);
const url = ref(demo ? "https://magpie.example.com" : ""),
  key = ref(demo ? "demo-only" : "");
const simulation = ref("normal");
const origin = computed(() => gatewayOrigin(url.value));
const discovered = shallowRef<Catalog>();
const query = ref(""),
  focus = ref(""),
  page = ref(0),
  groupPage = ref(0);
const selected = ref<Selection[]>([]);
const saved = ref<string[]>([]);
const outcomes = ref<{ provider: string; id: string; existing: boolean }[]>([]);
const life = new AbortController();
function exit() {
  life.abort();
  key.value = "";
  visible.value = false;
}
onBeforeUnmount(exit);
function close() {
  if (busy.value && stage.value === 3) return;
  exit();
  emit("close");
}
function reset() {
  discovered.value = undefined;
  selected.value = [];
  query.value = "";
  focus.value = "";
  stage.value = 0;
  problem.value = "";
}
watch([url, key], () => {
  if (stage.value === 0) reset();
});
async function load() {
  if (!origin.value || !/^[!-~]{1,4096}$/.test(key.value)) {
    problem.value = "请输入公网 HTTPS 根地址和有效的 Gateway Key。";
    return;
  }
  problem.value = "";
  busy.value = true;
  visible.value = false;
  try {
    if (demo && simulation.value === "denied") throw new SupplyFailure("magpie_denied");
    const result = demo
      ? demo.discoverMagpie(origin.value)
      : await discover(props.base, life.signal, origin.value, key.value);
    if (life.signal.aborted) return;
    discovered.value = result;
    focus.value = result.providers[0].id;
    stage.value = 1;
  } catch (error) {
    problem.value =
      error instanceof SupplyFailure
        ? error.message
        : "目录读取失败，请核对网络和服务版本。";
  } finally {
    busy.value = false;
  }
}
const missing = computed(() => {
  const data = discovered.value;
  if (!data) return [];
  const names = new Set(data.providers.flatMap((p) => p.models.map((m) => m.id)));
  return [
    ...new Set(
      Object.values(directory.apiProviders)
        .filter((c) => c.endpoint === data.endpoint)
        .flatMap((c) => Object.values(c.modelMapping))
        .filter((id) => !names.has(id))
    )
  ];
});
const matches = computed(() => {
  const term = query.value.trim().toLowerCase();
  const all = discovered.value?.providers ?? [];
  if (!term) return all;
  return all
    .map((p) =>
      (titleOf(p.id) + " " + p.id).toLowerCase().includes(term)
        ? p
        : {
            id: p.id,
            models: p.models.filter((m) =>
              (m.id + " " + m.displayName).toLowerCase().includes(term)
            )
          }
    )
    .filter((p) => p.models.length);
});
const groups = computed(() =>
  matches.value.slice(groupPage.value * 12, groupPage.value * 12 + 12)
);
const current = computed(
  () => groups.value.find((p) => p.id === focus.value) ?? groups.value[0]
);
const choices = computed(
  () => current.value?.models.slice(page.value * 16, page.value * 16 + 16) ?? []
);
watch(query, () => {
  page.value = 0;
  groupPage.value = 0;
});
watch([focus, groupPage], () => {
  page.value = 0;
});
function pick(id: string) {
  return selected.value.find((c) => c.provider === id);
}
const count = computed(() => selected.value.reduce((n, c) => n + c.pairs.length, 0));
function toggle(provider: string, upstream: string, displayName: string) {
  const channel = pick(provider);
  const chosen = channel?.pairs.find((x) => x.upstream === upstream);
  if (channel && chosen) {
    channel.pairs = channel.pairs.filter((p) => p !== chosen);
    if (!channel.pairs.length)
      selected.value = selected.value.filter((c) => c.provider !== provider);
    return;
  }
  const actual = upstream.slice(provider.length + 1);
  const maker = directory.actualModels[actual]?.modelProvider ?? "";
  const pair = { upstream, actual, maker, makerName: maker, displayName };
  if (channel) channel.pairs.push(pair);
  else selected.value.push({ provider, pairs: [pair], maxParallel: 1 });
}
const known = new Set(props.catalog.map((m) => m.modelId));
function setActual(p: Pair, actual: string) {
  p.actual = actual;
  p.maker = directory.actualModels[actual]?.modelProvider ?? "";
  p.makerName = p.maker;
}
const plan = computed(() =>
  review(
    selected.value,
    discovered.value?.endpoint ?? "",
    directory,
    host,
    props.catalog,
    props.personal
  )
);
const issue = computed(() => plan.value.issues[0]);
async function save() {
  if (!discovered.value || busy.value || issue.value) return;
  const checked = plan.value;
  const secret = key.value;
  stage.value = 3;
  key.value = "";
  visible.value = false;
  busy.value = true;
  problem.value = "";
  try {
    if (
      props.directory.revision !== directory.revision ||
      props.view.revision !== host.revision ||
      props.view.hostKey !== host.hostKey
    )
      throw new SupplyFailure("revision_conflict");
    await saveMagpie(checked, discovered.value.endpoint, secret, {
      base: props.base,
      signal: life.signal,
      demo,
      directory,
      host,
      changed: (d) => emit("changed", d),
      updated: (h) => emit("updated", h),
      progress: (s) => saved.value.push(s),
      complete: (provider, id, existing) => {
        if (demo && simulation.value === "lost" && !existing)
          throw new SupplyFailure("unknown");
        outcomes.value.push({ provider, id, existing });
      }
    });
  } catch (error) {
    problem.value =
      error instanceof SupplyFailure ? error.message : "保存结果未确认，请刷新核对。";
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <ElDialog
    :model-value="true"
    class="xa-detail xa-form-dialog"
    :width="stage === 0 ? 'min(536px,96vw)' : 'min(880px,96vw)'"
    top="min(5vh,42px)"
    :title="['连接 Magpie', '选择渠道与模型', '确认供给', '接入结果'][stage]"
    :close-on-click-modal="false"
    :before-close="close"
    :show-close="!busy || stage === 0"
  >
    <div class="llm mp">
      <div class="steps">
        <span
          v-for="(label, i) in ['连接', '选择', '确认', '完成']"
          :key="label"
          :class="{ on: i === stage, done: i < stage }"
        >
          <b
            ><Check v-if="i < stage" /><template v-else>{{ i + 1 }}</template></b
          >{{ label }}
        </span>
      </div>
      <form v-if="stage === 0" id="magpie-form" @submit.prevent="load">
        <p v-if="demo" class="note">本地演示使用模拟凭据和目录，无需输入真实密钥。</p>
        <label v-if="demo"
          >模拟场景
          <select v-model="simulation" aria-label="模拟场景">
            <option value="normal">正常接入</option>
            <option value="denied">无权读取目录</option>
            <option value="lost">首个新实例保存后响应丢失</option>
          </select>
        </label>
        <label
          >Gateway URL<input
            v-model.trim="url"
            aria-label="Gateway URL"
            :disabled="busy || !!demo"
            placeholder="https://magpie.example.com"
            autocomplete="off"
        /></label>
        <label
          >Gateway Key
          <span class="secret">
            <input
              v-model="key"
              aria-label="Gateway Key"
              :type="visible ? 'text' : 'password'"
              :disabled="busy || !!demo"
              autocomplete="off"
              maxlength="4096"
              placeholder="输入网关访问密钥"
            />
            <button
              type="button"
              class="llm-text"
              :aria-label="visible ? '隐藏密钥' : '显示密钥'"
              @click="visible = !visible"
            >
              <Hide v-if="visible" /><View v-else />
            </button> </span
        ></label>
        <p>
          请核对目标地址。仅向该网关读取当前密钥允许的模型目录，不发起推理、不保存凭据。
        </p>
      </form>
      <template v-else-if="stage === 1">
        <label class="search"
          ><Search /><input
            v-model="query"
            placeholder="搜索渠道或模型"
            aria-label="搜索 Magpie 渠道或模型"
        /></label>
        <small
          >发现 {{ discovered?.providers.length }} 个渠道 · 已排除
          {{ discovered?.excluded }} 条非直连、重复或无效记录</small
        >
        <p v-if="missing.length" class="note">
          同地址已有 {{ missing.length }} 个上游型号未出现在本次目录中，包括
          {{ missing.slice(0, 3).join("、") }}。请核对密钥范围，已保存的配置不会删除。
        </p>
        <div class="channels">
          <button
            v-for="p in groups"
            :key="p.id"
            class="channel"
            :aria-pressed="current?.id === p.id"
            @click="focus = p.id"
          >
            <b
              class="service-icon"
              :data-tone="['copilot', 'gemini', 'codex'].indexOf(p.id)"
              >{{ p.id.slice(0, 2).toUpperCase() }}</b
            >
            <span
              >{{ titleOf(p.id)
              }}<small
                >{{ p.models.length }} 个模型
                <strong v-if="pick(p.id)"
                  >· 已选 {{ pick(p.id)?.pairs.length }}</strong
                ></small
              ></span
            >
          </button>
        </div>
        <div v-if="matches.length > 12" class="pager">
          <button class="llm-text" :disabled="!groupPage" @click="groupPage--">
            上一组渠道
          </button>
          <button
            class="llm-text"
            :disabled="(groupPage + 1) * 12 >= matches.length"
            @click="groupPage++"
          >
            下一组渠道
          </button>
        </div>
        <template v-if="current">
          <h3>
            {{ titleOf(current.id) }} <small>{{ current.id }}</small>
          </h3>
          <label v-for="m in choices" :key="m.id" class="model">
            <input
              type="checkbox"
              :aria-label="m.id"
              :checked="!!pick(current.id)?.pairs.some((p) => p.upstream === m.id)"
              :disabled="
                (!pick(current.id) && selected.length >= 10) ||
                ((pick(current.id)?.pairs.length ?? 0) >= 100 &&
                  !pick(current.id)?.pairs.some((p) => p.upstream === m.id))
              "
              @change="toggle(current.id, m.id, m.displayName)"
            />
            <span
              >{{ m.displayName }}<small>{{ m.id }}</small></span
            >
            <small>{{
              directory.actualModels[m.id.slice(current.id.length + 1)]
                ?.modelProvider || "待确认厂商"
            }}</small>
          </label>
          <div v-if="current.models.length > 16" class="pager">
            <button class="llm-text" :disabled="!page" @click="page--">上一页</button
            >{{ page + 1 }} / {{ Math.ceil(current.models.length / 16) }}
            <button
              class="llm-text"
              :disabled="(page + 1) * 16 >= current.models.length"
              @click="page++"
            >
              下一页
            </button>
          </div>
        </template>
        <p v-else>没有匹配的渠道或模型。</p>
        <small
          >每次最多 10 个渠道，每个渠道最多 100 个型号。勾选型号即选中对应渠道。</small
        >
      </template>
      <template v-else-if="stage === 2">
        <strong>{{ host.hostKey }} · {{ discovered?.endpoint }}</strong>
        <p>
          请确认每种渠道只有一个参与执行的账号，且已关闭 Magpie
          跨渠道回退。多个实例可能共享订阅或密钥限额。
        </p>
        <datalist id="magpie-makers">
          <option v-for="(m, id) in directory.modelProviders" :key="id" :value="id">
            {{ m.displayName }}
          </option>
        </datalist>
        <datalist id="magpie-models">
          <option v-for="(_, id) in directory.actualModels" :key="id" :value="id" />
        </datalist>
        <section
          v-for="entry in plan.entries"
          :key="entry.choice.provider"
          class="review"
        >
          <header>
            <h3>{{ titleOf(entry.choice.provider) }}</h3>
            <small>{{
              entry.existing
                ? "已有账号 · 跳过"
                : entry.registered
                  ? "复用渠道"
                  : "新建渠道"
            }}</small>
            <label v-if="!entry.existing"
              >并发副本
              <input
                v-model.number="entry.choice.maxParallel"
                :aria-label="entry.choice.provider + ' 并发副本'"
                type="number"
                min="1"
                max="15000"
            /></label>
          </header>
          <div v-for="p in entry.choice.pairs" :key="p.upstream" class="identity">
            <span
              >{{ p.upstream
              }}<small
                >{{
                  Object.hasOwn(directory.actualModels, p.actual) ? "已登记" : "将登记"
                }}
                · {{ known.has(p.actual) ? "已上架" : "未上架" }}</small
              ></span
            >
            <label
              >实际模型 ID<input
                :value="p.actual"
                :aria-label="p.upstream + ' 实际模型 ID'"
                list="magpie-models"
                @input="setActual(p, ($event.target as HTMLInputElement).value.trim())"
            /></label>
            <label
              >模型厂商 ID<input
                v-model.trim="p.maker"
                :aria-label="p.upstream + ' 模型厂商 ID'"
                :disabled="!!directory.actualModels[p.actual]?.modelProvider"
                list="magpie-makers"
                placeholder="选择或填写厂商"
                @input="p.makerName = ''"
            /></label>
            <label v-if="!directory.actualModels[p.actual]"
              >型号显示名<input v-model.trim="p.displayName" maxlength="128"
            /></label>
          </div>
        </section>
        <p class="note">
          新增 {{ plan.makers.size }} 个厂商、{{ plan.registrations.size }} 个型号、{{
            plan.entries.filter((e) => !e.registered).length
          }}
          个渠道和
          {{ plan.entries.filter((e) => !e.existing).length }}
          个实例。每个实例单独保存密钥，换密钥时分别更新。新实例默认停用，上架与授权需另行操作。
        </p>
        <p v-if="personal && plan.registrations.size" class="note">
          新登记的厂商归属会锁定，请确认型号用途和数据权限。现有分组及 Key
          不会由向导修改。
        </p>
        <p v-if="issue" class="llm-warning">{{ issue }}</p>
      </template>
      <template v-else>
        <h3>{{ busy ? "正在保存…" : problem ? "接入已停止" : "接入完成" }}</h3>
        <div v-for="r in outcomes" :key="r.id" class="result">
          <b>{{ titleOf(r.provider) }}</b
          ><span>{{
            r.existing ? "已有账号 · 已跳过" : "已创建 · 停用 · 额度保护未开启"
          }}</span>
          <router-link
            v-if="!busy"
            :to="resourceLink('instances', host.hostKey, r.id)"
            @click="close"
            >查看实例 <ArrowRight
          /></router-link>
        </div>
        <div v-if="!busy && !problem" class="links">
          <router-link :to="resourceLink('actual-models')" @click="close"
            >查看模型库</router-link
          >
          <router-link v-if="personal" :to="resourceLink('model-groups')" @click="close"
            >配置模型分组</router-link
          >
        </div>
        <details v-if="saved.length" :open="!!problem">
          <summary>已确认保存 {{ saved.length }} 项定义或引用</summary>
          <p v-for="s in saved" :key="s">{{ s }}</p>
        </details>
        <p v-if="problem">
          未确认的操作可能已经生效。关闭后先刷新并核对渠道、引用和实例，已完成的步骤会保留。
        </p>
        <p v-else-if="!busy">
          在实例详情中确认后启用。需要发布模型或调整分组的，请另行核对用户范围和用途。
        </p>
      </template>
      <p v-if="problem" role="alert" class="llm-warning">{{ problem }}</p>
    </div>
    <template #footer>
      <div class="detail-actions mp-actions">
        <small v-if="stage === 1"
          >{{ selected.length }} 个渠道 · 已选 {{ count }} 个型号</small
        >
        <small v-if="stage === 2"
          >{{ plan.actualCount }} 个实际模型 · 新增 {{ plan.seats }} 个副本</small
        >
        <button class="llm-text" :disabled="busy && stage === 3" @click="close">
          {{ stage === 3 ? (problem ? "关闭并刷新" : "完成") : "取消" }}
        </button>
        <button
          v-if="stage === 0"
          type="submit"
          form="magpie-form"
          class="solid-action"
          :disabled="busy"
        >
          <Connection />{{ busy ? "正在读取…" : "发现可用渠道" }}
        </button>
        <template v-if="stage === 1">
          <button class="llm-button" @click="reset">更换网关</button>
          <button class="solid-action" :disabled="!count" @click="stage = 2">
            下一步
          </button>
        </template>
        <template v-if="stage === 2">
          <button class="llm-button" @click="stage = 1">上一步</button>
          <button class="solid-action" :disabled="!!issue" @click="save">
            确认添加供给
          </button>
        </template>
      </div>
    </template>
  </ElDialog>
</template>

<style scoped>
.mp {
  display: grid;
  gap: 14px;
  overflow-wrap: anywhere;
}
.steps,
.steps span,
.secret,
.review header,
.model,
.result,
.pager,
.review header label {
  display: flex;
  align-items: center;
  gap: 10px;
}
.steps {
  justify-content: space-between;
  gap: 5px;
  margin-bottom: 6px;
}
.steps span {
  font-size: 13px;
  color: var(--rv-text-secondary);
  gap: 6px;
}
.steps b {
  display: grid;
  place-items: center;
  width: 24px;
  height: 24px;
  border: 1px solid var(--rv-border);
  border-radius: 50%;
  font-size: 12px;
}
.steps .on,
.steps .done,
.mp strong,
.mp a {
  color: var(--rv-primary);
}
.steps .on b,
.steps .done b {
  background: var(--rv-primary);
  color: white;
  border-color: transparent;
}
.mp label,
.mp small {
  display: grid;
  gap: 6px;
}
.mp small,
.mp p,
.detail-actions small {
  color: var(--rv-text-secondary);
  font-size: 13px;
  line-height: 1.55;
  margin: 0;
}
.mp .llm-warning {
  color: var(--el-color-danger);
}
.mp h3 {
  font-size: 16px;
  margin: 0;
}
.mp h3 small {
  display: inline;
  font-weight: 400;
}
.mp select,
.mp input:not([type="checkbox"]) {
  font: inherit;
  width: 100%;
  min-width: 0;
  height: 38px;
  padding: 0 11px;
  box-sizing: border-box;
  color: var(--rv-text);
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
}
.mp input:focus {
  outline: 2px solid var(--rv-primary);
}
.mp input:disabled {
  color: var(--rv-text-secondary);
}
.mp form {
  display: grid;
  gap: 18px;
}
.note,
.review {
  padding: 14px;
  border-radius: 10px;
  background: var(--rv-primary-soft);
}
.review {
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
}
.secret,
.search {
  position: relative;
}
.secret button,
.search svg {
  position: absolute;
  right: 12px;
}
.mp .secret input,
.mp .search input {
  padding-right: 42px;
}
.search svg {
  top: 10px;
}
.mp svg,
.detail-actions svg {
  width: 16px;
  height: 16px;
  vertical-align: middle;
}
.channels {
  display: grid;
  gap: 10px;
  grid-template-columns: repeat(3, minmax(0, 1fr));
}
.channel {
  padding: 12px;
  display: flex;
  text-align: left;
  align-items: center;
  gap: 10px;
  background: var(--rv-surface);
  color: var(--rv-text);
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  cursor: pointer;
  font-size: 14px;
}
.channel[aria-pressed="true"] {
  border-color: var(--rv-primary);
  background: var(--rv-primary-soft);
}
.channel:hover,
.model:hover {
  background: var(--rv-primary-soft);
}
.channel small {
  display: block;
  margin-top: 4px;
}
.mp .model {
  display: flex;
  gap: 12px;
  cursor: pointer;
  padding: 9px;
  margin: -6px 0;
  border-radius: 8px;
}
.model span,
.result b {
  flex: 1;
  min-width: 0;
}
.model input {
  width: 17px;
  height: 17px;
  accent-color: var(--rv-primary);
}
.pager {
  justify-content: center;
}
.review header,
.result {
  flex-wrap: wrap;
}
.mp .review header label {
  display: flex;
  gap: 8px;
  margin-left: auto;
}
.review header input[type="number"] {
  max-width: 86px;
}
.identity {
  display: grid;
  grid-template-columns: 1fr 1.1fr 0.8fr;
  gap: 10px;
  align-items: end;
  padding-top: 12px;
  margin-top: 12px;
  border-top: 1px solid var(--rv-border);
}
.identity label {
  min-width: 0;
  font-size: 13px;
}
.identity span {
  padding-bottom: 2px;
}
.links,
.mp-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.mp-actions {
  justify-content: flex-end;
}
.detail-actions small {
  margin-right: auto;
}
.mp summary {
  cursor: pointer;
}
@media (max-width: 700px) {
  .channels {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .identity {
    grid-template-columns: 1fr;
  }
  .identity span {
    grid-column: 1/-1;
  }
  .channel {
    padding: 8px;
    gap: 6px;
  }
  .channel .service-icon {
    display: none;
  }
  .mp-actions {
    gap: 8px;
  }
  .detail-actions small {
    text-align: left;
    width: 100%;
  }
}
</style>
