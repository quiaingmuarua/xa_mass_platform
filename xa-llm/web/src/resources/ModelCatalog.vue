<script setup lang="ts">
import {
  destinationFor,
  supports,
  protocolLabel,
  type ConsumptionTarget
} from "../consumption/access";
import { useJourney } from "../shared/journey";
import { computed, ref, toRefs, watch } from "vue";
import {
  eligible,
  useKeys,
  groupOffers as offersFor,
  groupModelsList,
  priceRange,
  quoteFor,
  pendingMaker,
  type ConsumptionGroup
} from "../consumption/keys";
import {
  ArrowRight,
  Search,
  Grid,
  List,
  ChatLineRound,
  Reading,
  RefreshRight,
  Key,
  TopRight
} from "@element-plus/icons-vue";
import { ElDrawer } from "element-plus";
import { useRoute, useRouter } from "vue-router";
import { resourceLink } from "../pages";
import type { ChatCatalog } from "../chat/source";
import {
  modelSources,
  type Configuration,
  type Observation
} from "../shared/observations";
import CopyValue from "../shared/CopyValue.vue";
import PriceTable from "../shared/PriceTable.vue";
import { priceSummary, freePrice } from "../shared/pricing";

import ModelCover from "../reference/ModelCover.vue";
import ModelTags from "../reference/ModelTags.vue";
import ModelStats from "../reference/ModelStats.vue";
import ModelFacts from "../reference/ModelFacts.vue";
import { useModelProfile } from "../reference/profile";

const props = defineProps<{
  manage: boolean;
  base: string;
  catalog: ChatCatalog;
  config?: Configuration;
  observe: boolean;
  sample?: Observation["sample"];
}>();
const emit = defineEmits<{
  refresh: [];
}>();
const profile = useModelProfile(props.manage);
const selection = ref("");
const actionError = ref("");
watch([selection, () => props.catalog], () => {
  actionError.value = "";
});
const {
  keys,
  fixed,
  summary,
  official,
  visible: memberships,
  scope: groupId,
  forKey,
  select,
  membership,
  authorization,
  recall,
  choices,
  prices,
  groupGap,
  load,
  run,
  error,
  busy
} = useKeys(props.base);
const refresh = () => run(load);
watch(
  () => props.catalog,
  (catalog) => {
    if (catalog.consumptionEnabled) void refresh();
  },
  { immediate: true }
);
const key = computed(() => keys.value.find((k) => k.keyId === selection.value));
// Until a Key is selected, display free access only when every eligible channel is free.
const includedGroups = computed(() =>
  memberships.value.filter((g) => !groupId.value || g.groupIdentity === groupId.value)
);
const offerings = computed(() => {
  const byModel = new Map<string, ConsumptionGroup[]>();
  for (const g of includedGroups.value)
    for (const model of groupModelsList(g)) {
      if (!byModel.has(model)) byModel.set(model, []);
      byModel.get(model)!.push(g);
    }
  return byModel;
});
const groupOffers = computed(() => {
  const offers = new Map<
    string,
    { free: boolean; messages: boolean; responses: boolean }
  >();
  for (const channel of fixed
    ? includedGroups.value.flatMap((g) => Object.values(g.channels))
    : Object.values(choices.value)) {
    for (const id of Object.keys(channel.models)) {
      offers.set(id, {
        free:
          freePrice(prices.value[id]?.rates, channel.multiplier) &&
          offers.get(id)?.free !== false,
        messages: supports(channel, id) || !!offers.get(id)?.messages,
        responses:
          supports(channel, id, "openai_responses") || !!offers.get(id)?.responses
      });
    }
  }
  return offers;
});
function target(id: string) {
  return key.value && eligible(key.value, forKey(key.value), id);
}
const sources = computed(() => modelSources(props.sample));
const journey = useJourney();
const {
  query,
  filter,
  list,
  maker,
  group: groupFilter
} = toRefs(journey.filters.models);
const activeChat = ref<ConsumptionTarget>();
const chatOptions = computed(
  () => activeChat.value && select(props.catalog, activeChat.value)
);
function startChat(model: string, group = groupId.value, keyId = selection.value) {
  if (busy.value || error.value) return;
  const goal = { model, group: group || undefined, keyId: keyId || undefined };
  const result = select(props.catalog, goal);
  actionError.value = result.reason;
  if (result.state === "unavailable") return;
  if (result.state === "choose-key") {
    activeChat.value = goal;
    return;
  }
  activeChat.value = undefined;
  if (result.state === "create-key") {
    const protocol = result.offers.some((o) =>
      o.protocols.includes("anthropic_messages")
    )
      ? "messages"
      : "responses";
    journey.createFor({
      model,
      destination: "playground",
      protocol,
      group: result.offers[0].group?.groupIdentity
    });
    return;
  }
  journey.play(
    result.selected
      ? destinationFor(model, result.selected, authorization.value)
      : { model }
  );
}
const route = useRoute();
const router = useRouter();
watch(
  () => route.query.keyId,
  (id) => {
    selection.value = typeof id === "string" ? id : "";
  },
  { immediate: true }
);
watch(
  [key, groupFilter, () => route.query.group, memberships],
  () => {
    if (!fixed) return;
    groupId.value =
      key.value?.groupIdentity || String(route.query.group || groupFilter.value || "");
  },
  { immediate: true }
);
function selectGroup(event: Event) {
  groupFilter.value = (event.target as HTMLSelectElement).value;
  selection.value = "";
  maker.value = "";
  filter.value = "全部模型";
  if (route.query.group || route.query.keyId) void router.replace("/llm/");
}
function inspect(event: MouseEvent, id: string) {
  if (
    (event.target as Element).closest("a, button") ||
    window.getSelection()?.toString()
  )
    return;
  void router.push({
    path: "/llm/",
    query: {
      model: id,
      group: groupId.value || undefined,
      keyId: selection.value || undefined
    }
  });
}
const models = computed(() => {
  const grants = props.catalog.consumptionEnabled
    ? new Set(
        props.catalog.models.filter(
          (id) => groupOffers.value.has(id) && (!selection.value || target(id))
        )
      )
    : new Set(props.catalog.models);
  const playground = new Set(props.catalog.playgroundModels);
  const settings = new Map(props.config?.models.map((m) => [m.modelId, m]));
  const scope = props.catalog.consumptionEnabled
    ? grants
    : new Set([...settings.keys(), ...grants]);
  return Array.from(scope, (id) => {
    const item = settings.get(id);
    const aliases = item?.aliases ?? props.catalog.aliases?.[id] ?? [];
    const maker =
      item?.modelProvider ??
      (Object.hasOwn(props.catalog.modelProviders ?? {}, id)
        ? props.catalog.modelProviders?.[id]
        : undefined);
    const video = !!props.catalog.videoModels?.includes(id);
    const channel = target(id);
    const offer = groupOffers.value.get(id);
    const hasMessages = channel
      ? supports(choices.value[channel], id)
      : !!offer?.messages;
    const hasResponses = channel
      ? supports(choices.value[channel], id, "openai_responses")
      : !!offer?.responses;
    const responses = hasResponses && !hasMessages;
    return {
      id,
      aliases,
      offered: offerings.value.get(id) ?? [],
      maker,
      video,
      title: props.catalog.modelDisplayNames?.[id],
      makerName: maker && (props.catalog.providerDisplayNames?.[maker] || maker),
      profile: profile(
        id,
        maker,
        video,
        fixed ? official.value[id] : prices.value[id],
        props.catalog.modelProfiles?.[id]
      ),
      allowed: grants.has(id),
      playground: (!fixed || hasMessages || hasResponses) && playground.has(id),
      responses,
      hasResponses,
      channel
    };
  });
});
const groups = computed<Record<string, typeof models.value>>(() => ({
  全部模型: models.value,
  ...(models.value.some((m) => m.video)
    ? {
        文本: models.value.filter((m) => !m.video),
        视频: models.value.filter((m) => m.video)
      }
    : {}),
  ...(props.observe && !props.catalog.consumptionEnabled
    ? { 本人已授权: models.value.filter((m) => m.allowed) }
    : {})
}));
const visible = computed(() => {
  const search = query.value.trim().toLowerCase();
  const matches = (groups.value[filter.value] ?? models.value).filter(
    (m) =>
      (!maker.value || maker.value === m.maker) &&
      [
        m.id,
        m.maker ?? "",
        props.catalog.modelDisplayNames?.[m.id] ?? "",
        props.catalog.providerDisplayNames?.[m.maker ?? ""] ?? "",
        m.profile.facts.family ?? "",
        ...m.profile.tags,
        ...m.aliases
      ].some((id) => id.toLowerCase().includes(search))
  );
  // Give each maker a first appearance before showing more variants in the gallery.
  if (maker.value || !props.catalog.consumptionEnabled) return matches;
  const seen = new Set<string>();
  const first: typeof matches = [],
    rest: typeof matches = [];
  for (const m of matches) {
    (seen.has(m.maker ?? "") ? rest : first).push(m);
    seen.add(m.maker ?? "");
  }
  return first.concat(rest);
});

const makers = computed(() => [
  ...new Set(models.value.flatMap((m) => (m.maker ? [m.maker] : [])))
]);
watch(selection, () => {
  if (maker.value && !makers.value.includes(maker.value)) maker.value = "";
  if (!Object.hasOwn(groups.value, filter.value)) filter.value = "全部模型";
});
const detail = computed(() => models.value.find((m) => m.id === route.query.model));
const quotes = computed(() => {
  const model = detail.value;
  if (fixed || !model?.allowed || model.video) return [];
  return Object.entries(choices.value).filter(
    ([id, c]) =>
      (!key.value || model.channel === id) && Object.hasOwn(c.models, model.id)
  );
});
function guide(
  model: (typeof models.value)[number],
  client?: "codex" | "claude",
  identity = groupId.value
) {
  return {
    path: "/llm/guide",
    query: {
      model: model.id,
      client: client ?? (model.responses ? "codex" : undefined),
      group: identity || undefined,
      keyId: key.value?.keyId
    }
  };
}
</script>
<template>
  <section class="catalog" :class="{ compact: list }">
    <header class="llm-heading">
      <div class="catalog-title">
        <h2>模型广场</h2>
        <label
          v-if="fixed && (memberships.length > 1 || groupId || selection)"
          class="scope"
        >
          <select
            :value="selection ? 'key' : groupId"
            aria-label="筛选消费组"
            @change="selectGroup"
          >
            <option v-if="selection" disabled value="key">
              Key · {{ key?.name || "已失效" }}
            </option>
            <option value="">全部消费组</option>
            <option
              v-for="g in memberships"
              :key="g.groupIdentity"
              :value="g.groupIdentity"
            >
              {{ g.name }} · {{ groupModelsList(g).length }} 个模型
            </option>
          </select>
        </label>
        <label v-if="!fixed && catalog.consumptionEnabled" class="scope">
          <Key />
          <select v-model="selection" aria-label="模型授权范围">
            <option value="">我的用户组</option>
            <option v-for="k in keys" :key="k.keyId" :value="k.keyId">
              {{ k.name }} · {{ k.keyId.slice(0, 8) }}
            </option>
          </select>
        </label>
      </div>
      <div class="quick-access">
        <router-link class="endpoint" to="/llm/guide"
          ><Reading />API 入口<TopRight
        /></router-link>
        <button
          class="llm-button"
          aria-label="刷新"
          title="刷新模型"
          :disabled="busy"
          @click="emit('refresh')"
        >
          <RefreshRight />
        </button>
      </div>
    </header>
    <div v-if="summary && !error" class="recent-models">
      <router-link to="/llm/usage"
        >可用 {{ summary.balance }} 积分 · 今日扣款 {{ summary.paid }} ·
        {{ summary.today }} 次调用</router-link
      >
      <template v-if="summary.recent.some((id) => models.some((m) => m.id === id))">
        <span>最近使用</span>
        <router-link
          v-for="id in summary.recent.filter((id) => models.some((m) => m.id === id))"
          :key="id"
          :to="{ path: '/llm/', query: { model: id, keyId: selection || undefined } }"
          >{{ catalog.modelDisplayNames?.[id] || id }}</router-link
        >
      </template>
    </div>
    <p v-if="busy" class="llm-muted">正在核对本人授权和个人 Key…</p>
    <p v-else-if="error" role="alert" class="llm-warning">
      {{ error }} <button class="llm-text" @click="refresh">重试</button>
    </p>
    <p v-else-if="groupGap" class="llm-muted">{{ groupGap }}</p>
    <p v-else-if="selection && !key" class="llm-warning">
      所选 Key 已不可用，请重新选择。
    </p>
    <p v-if="actionError" class="llm-warning" role="alert">{{ actionError }}</p>
    <header class="model-tools">
      <div class="gateway-tabs" aria-label="模型分类">
        <button
          v-for="(items, name) in groups"
          :key="name"
          :aria-pressed="name === filter"
          @click="filter = name"
        >
          {{ name }} <small>{{ items.length }}</small>
        </button>
      </div>
      <div class="filters">
        <label class="gateway-search"
          ><Search /><input
            v-model="query"
            type="search"
            placeholder="搜索模型、能力或厂商"
            aria-label="搜索模型"
        /></label>
        <select v-model="maker" aria-label="筛选厂商">
          <option value="">全部厂商</option>
          <option v-for="m in makers" :key="m" :value="m">
            {{ catalog.providerDisplayNames?.[m] || m }}
          </option>
        </select>
        <div class="layout-mode">
          <button
            aria-label="卡片视图"
            title="卡片视图"
            :aria-pressed="!list"
            @click="list = false"
          >
            <Grid />
          </button>
          <button
            aria-label="列表视图"
            title="列表视图"
            :aria-pressed="list"
            @click="list = true"
          >
            <List />
          </button>
        </div>
      </div>
    </header>
    <div v-if="visible.length" class="model-results">
      <article
        v-for="m in visible"
        :key="m.id"
        class="model-card"
        @click="inspect($event, m.id)"
      >
        <ModelCover
          :id="m.id"
          :name="m.title"
          :maker="m.maker"
          :maker-name="m.makerName"
          :preferred="m.id === catalog.defaultModel"
          :compact="list"
          :to="{ path: '/llm/', query: { model: m.id, keyId: selection || undefined } }"
        />
        <div class="summary">
          <ModelTags :tags="m.profile.tags" brief />
        </div>
        <ModelStats
          :profile="m.profile"
          :personal-price="fixed ? priceRange(m.offered, m.id, m.video) : undefined"
        />
        <div v-if="fixed" class="access-strip">
          <span>{{
            m.offered.length === 1 ? m.offered[0].name : m.offered.length + " 个消费组"
          }}</span>
          <span>{{
            [
              m.hasResponses ? "Codex" : "",
              m.playground && !m.responses ? "Claude Code" : "",
              m.video ? "Seedance" : ""
            ]
              .filter(Boolean)
              .join(" · ")
          }}</span>
        </div>
        <div v-if="!fixed && !list && m.aliases.length" class="aliases">
          <span v-for="alias in m.aliases" :key="alias"
            >别名 <code>{{ alias }}</code
            ><CopyValue :value="alias" label="别名"
          /></span>
        </div>
        <router-link
          v-if="!fixed && m.channel && !m.video && choices[m.channel]"
          class="model-price"
          :aria-label="'查看 ' + m.id + ' 的渠道价格'"
          :to="{ path: '/llm/', query: { model: m.id, keyId: selection || undefined } }"
        >
          当前 Key ·
          {{ priceSummary(prices[m.id]?.rates, choices[m.channel].multiplier) }}
          <ArrowRight />
        </router-link>
        <small
          v-if="!fixed && m.allowed && m.hasResponses && !m.responses"
          class="supply"
          >Messages · Responses</small
        >
        <small v-if="!fixed && observe && sources.has(m.id)" class="supply"
          >采样来源 · {{ [...sources.get(m.id)!].join(" / ") }}</small
        >
        <footer class="actions">
          <router-link
            v-if="!m.allowed && observe"
            :to="resourceLink('models', undefined, m.id)"
            >查看模型供给</router-link
          >
          <template v-else-if="m.allowed">
            <router-link :to="guide(m)"
              >{{ m.video ? "视频接入指南" : m.responses ? "配置 Codex" : "配置客户端"
              }}<TopRight
            /></router-link>
            <button
              v-if="!fixed && m.video && catalog.videoEnabled && !m.channel"
              class="llm-button primary-action"
              :disabled="busy || !!error"
              @click="
                journey.createFor({ model: m.id, destination: 'guide', client: 'http' })
              "
            >
              创建 Key
            </button>
            <span
              v-if="!fixed && !selection && !m.video && groupOffers.get(m.id)?.free"
              class="group-free"
              >本组免费</span
            >
            <button
              v-if="fixed && m.video"
              :disabled="busy || !!error"
              class="llm-button primary-action"
              @click="
                journey.play({
                  model: m.id,
                  keyId: selection || undefined,
                  group: groupId || undefined,
                  video: true
                })
              "
            >
              生成视频
            </button>
            <button
              v-if="m.playground"
              class="llm-button primary-action"
              :disabled="busy || !!error"
              @click="startChat(m.id)"
            >
              <ChatLineRound />开始对话
            </button>
          </template>
          <small v-if="!m.allowed">未授权</small>
        </footer>
      </article>
    </div>
    <ElDrawer
      v-if="activeChat"
      :model-value="true"
      title="选择对话身份"
      size="min(480px,100%)"
      @close="activeChat = undefined"
    >
      <div v-if="chatOptions" class="choice">
        <div>
          <h3>
            {{ catalog.modelDisplayNames?.[activeChat.model] || activeChat.model }}
          </h3>
          <p>选择本次使用的 Key，价格按下方各组的授权计算。</p>
        </div>
        <section v-for="match in chatOptions.matches" :key="match.key.keyId">
          <div class="choice-name">
            <b>{{ match.key.name }}</b>
            <code>{{ match.key.keyId.slice(0, 8) }}</code>
            <small v-if="match.key.keyId === recall('playground', activeChat.group)"
              >最近使用</small
            >
          </div>
          <p>
            {{ match.group?.name || membership?.name }} ·
            {{ match.choice.displayName }} ·
            {{ protocolLabel(match.choice, activeChat.model) }}
          </p>
          <p>
            {{
              match.group
                ? quoteFor(match.group, activeChat.model).label
                : priceSummary(prices[activeChat.model]?.rates, match.choice.multiplier)
            }}
          </p>
          <button
            class="llm-button"
            @click="
              startChat(activeChat.model, match.group?.groupIdentity, match.key.keyId)
            "
          >
            使用 {{ match.key.name }}
          </button>
        </section>
        <p v-if="chatOptions.reason" class="llm-warning" role="alert">
          {{ chatOptions.reason }}
        </p>
        <template
          v-for="offer in chatOptions.offers"
          :key="offer.group?.groupIdentity || offer.channel"
        >
          <section
            v-if="
              offer.group && !chatOptions.matches.some((m) => m.group === offer.group)
            "
          >
            <b>{{ offer.group.name }} · {{ offer.choice.displayName }}</b>
            <p>{{ quoteFor(offer.group, activeChat.model).label }}</p>
            <button
              class="llm-button"
              @click="startChat(activeChat.model, offer.group.groupIdentity)"
            >
              创建 API Key
            </button>
          </section>
        </template>
      </div>
    </ElDrawer>
    <div v-if="!visible.length" class="llm-empty">
      {{
        models.length
          ? "没有匹配的模型"
          : busy
            ? "正在读取授权范围"
            : error
              ? "暂时无法确认可用模型。"
              : selection
                ? "当前 Key 无可用型号，请在个人 API Key 中核对渠道选择。"
                : journey.joinFor
                  ? "本人暂无已授权模型。可接入新服务，或选择已开通的分组。"
                  : "暂无已授权模型，请联系管理员确认访问范围。"
      }}
      <button
        v-if="models.length"
        class="llm-text"
        @click="
          maker = query = '';
          filter = '全部模型';
        "
      >
        重置筛选
      </button>
      <div
        v-else-if="!busy && !error && !selection && journey.joinFor"
        class="detail-actions"
      >
        <router-link :to="resourceLink('services')">查看模型服务</router-link>
        <button class="llm-text" @click="journey.joinFor()">选择本人分组</button>
        <button class="llm-text" @click="journey.joinFor(undefined, true)">
          创建自用分组
        </button>
      </div>
    </div>
    <p v-if="!busy && !detail && route.query.model" class="llm-muted">
      当前目录中没有该模型。
    </p>
  </section>
  <ElDrawer
    v-if="detail"
    :model-value="true"
    class="xa-detail"
    title="模型详情"
    size="min(540px,100%)"
    @close="
      $router.replace({ path: '/llm/', query: { keyId: selection || undefined } })
    "
  >
    <div class="llm">
      <ModelFacts
        :profile="detail.profile"
        :maker="detail.maker"
        :name="detail.title"
        :maker-name="detail.makerName"
      >
        <div v-if="detail.aliases.length" class="aliases">
          <span v-for="alias in detail.aliases" :key="alias"
            >客户端别名 <code>{{ alias }}</code
            ><CopyValue :value="alias" label="别名"
          /></span>
        </div>
        <section v-if="fixed" class="choice">
          <h3>我的消费组</h3>
          <section v-for="g in detail.offered" :key="g.groupIdentity">
            <b>{{ g.name }}</b> ·
            {{ g.channels[offersFor(g, detail.id)!]?.displayName }} ·
            {{ protocolLabel(g.channels[offersFor(g, detail.id)!], detail.id) }}
            <p>{{ quoteFor(g, detail.id).label }}</p>
            <router-link v-if="pendingMaker(g, detail.id)" to="/llm/keys"
              >确认渠道变更</router-link
            >
            <div v-else class="detail-actions">
              <router-link
                v-if="offersFor(g, detail.id, 'openai_responses')"
                class="llm-button"
                :to="guide(detail, 'codex', g.groupIdentity)"
                >配置 Codex</router-link
              >
              <template v-if="offersFor(g, detail.id, 'anthropic_messages')">
                <router-link
                  class="llm-button"
                  :to="guide(detail, 'claude', g.groupIdentity)"
                  >配置 Claude Code</router-link
                >
              </template>
              <button
                v-if="
                  detail.playground &&
                  (offersFor(g, detail.id, 'anthropic_messages') ||
                    offersFor(g, detail.id, 'openai_responses'))
                "
                class="llm-button primary-action"
                :disabled="busy || !!error"
                @click="startChat(detail.id, g.groupIdentity)"
              >
                开始对话
              </button>
              <router-link
                v-if="detail.video"
                class="llm-button"
                :to="guide(detail, undefined, g.groupIdentity)"
                >视频接入</router-link
              >
            </div>
            <details v-if="!detail.video">
              <summary>基价与缓存费用</summary>
              <PriceTable
                :rates="g.prices[detail.id]?.rates"
                :revision="g.prices[detail.id]?.revision"
                :multiplier="g.multiplier"
              />
            </details>
          </section>
        </section>
        <div v-else-if="detail.allowed" class="detail-actions">
          <button
            v-if="detail.playground"
            class="solid-action"
            :disabled="busy || !!error"
            @click="startChat(detail.id)"
          >
            开始对话
          </button>
          <router-link
            v-if="detail.hasResponses"
            class="llm-button"
            :to="guide(detail, 'codex')"
            >配置 Codex</router-link
          >
          <router-link
            v-if="!detail.responses && !detail.video"
            class="llm-button"
            :to="guide(detail, 'claude')"
            >配置 Claude Code</router-link
          >
          <router-link :to="guide(detail)"
            >{{ detail.video ? "视频接入指南" : "更多接入方式" }} ↗</router-link
          >
        </div>
      </ModelFacts>
      <template v-if="detail.allowed">
        <div v-if="!detail.video && !detail.responses" class="endpoint-url">
          <span>Messages · Base URL</span><code>{{ base }}</code>
          <CopyValue label="Base URL" :value="base" />
        </div>
        <div v-if="detail.hasResponses" class="endpoint-url">
          <span>Responses · Base URL</span><code>{{ base + "/v1" }}</code>
          <CopyValue label="Responses Base URL" :value="base + '/v1'" />
        </div>
        <section v-if="quotes.length">
          <h3>{{ key ? key.name + " 的适用价格" : "按渠道比较价格" }}</h3>
          <section v-for="[id, choice] in quotes" :key="id" class="channel-quote">
            <strong
              >{{ choice.displayName }} · {{ protocolLabel(choice, detail.id) }}
              <small>{{ id }}</small></strong
            >
            <PriceTable
              :rates="prices[detail.id]?.rates"
              :revision="prices[detail.id]?.revision"
              :multiplier="choice.multiplier"
            />
          </section>
        </section>
      </template>
      <p v-else>未授权</p>
      <router-link v-if="observe" :to="resourceLink('models', undefined, detail.id)"
        >查看资源供给 →</router-link
      >
    </div>
  </ElDrawer>
</template>
<style scoped>
.recent-models {
  display: flex;
  align-items: center;
  gap: 8px 14px;
  flex-wrap: wrap;
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.recent-models a {
  color: var(--rv-primary);
  text-decoration: none;
}
.recent-models a:first-child {
  margin-right: auto;
  color: inherit;
  font-variant-numeric: tabular-nums;
}
.compact .access-strip {
  display: none;
}
.access-strip {
  padding: 0 20px 12px;
  display: flex;
  gap: 5px;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.access-strip span:last-child {
  color: var(--rv-primary);
  font-weight: 500;
}
.choice {
  display: grid;
  gap: 12px;
  min-width: 0;
  overflow-wrap: anywhere;
}
.choice h3 {
  margin: 0;
}
.choice-name {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.choice-name code {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.choice-name small {
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
  border-radius: 4px;
  padding: 1px 6px;
}
.choice > section {
  padding: 15px 0;
  border-top: 1px solid var(--rv-border);
  line-height: 1.6;
  font-size: 14px;
}
.choice p,
.choice details {
  color: var(--rv-text-secondary);
  margin: 8px 0;
  font-size: 13px;
}
.choice summary {
  cursor: pointer;
}
.choice button {
  margin: 4px 6px 4px 0;
}

.catalog {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 18px;
  container-type: inline-size;
}
.catalog-title,
.quick-access,
.scope,
.endpoint,
.model-tools,
.filters,
.layout-mode,
.actions,
.actions a,
.aliases span,
.model-price,
.endpoint-url {
  display: flex;
  align-items: center;
  gap: 8px;
}
.catalog .llm-heading h2 {
  font-size: 26px;
  letter-spacing: -0.035em;
}
.catalog-title,
.quick-access {
  gap: 16px;
}
.scope {
  position: relative;
  font-size: 13px;
}
.scope svg {
  width: 15px;
  position: absolute;
  left: 11px;
  pointer-events: none;
  color: var(--rv-text-secondary);
}
.scope select {
  padding: 0 9px 0 29px;
  max-width: 190px;
}
.quick-access .llm-button {
  padding-inline: 9px;
}
.llm .endpoint,
.llm .actions a {
  font-size: 13px;
  color: color-mix(in srgb, var(--rv-text) 40%, var(--rv-text-secondary));
  font-weight: 500;
}
.llm .endpoint:hover,
.llm .actions a:hover {
  color: var(--rv-primary);
  text-decoration: none;
}
.endpoint svg,
.layout-mode svg,
.actions svg,
.model-price svg {
  flex: none;
  width: 16px;
}
.endpoint svg:last-child,
.actions a svg {
  width: 13px;
}
.model-tools,
.actions {
  justify-content: space-between;
  flex-wrap: wrap;
}
.model-tools {
  padding-bottom: 10px;
  border-bottom: 1px solid var(--rv-border);
}
.model-tools .gateway-tabs {
  gap: 21px;
}
.gateway-tabs button {
  height: 39px;
  display: flex;
  align-items: center;
  gap: 6px;
}
.gateway-tabs small {
  font-size: 12px;
  border-radius: 5px;
  padding: 2px 5px;
  background: var(--rv-bg);
}
.gateway-tabs [aria-pressed="true"] small {
  color: inherit;
  background: var(--rv-primary-soft);
}
.filters {
  font-size: 13px;
  gap: 10px;
}
.filters select {
  min-height: 36px;
  max-width: 150px;
}
.filters .gateway-search {
  width: clamp(180px, 21cqw, 280px);
}
.layout-mode {
  gap: 1px;
  padding: 3px;
  border: 1px solid var(--rv-border-strong);
  background: var(--rv-surface);
  border-radius: 8px;
}
.layout-mode button {
  display: grid;
  place-items: center;
  border: 0;
  border-radius: 5px;
  width: 30px;
  height: 28px;
  background: none;
  color: var(--rv-text-secondary);
  cursor: pointer;
}
.layout-mode button[aria-pressed="true"],
.layout-mode button:hover {
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
}
.model-results {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 18px;
}
.model-card {
  display: flex;
  flex-direction: column;
  min-width: 0;
  cursor: pointer;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border-strong);
  border-radius: 15px;
  overflow: hidden;
  transition:
    box-shadow 0.18s,
    border-color 0.18s;
}
.model-card:hover,
.model-card:focus-within {
  border-color: color-mix(in srgb, var(--rv-primary) 45%, var(--rv-border));
  box-shadow: 0 5px 16px #25365c0c;
}
.summary {
  padding: 15px 20px 0;
}
.model-card > .aliases {
  margin: 0 20px 12px;
}
.model-stats {
  margin: 17px 20px;
}
.supply {
  font-size: 12px;
  margin: 0 20px 12px;
  color: var(--rv-text-secondary);
}
.compact .supply {
  grid-column: 1/-1;
  margin: 0;
}
.aliases,
.endpoint-url {
  font-size: 13px;
  color: var(--rv-text-secondary);
  overflow-wrap: anywhere;
}
.aliases code,
.endpoint-url code {
  font-size: 12px;
  color: var(--rv-text);
}
.model-price {
  font-size: 12px;
  margin: 0 20px 13px;
  line-height: 1.5;
}
.actions {
  border-top: 1px solid var(--rv-border);
  margin: auto 20px 0;
  padding: 11px 0;
  min-height: 55px;
}
.group-free {
  margin-left: auto;
  font-size: 12px;
  color: color-mix(in srgb, var(--rv-success) 72%, var(--rv-text));
}
.actions a {
  gap: 4px;
}
.model-card .actions button {
  font-weight: 550;
}
.channel-quote {
  margin-top: 12px;
  padding: 14px;
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  display: grid;
  gap: 10px;
}
.channel-quote small {
  font-weight: 400;
}
.endpoint-url {
  padding: 9px 14px;
  border-radius: 8px;
  background: var(--rv-bg);
}
.endpoint-url span {
  flex: none;
}
.endpoint-url code {
  flex: 1;
}
.compact .model-results {
  grid-template-columns: 1fr;
  gap: 9px;
}
.compact .model-card {
  display: grid;
  grid-template-columns: minmax(180px, 1.2fr) 1fr minmax(272px, 1.6fr) auto;
  align-items: center;
  gap: 12px 20px;
  padding: 16px 18px;
  border-radius: 10px;
}
.compact .summary,
.compact .model-stats,
.compact .actions,
.compact .model-price {
  margin: 0;
  padding: 0;
}
.compact .model-price {
  grid-column: 1/-1;
  grid-row: 2;
}
.compact .actions {
  border: 0;
  justify-content: flex-end;
  min-height: 0;
  min-width: 175px;
}
@container (max-width:1020px) {
  .model-results {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 14px;
  }
  .model-tools {
    gap: 14px;
  }
  .model-tools .gateway-tabs {
    gap: 12px;
  }
  .compact .model-card {
    grid-template-columns: minmax(0, 1fr) minmax(264px, 1.2fr) auto;
    gap: 12px;
  }
  .compact .summary {
    grid-column: 1/-1;
    grid-row: 2;
  }
  .compact .model-price {
    grid-row: 3;
  }
  .compact .actions {
    min-width: 0;
  }
}
@container (max-width:835px) {
  .model-tools .gateway-tabs {
    order: 1;
    gap: 18px;
  }
  .filters {
    width: 100%;
  }
  .filters .gateway-search {
    flex: 1;
    min-width: 0;
  }
  .model-tools {
    padding-bottom: 0;
  }
}
@container (max-width:682px) {
  .model-results {
    grid-template-columns: 1fr;
  }
  .catalog-title,
  .quick-access {
    gap: 8px;
  }
  .catalog .llm-heading h2 {
    font-size: 22px;
  }
  .catalog {
    gap: 12px;
  }
  .compact .model-card {
    grid-template-columns: 1fr;
    gap: 10px;
  }
  .compact .actions {
    justify-content: space-between;
  }
  .compact .model-price {
    grid-row: 4;
  }
  .filters {
    gap: 5px;
  }
  .filters select {
    max-width: 98px;
    padding-inline: 6px;
  }
  .layout-mode button {
    width: 25px;
  }
  .model-tools .gateway-tabs {
    gap: 13px;
  }
  .model-tools {
    gap: 6px;
  }
}
@container (max-width:432px) {
  .quick-access .endpoint {
    display: none;
  }
  .scope select {
    max-width: 145px;
  }
  .gateway-tabs button {
    font-size: 13px;
    gap: 2px;
  }
  .model-tools .gateway-tabs {
    gap: 10px;
  }
}
</style>
