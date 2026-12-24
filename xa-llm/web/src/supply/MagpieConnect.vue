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
import { useWorkspaceApi } from "../shared/api";
import { previewModeKey } from "../shared/context";
import { resourceLink } from "../pages";
import type { Directory } from "./definitions";
import { hostTargetIssue, SupplyFailure, type Management } from "./managed";
import {
  discover,
  gatewayOrigin,
  review,
  saveMagpie,
  titleOf,
  type Catalog,
  type SupplyTarget,
  type Selection
} from "./magpie";
import type { Pair } from "./onboarding";
import { validId, validModel } from "./summary";
import { useReference, magpieResolver } from "../reference/catalog";
import { makers } from "./references";

const props = defineProps<{
  view: Management;
  directory: Directory;
  catalog: Model[];
  personal: boolean;
  base: string;
}>();
const emit = defineEmits<{ close: []; updated: [Management]; changed: [Directory] }>();
const { transport } = useWorkspaceApi();
const demo = inject(previewModeKey, false);
const directory = props.directory,
  host = props.view;
const stage = ref(0),
  busy = ref(false),
  problem = ref(""),
  visible = ref(false);
const url = ref(demo ? "https://magpie.example.com" : ""),
  key = ref(demo ? "demo-only" : "");
const simulation = ref("normal");
const mode = ref<"fixed" | "host">("fixed");
const { snapshot, failed: referenceError } = useReference();
const origin = computed(() =>
  gatewayOrigin(url.value.replace(/\/v1\/messages\/?$/, ""), mode.value === "host")
);
const targetIssue = computed(() =>
  mode.value === "host" ? hostTargetIssue(host, origin.value) : ""
);
const routesHere = computed(() =>
  Object.values(host.apiProviders).filter(
    (c) =>
      (c.addressMode ?? "fixed") === mode.value &&
      new URL(c.endpoint).href === discovered.value?.endpoint
  )
);
const suggest = computed(() =>
  magpieResolver(
    snapshot.value,
    directory,
    props.catalog,
    discovered.value?.endpoint ?? "",
    routesHere.value
  )
);
const confirmed = ref(false);
const batchMaker = ref("");
const batch = ref(new Set<string>());
const changed = () => {
  confirmed.value = false;
};
const discovered = shallowRef<Catalog>();
const query = ref(""),
  focus = ref(""),
  page = ref(0),
  groupPage = ref(0);
const selected = ref<Selection[]>([]);
const saved = ref<string[]>([]);
const outcomes = ref<{ provider: string; target: SupplyTarget; existing: boolean }[]>(
  []
);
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
  if (!demo) key.value = "";
  batch.value.clear();
  confirmed.value = false;
  selected.value = [];
  query.value = "";
  focus.value = "";
  stage.value = 0;
  problem.value = "";
}
watch([url, mode], () => {
  if (stage.value === 0 && !demo) {
    key.value = "";
    problem.value = "";
    confirmed.value = false;
    visible.value = false;
  }
});
async function load() {
  if (!origin.value || targetIssue.value || !/^[!-~]{1,4096}$/.test(key.value)) {
    problem.value =
      targetIssue.value ||
      (!origin.value
        ? "请输入 Magpie 根地址，公网服务使用 HTTPS 443。内网服务请选择由 Host 指定地址。"
        : "请输入有效的 Gateway Key。");
    return;
  }
  problem.value = "";
  busy.value = true;
  visible.value = false;
  try {
    if (demo && simulation.value === "denied") throw new SupplyFailure("magpie_denied");
    const result = await discover(
      props.base,
      life.signal,
      origin.value,
      key.value,
      mode.value === "host",
      transport
    );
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
      [...Object.values(directory.apiProviders), ...routesHere.value]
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
  changed();
  const channel = pick(provider);
  const chosen = channel?.pairs.find((x) => x.upstream === upstream);
  if (channel && chosen) {
    batch.value.delete(upstream);
    channel.pairs = channel.pairs.filter((p) => p !== chosen);
    if (!channel.pairs.length)
      selected.value = selected.value.filter((c) => c.provider !== provider);
    return;
  }
  const pair = suggest.value(provider, upstream, displayName);
  if (channel) channel.pairs.push(pair);
  else selected.value.push({ provider, pairs: [pair], maxParallel: 1 });
}
function selectPage() {
  const provider = current.value?.id;
  if (!provider) return;
  for (const m of choices.value) {
    const choice = pick(provider);
    if ((!choice && selected.value.length >= 10) || (choice?.pairs.length ?? 0) >= 100)
      break;
    if (!choice?.pairs.some((p) => p.upstream === m.id))
      toggle(provider, m.id, m.displayName);
  }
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
    props.personal,
    mode.value
  )
);
const issue = computed(() => plan.value.issues[0]);
const alreadyConnected = computed(
  () =>
    !issue.value &&
    !plan.value.registrations.size &&
    plan.value.entries.length > 0 &&
    plan.value.entries.every((e) => !!e.existing)
);
const allPairs = computed(() => selected.value.flatMap((s) => s.pairs));
const aliases = new Set(props.catalog.flatMap((m) => m.aliases ?? []));
const duplicateIds = computed(() => {
  const result = new Set<string>();
  for (const group of selected.value) {
    const ids = new Set<string>();
    for (const p of group.pairs) {
      if (p.actual && ids.has(p.actual)) result.add(p.actual);
      ids.add(p.actual);
    }
  }
  return result;
});
function reason(p: Pair) {
  if (!p.actual) return "请选择本地身份";
  if (!validModel(p.actual) || aliases.has(p.actual)) return "需要合法实际 ID";
  if (duplicateIds.value.has(p.actual)) return "同一渠道有重复出口";
  if (!validId(p.maker)) return "待确认厂商";
  return "";
}
const unresolved = computed(() => allPairs.value.filter((p) => reason(p)));
const reuse = computed(
  () =>
    new Set(
      allPairs.value
        .map((p) => p.actual)
        .filter((k) => directory.actualModels[k]?.modelProvider)
    ).size
);
const listed = computed(
  () => new Set(allPairs.value.map((p) => p.actual).filter((k) => known.has(k))).size
);
function assignBatch() {
  if (!validId(batchMaker.value)) return;
  for (const p of allPairs.value) {
    if (
      batch.value.has(p.upstream) &&
      !directory.actualModels[p.actual]?.modelProvider
    ) {
      p.maker = batchMaker.value;
      p.makerName = directory.modelProviders[p.maker]?.displayName ?? p.maker;
    }
  }
  batch.value.clear();
  changed();
}
const families = new Map<string, string>();
function prepareReview() {
  families.clear();
  for (const p of allPairs.value)
    families.set(
      p.upstream,
      reason(p) ? "待核对" : directory.modelProviders[p.maker]?.displayName || p.maker
    );
  stage.value = 2;
  confirmed.value = false;
}
function grouped(rows: Pair[]) {
  const map = new Map<string, Pair[]>();
  for (const p of rows) {
    const group = families.get(p.upstream) ?? "待核对";
    const list = map.get(group) ?? [];
    list.push(p);
    map.set(group, list);
  }
  return [...map].sort(([a], [b]) => Number(b === "待核对") - Number(a === "待核对"));
}
// Keep rows in place during manual edits, including the first valid character of a maker ID.
function familyTitle(rows: Pair[]) {
  if (rows.some(reason)) return "待核对";
  const names = new Set(
    rows.map((p) => directory.modelProviders[p.maker]?.displayName || p.maker)
  );
  return names.size === 1 ? [...names][0] : names.size + " 个厂商";
}
function remove(provider: string, p: Pair) {
  toggle(provider, p.upstream, p.displayName ?? p.actual);
  if (!count.value) stage.value = 1;
}
watch(selected, changed, { deep: true });
async function save() {
  if (
    !discovered.value ||
    busy.value ||
    issue.value ||
    unresolved.value.length ||
    !confirmed.value
  )
    return;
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
      transport,
      directory,
      host,
      changed: (d) => emit("changed", d),
      updated: (h) => emit("updated", h),
      progress: (s) => saved.value.push(s),
      complete: (provider, target, existing) => {
        if (demo && simulation.value === "lost" && !existing)
          throw new SupplyFailure("unknown");
        outcomes.value.push({ provider, target, existing });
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
      <p v-if="referenceError" role="status">
        未加载标准目录，请手动核对厂商和实际 ID。
      </p>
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
        <label v-if="!demo"
          >访问方式 · {{ host.hostKey }}
          <select v-model="mode" aria-label="访问方式" :disabled="busy">
            <option value="fixed">固定公网地址</option>
            <option value="host">由 Host 指定地址</option>
          </select>
        </label>
        <label
          >Gateway URL<input
            v-model.trim="url"
            aria-label="Gateway URL"
            :disabled="busy || !!demo"
            :placeholder="
              mode === 'host' ? 'http://magpie:20128' : 'https://magpie.example.com'
            "
            autocomplete="off"
        /></label>
        <small v-if="origin"
          >发现地址 · {{ origin }}/v1/models ｜ 请求地址 ·
          {{ origin }}/v1/messages</small
        >
        <small v-if="targetIssue" class="llm-warning">{{ targetIssue }}</small>
        <small v-else-if="origin.startsWith('http:')" class="llm-warning"
          >Gateway Key 和模型输入将以明文传输。请核对执行 Host 的网络。</small
        >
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
            {{ titleOf(current.id) }}
            <small v-if="titleOf(current.id) !== current.id">{{ current.id }}</small>
          </h3>
          <button type="button" class="llm-text" @click="selectPage">
            选择本页未选型号
          </button>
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
              suggest(current.id, m.id, m.displayName).maker || "待确认厂商"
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
        <div class="summary">
          复用 {{ reuse }} 个 · 新登记或补齐 {{ plan.registrations.size }} 个 · 已登记
          {{ listed }} 个
        </div>
        <div v-if="unresolved.length" class="resolve" role="status">
          <b>{{ unresolved.length }} 个型号需要核对</b>
          <span>勾选同厂商的待确认项后统一指定。也可单独核对或移除。</span>
          <input
            v-model.trim="batchMaker"
            aria-label="批量指定厂商"
            list="magpie-makers"
            placeholder="选择或填写厂商 ID"
          />
          <button
            type="button"
            class="llm-button"
            :disabled="!validId(batchMaker) || !batch.size"
            @click="assignBatch"
          >
            应用到 {{ batch.size }} 项
          </button>
        </div>
        <datalist id="magpie-makers">
          <option v-for="(_, id) in makers" :key="'ref' + id" :value="id" />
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
            <label
              v-if="
                view.requireQualifiedChannels &&
                (entry.choices.length || entry.choice.definition)
              "
              >确认 Magpie 来源渠道
              <select v-model="entry.choice.definition" @change="changed()">
                <option disabled :value="undefined">选择已核对的中转渠道</option>
                <option value=":new">另建独立的 Magpie 渠道</option>
                <option v-for="id in entry.choices" :key="id" :value="id">
                  {{ directory.apiProviders[id].displayName }} · {{ id }}
                </option>
              </select></label
            >
            <small>{{
              entry.existing
                ? "已有账号 · 跳过"
                : entry.registered
                  ? "复用渠道"
                  : "新建渠道"
            }}</small>
            <router-link
              v-if="entry.existing && !issue"
              :to="resourceLink(entry.existing.tab, host.hostKey, entry.existing.id)"
              :aria-label="
                (entry.existing.tab === 'channels' ? '查看渠道账号' : '查看已有账号') +
                ' · ' +
                titleOf(entry.choice.provider)
              "
              @click="close"
              >{{
                entry.existing.tab === "channels" ? "查看渠道账号" : "查看已有账号"
              }}
              <ArrowRight
            /></router-link>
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
          <section
            v-for="[family, items] in grouped(entry.choice.pairs)"
            :key="family"
            class="family"
          >
            <b>{{ familyTitle(items) }} · {{ items.length }}</b>
            <div v-for="p in items" :key="p.upstream" class="mapped">
              <div class="line">
                <input
                  v-if="reason(p) && !directory.actualModels[p.actual]?.modelProvider"
                  v-model="batch"
                  type="checkbox"
                  :value="p.upstream"
                  :aria-label="'批量处理 ' + p.upstream"
                />
                <strong>{{
                  directory.actualModels[p.actual]?.displayName ||
                  p.displayName ||
                  p.actual
                }}</strong>
                <small
                  >{{
                    reason(p) || (directory.actualModels[p.actual] ? "复用" : "新型号")
                  }}
                  <template v-if="p.actual">
                    · {{ known.has(p.actual) ? "已登记" : "未登记" }}</template
                  ></small
                >
                <button
                  type="button"
                  class="llm-text"
                  :aria-label="'移除 ' + p.upstream"
                  @click="remove(entry.choice.provider, p)"
                >
                  移除
                </button>
              </div>
              <details :open="family === '待核对' || !!reason(p)">
                <summary>{{ p.actual || "选择实际型号" }} → {{ p.upstream }}</summary>
                <div class="identity">
                  <span
                    >{{ p.upstream
                    }}<small v-if="p.actual"
                      >{{
                        Object.hasOwn(directory.actualModels, p.actual)
                          ? "已登记"
                          : "将登记"
                      }}
                      · {{ known.has(p.actual) ? "已登记" : "未登记" }}</small
                    ></span
                  >
                  <label
                    >实际模型 ID<input
                      :value="p.actual"
                      :aria-label="p.upstream + ' 实际模型 ID'"
                      list="magpie-models"
                      @input="
                        setActual(p, ($event.target as HTMLInputElement).value.trim())
                      "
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
              </details>
            </div>
          </section>
        </section>
        <p v-if="alreadyConnected" class="note">
          所选型号均已配置账号，本次无需保存。要使用另一把 Gateway
          Key，请在对应渠道下选择「添加账号」。
        </p>
        <p v-else-if="!unresolved.length" class="note">
          新增 {{ plan.makers.size }} 个厂商、{{ plan.registrations.size }} 个型号、{{
            plan.entries.filter((e) => !e.registered).length
          }}
          个渠道和
          {{ plan.entries.filter((e) => !e.existing).length }}
          个实例。每个实例单独保存密钥，换密钥时分别更新。新实例默认停用，启用账号和分配用户组需另行操作。
        </p>
        <p v-if="personal && plan.registrations.size" class="note">
          新登记的厂商归属会锁定，请确认型号用途和数据权限。现有分组及 Key
          不会由向导修改。
        </p>
        <p v-for="msg in plan.issues" :key="msg" class="llm-warning" role="alert">
          {{ msg }}
        </p>
        <label v-if="!alreadyConnected" class="confirm"
          ><input
            v-model="confirmed"
            type="checkbox"
            aria-label="已核对网关与资源使用条件"
          />
          已核对网关、型号、账号范围及资源使用条件</label
        >
      </template>
      <template v-else>
        <h3>{{ busy ? "正在保存…" : problem ? "接入已停止" : "接入完成" }}</h3>
        <div v-for="r in outcomes" :key="r.provider" class="result">
          <b>{{ titleOf(r.provider) }}</b
          ><span>{{
            r.existing ? "已有账号 · 已跳过" : "已创建 · 停用 · 额度保护未开启"
          }}</span>
          <router-link
            v-if="!busy"
            :to="resourceLink(r.target.tab, host.hostKey, r.target.id)"
            @click="close"
            >{{ r.target.tab === "channels" ? "查看渠道账号" : "查看实例" }}
            <ArrowRight
          /></router-link>
        </div>
        <div v-if="!busy && !problem" class="links">
          <router-link :to="resourceLink('actual-models')" @click="close"
            >查看模型库</router-link
          >
          <router-link v-if="personal" :to="resourceLink('model-groups')" @click="close"
            >配置用户组</router-link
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
          :disabled="busy || !!targetIssue"
        >
          <Connection />{{ busy ? "正在读取…" : "发现可用渠道" }}
        </button>
        <template v-if="stage === 1">
          <button class="llm-button" @click="reset">更换网关</button>
          <button class="solid-action" :disabled="!count" @click="prepareReview">
            下一步
          </button>
        </template>
        <template v-if="stage === 2">
          <button class="llm-button" @click="stage = 1">上一步</button>
          <button v-if="alreadyConnected" class="solid-action" @click="close">
            完成
          </button>
          <button
            v-else
            class="solid-action"
            :disabled="!!issue || !confirmed || !!unresolved.length"
            @click="save"
          >
            确认添加供给
          </button>
        </template>
      </div>
    </template>
  </ElDialog>
</template>

<style scoped>
.summary,
.resolve,
.family > b {
  display: block;
  background: var(--rv-bg);
  border-radius: 8px;
  padding: 10px 12px;
  font-size: 13px;
}
.family {
  display: grid;
  gap: 6px;
  margin-top: 10px;
}
.resolve,
.line,
.confirm {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}
.resolve input {
  max-width: 200px;
}
.line strong {
  flex: 1;
  min-width: 130px;
  overflow-wrap: anywhere;
}
.mapped {
  padding: 8px;
  border-bottom: 1px solid var(--rv-border);
}
.mapped summary {
  font-size: 12px;
  overflow-wrap: anywhere;
  margin-top: 4px;
}
.confirm {
  font-weight: 600;
}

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
