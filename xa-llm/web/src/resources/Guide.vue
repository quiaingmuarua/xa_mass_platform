<script setup lang="ts">
import { computed, inject, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  ArrowDown,
  Refresh,
  Search,
  Plus,
  Key,
  Check,
  VideoPlay
} from "@element-plus/icons-vue";
import { chatSessionKey } from "../chat/session";
import type { ChatCatalog } from "../chat/source";
import {
  clients,
  assigned,
  destinationFor,
  guideModels,
  forKey,
  channelFor,
  supports,
  protocolFor,
  canExtend,
  type Client,
  type GuideModel,
  type GuideIntent
} from "../consumption/access";
import { useKeys, groupOffers, pendingMaker, quoteFor } from "../consumption/keys";
import { useJourney } from "../shared/journey";
import { priceSummary } from "../shared/pricing";
import { previewModeKey } from "../shared/context";
import CopyValue from "../shared/CopyValue.vue";
import GuideConfig from "./GuideConfig.vue";
import DeliveryCheck from "./DeliveryCheck.vue";

const props = defineProps<{
  base: string;
  catalog: ChatCatalog;
  initialSelection?: string[];
}>();
const journey = useJourney();
const route = useRoute(),
  router = useRouter();
const isPreview = inject(previewModeKey, false);
const personal = computed(() => isPreview || !!props.catalog.consumptionEnabled);
const {
  keys,
  choices,
  fixed,
  visible: memberships,
  scope: groupId,
  chosen,
  select,
  authorization,
  prices,
  recall,
  remember,
  error,
  busy,
  load,
  run,
  groupGap
} = useKeys(props.base);
const session = inject(chatSessionKey)!;
const loaded = ref(!personal.value);
function refresh(includeCatalog = false) {
  void run(async () => {
    await Promise.all([load(), includeCatalog ? session.load(true, true) : undefined]);
    loaded.value = true;
  });
}
onMounted(() => {
  if (personal.value) refresh();
});

const target = computed(() => String(route.query.model ?? ""));
const targetMaker = computed(() => props.catalog.modelProviders?.[target.value] ?? "");
const missing = computed(
  () => !!target.value && !props.catalog.models.includes(target.value)
);
const pinned = computed(() => String(route.query.keyId ?? ""));
const expected = computed(() => String(route.query.channel ?? "") || undefined);
const client = computed<Client>(() => {
  const value = route.query.client;
  if (typeof value === "string" && Object.hasOwn(clients, value))
    return value as Client;
  const key = keys.value.find((k) => k.keyId === pinned.value);
  const channel = expected.value || (key && assigned(key)[targetMaker.value]);
  const scope = fixed
    ? memberships.value
        .filter(
          (g) =>
            !(key?.groupIdentity || route.query.group) ||
            g.groupIdentity === (key?.groupIdentity || route.query.group)
        )
        .flatMap((g) => (channel ? [g.channels[channel]] : Object.values(g.channels)))
    : channel
      ? [choices.value[channel]]
      : Object.values(choices.value);
  const available = (p: "openai_responses" | "anthropic_messages") =>
    scope.some((c) => supports(c, target.value, p));
  return target.value &&
    available("openai_responses") &&
    !available("anthropic_messages")
    ? "codex"
    : "claude";
});
const httpMode = computed(() =>
  client.value === "http"
    ? route.query.protocol === "responses"
      ? "responses"
      : "messages"
    : undefined
);
const protocol = computed(() =>
  protocolFor({ destination: "guide", client: client.value, protocol: httpMode.value })
);
const responses = computed(() => protocol.value === "openai_responses");
const desktop = computed(() => client.value === "desktop");
const focused = computed(
  () => !!target.value && !desktop.value && client.value !== "pi"
);
const mapped = computed(
  () => desktop.value && personal.value && route.query.native !== "1"
);
const scope = computed(() => String(route.query.maker ?? targetMaker.value));
const makerName = (id: string) =>
  props.catalog.providerDisplayNames?.[id] || id || "厂商未登记";
const channelName = (id: string) => choices.value[id]?.displayName || id;
const candidates = computed(() => guideModels(props.catalog));
const forClient = (m: GuideModel) => !mapped.value || !!m.desktop.length;
const suitable = (m: GuideModel) =>
  forClient(m) &&
  (!scope.value || m.maker === scope.value) &&
  (!target.value || m.id === target.value);
const compatibleGroups = computed(() =>
  memberships.value.filter((g) =>
    candidates.value.some(
      (m) =>
        suitable(m) &&
        groupOffers(g, m.id, protocol.value, expected.value) &&
        !pendingMaker(g, m.id)
    )
  )
);
const clientSlot = computed(() => client.value + "/" + protocol.value);
const explicitGroup = computed(() =>
  String(
    route.query.group ||
      keys.value.find((k) => k.keyId === pinned.value)?.groupIdentity ||
      ""
  )
);
watch(
  [compatibleGroups, explicitGroup],
  () => {
    if (!fixed) return;
    groupId.value =
      explicitGroup.value ||
      (compatibleGroups.value.length === 1
        ? compatibleGroups.value[0].groupIdentity
        : "");
  },
  { immediate: true }
);
const grants = computed(() => {
  const result = new Map<string, Set<string>>();
  for (const [channel, c] of Object.entries(choices.value)) {
    if (expected.value && expected.value !== channel) continue;
    for (const [id, maker] of Object.entries(c.models)) {
      if (
        !supports(c, id, protocol.value) ||
        (chosen.value && pendingMaker(chosen.value, id))
      )
        continue;
      if (!result.has(maker)) result.set(maker, new Set());
      result.get(maker)!.add(id);
    }
  }
  return result;
});
const authorized = computed(() =>
  candidates.value.filter(
    (m) => !personal.value || grants.value.get(m.maker)?.has(m.id)
  )
);
const options = computed(() =>
  keys.value
    .filter((k) => !fixed || k.groupIdentity === groupId.value)
    .map((key) => {
      const models = forKey(
        candidates.value,
        choices.value,
        key,
        protocol.value,
        expected.value
      );
      return {
        key,
        models,
        count: models.filter(forClient).length,
        valid: models.some(suitable)
      };
    })
);
const available = computed(() => options.value.filter((o) => o.valid));
const selected = computed(() =>
  pinned.value
    ? options.value.find((o) => o.key.keyId === pinned.value)
    : available.value.length === 1
      ? available.value[0]
      : undefined
);
const key = computed(() => selected.value?.key);
watch(selected, (option) => {
  if (option?.valid && pinned.value) remember(clientSlot.value, option.key);
});
const visible = computed(() =>
  personal.value ? (selected.value?.models ?? []) : candidates.value
);
const makers = computed(() => {
  const ids = new Set(
    (key.value ? visible.value : authorized.value).map((m) => m.maker).filter(Boolean)
  );
  if (scope.value) ids.add(scope.value);
  return [...ids];
});
const mappedMakers = computed(() => [
  ...new Set(visible.value.filter(forClient).map((m) => m.maker))
]);
const maker = computed(
  () =>
    scope.value ||
    (mapped.value && mappedMakers.value.length === 1 ? mappedMakers.value[0] : "")
);
const subset = ref<string[] | undefined>(props.initialSelection?.slice());
const targetOnly = computed(
  () => !!target.value && subset.value?.length === 1 && subset.value[0] === target.value
);
const selectionChanged = ref(false);
const full = computed(() => {
  if (target.value && !targetMaker.value && route.query.maker === undefined)
    return visible.value.filter((m) => m.id === target.value);
  return visible.value.filter((m) => !maker.value || m.maker === maker.value);
});
const included = computed(() => full.value.filter(forClient));
const canExpand = computed(
  () =>
    !!targetMaker.value &&
    !available.value.length &&
    keys.value.some(
      (k) =>
        (!pinned.value || k.keyId === pinned.value) &&
        canExtend(k, targetMaker.value, choices.value)
    )
);
const problem = computed(() => {
  if (personal.value) {
    if (error.value) return "读取个人 Key 或分组失败，请刷新后核对。";
    if (!loaded.value || busy.value) return "正在读取个人 Key 和分组…";
    if (groupGap.value)
      return groupGap.value + (journey.joinFor ? "" : "请联系管理员核对分组。");
  }
  if (missing.value)
    return "原目标 " + target.value + " 已不在本人目录中，请返回模型页核对资格。";
  if (!props.catalog.models.length)
    return "暂无获准访问的模型。请联系管理员核对用户组和渠道授权。";
  if (!candidates.value.length) return "当前没有已授权的对话模型。";
  if (personal.value) {
    if (fixed && pinned.value && !key.value)
      return "原 Key 已失效或不属于该消费组，请手动重新选择。";
    if (fixed && !groupId.value && compatibleGroups.value.length > 1)
      return "多个消费组可用，请先选择本次使用的消费组。";
    if (fixed && explicitGroup.value && !chosen.value)
      return "该消费组已不可用，请手动选择其他组。";
    if (
      fixed &&
      chosen.value?.pending.some(
        (p) => !target.value || p.models.includes(target.value)
      ) &&
      !authorized.value.some(suitable)
    )
      return "此厂商已变更渠道，请到 API Key 页面确认新去向。";
    if (fixed && key.value && !selected.value?.valid)
      return "原 Key 不适用于当前模型或客户端，请选择其他 Key。";
    if (pinned.value && !key.value) return "指定的 Key 已撤销或失效，请重新选择。";
    if (mapped.value && !authorized.value.some(suitable))
      return "当前范围没有可用的兼容名称。请核对映射和授权，或改用原生 API。";
    if (!authorized.value.some(suitable))
      return (
        "当前范围没有支持 " +
        (responses.value ? "Responses" : "Messages") +
        " 的授权渠道，请核对型号、渠道和分组。"
      );
    if (key.value?.enabled === false || key.value?.expired)
      return key.value.enabled === false
        ? "所选 Key 已暂停，请管理或重新选择。"
        : "所选 Key 已过期，请管理或重新选择。";
    if (canExpand.value)
      return "已有个人 Key 可以补选该厂商。确认之前，原 Key 的权限不变。";
    if (
      key.value &&
      !selected.value?.valid &&
      targetMaker.value &&
      key.value.assignments[targetMaker.value]
    )
      return "原 Key 已选择该厂商的其他渠道。可创建独立 Key，或在管理 Key 中核对切换对其他客户端的影响。";
    if (key.value && !selected.value?.valid)
      return "所选 Key 无法用于当前范围，请核对分配和渠道覆盖。";
    if (!key.value)
      return available.value.length
        ? "有 " + available.value.length + " 把 Key 符合条件，请选择本次接入身份。"
        : "请先创建一把符合当前范围的个人 Key。";
  }
  if (mapped.value && !maker.value)
    return "请为 Desktop 选择一个厂商。不同厂商可能使用相同的兼容名称。";
  if (!included.value.length) return "当前筛选范围没有适用模型。";
  return "";
});
const canCreate = computed(
  () =>
    personal.value &&
    loaded.value &&
    !error.value &&
    !missing.value &&
    authorized.value.some(suitable)
);
const search = ref("");
const query = computed(() => search.value.trim().toLowerCase());
const groups = computed(() => {
  const grouped = new Map<string, GuideModel[]>();
  for (const m of included.value) {
    if (
      query.value &&
      ![
        m.id,
        m.name,
        m.maker,
        makerName(m.maker),
        ...(mapped.value ? m.desktop : m.aliases)
      ].some((s) => s.toLowerCase().includes(query.value))
    )
      continue;
    if (!grouped.has(m.maker)) grouped.set(m.maker, []);
    grouped.get(m.maker)!.push(m);
  }
  return [...grouped];
});
const channels = computed(
  () =>
    new Set(
      included.value
        .map((m) => key.value && assigned(key.value)[m.maker])
        .filter(Boolean)
    )
);
const pi = computed(() => client.value === "pi");
const output = computed(() => {
  if (problem.value) return [];
  if (!pi.value || !subset.value) return included.value;
  const ids = new Set(subset.value);
  return included.value.filter((m) => ids.has(m.id));
});
const configModels = computed(() =>
  focused.value ? output.value.filter(suitable) : output.value
);
const pick = ref("");
watch(
  [configModels, target],
  ([models, focus], prior) => {
    if (prior?.[1] === focus && models.some((m) => m.id === pick.value)) return;
    pick.value =
      models.find((m) => m.id === focus)?.id ??
      (models.length === 1 ? models[0].id : "");
  },
  { immediate: true }
);
const entry = computed(() =>
  responses.value ? "responses" : mapped.value ? "desktop" : "native"
);
const channel = computed(() => {
  const m = configModels.value.find((item) => item.id === pick.value);
  return (
    key.value &&
    m &&
    channelFor(
      assigned(key.value),
      choices.value,
      m.id,
      m.maker,
      protocol.value,
      expected.value
    )
  );
});
const removed = computed(() =>
  mapped.value ? full.value.filter((m) => !m.desktop.length) : []
);
const folded = ref(new Set<string>());
function toggle(id: string) {
  if (folded.value.has(id)) folded.value.delete(id);
  else folded.value.add(id);
}
watch(
  [included, loaded, busy, error],
  () => {
    if (!loaded.value || busy.value || error.value || !pi.value || !subset.value)
      return;
    const allowed = new Set(included.value.map((m) => m.id));
    const next = subset.value.filter((id) => allowed.has(id));
    if (next.length !== subset.value.length) {
      subset.value = next;
      selectionChanged.value = true;
    }
  },
  { immediate: true }
);
watch([client, httpMode, scope, target, pinned], () => {
  search.value = "";
  folded.value.clear();
});
function mode(value: "all" | "one" | "custom") {
  if (value === "custom" && subset.value && !targetOnly.value) return;
  selectionChanged.value = false;
  subset.value =
    value === "all"
      ? undefined
      : value === "one"
        ? [target.value]
        : included.value.map((m) => m.id);
}
const step = computed(() =>
  client.value === "pi"
    ? "静态模型清单"
    : mapped.value
      ? "厂商兼容映射"
      : desktop.value
        ? "原生 API 入口"
        : target.value
          ? "指定模型"
          : "模型发现"
);
function navigate(change: Record<string, string | undefined>) {
  const q: Record<string, string | undefined> = {
    model: target.value || undefined,
    group: fixed ? explicitGroup.value || undefined : undefined,
    maker: typeof route.query.maker === "string" ? route.query.maker : undefined,
    keyId: pinned.value || key.value?.keyId || undefined,
    native: route.query.native === "1" ? "1" : undefined,
    client: client.value,
    protocol: httpMode.value,
    channel: expected.value,
    ...change
  };
  if (
    "maker" in change &&
    change.maker &&
    target.value &&
    targetMaker.value !== change.maker
  )
    delete q.model;
  if (change.client && change.client !== "desktop") delete q.native;
  if (change.client && change.client !== "http") delete q.protocol;
  if (change.client === "http") q.protocol = responses.value ? "responses" : "messages";
  if (!q.model) delete q.channel;
  void router.push({ path: "/llm/guide", query: q });
}
function createKey(join = false) {
  const goal: GuideIntent = {
    destination: "guide",
    client: client.value,
    protocol: httpMode.value,
    channel: expected.value,
    group: fixed ? groupId.value || undefined : undefined,
    keyId: fixed ? undefined : pinned.value || undefined,
    maker: maker.value || (target.value ? "" : undefined),
    model: target.value || undefined,
    selectedModels: pi.value ? subset.value?.slice() : undefined,
    native: desktop.value && !mapped.value
  };
  if (join) journey.joinFor?.(goal);
  else journey.createFor(goal);
}
const playground = computed(() => {
  if (!channel.value || !key.value || problem.value || !pick.value) return;
  const match = select(props.catalog, {
    model: pick.value,
    protocol: protocol.value,
    keyId: key.value.keyId,
    group: groupId.value,
    channel: channel.value
  }).selected;
  return (
    match && destinationFor(pick.value, match, authorization.value, protocol.value)
  );
});
function tryModel() {
  const target = playground.value;
  if (!target || busy.value) return;
  journey.play({
    ...target,
    returnGuide: {
      destination: "guide",
      model: target.model,
      keyId: target.keyId,
      channel: target.channel,
      client: client.value,
      protocol: httpMode.value,
      group: target.group,
      native: desktop.value && !mapped.value,
      maker: maker.value || undefined
    }
  });
}
</script>
<template>
  <section class="guide">
    <router-link
      v-if="!target && catalog.videoModels?.length"
      class="llm-text"
      :to="{ path: '/llm/guide', query: { model: catalog.videoModels[0] } }"
      >Seedance 视频 API →</router-link
    >
    <header class="heading">
      <div>
        <h2>
          {{
            target
              ? "接入 " + (catalog.modelDisplayNames?.[target] || target)
              : "接入指南"
          }}
        </h2>
        <p>
          {{
            target
              ? "选择客户端并复制当前模型的配置。"
              : "选择客户端和个人 Key，查看可用模型及启动方式。"
          }}
        </p>
      </div>
      <button
        v-if="personal"
        class="llm-button"
        :disabled="busy"
        @click="refresh(true)"
      >
        <Refresh />{{ busy ? "读取中…" : "刷新资格" }}
      </button>
    </header>
    <div class="gateway-tabs" role="group" aria-label="接入客户端">
      <template v-for="(title, id) in clients" :key="id"
        ><button
          :aria-pressed="client === id"
          :aria-label="title"
          @click="navigate({ client: id })"
        >
          <span v-if="id === 'sdk'" class="sdk-name">Anthropic </span
          >{{ id === "sdk" ? "SDK" : title }}
        </button></template
      >
    </div>
    <div
      v-if="client === 'http'"
      class="gateway-tabs"
      role="group"
      aria-label="HTTP 协议"
    >
      <button :aria-pressed="!responses" @click="navigate({ protocol: 'messages' })">
        Messages
      </button>
      <button :aria-pressed="responses" @click="navigate({ protocol: 'responses' })">
        Responses · SSE
      </button>
    </div>
    <div class="layout">
      <div class="llm-panel scope">
        <div class="section-heading">
          <h3>接入身份</h3>
          <router-link v-if="personal" to="/llm/keys">管理 Key</router-link>
        </div>
        <p v-if="target" class="focus">
          当前目标 <b>{{ target }}</b
          ><button
            class="llm-text"
            @click="navigate({ model: undefined, maker: undefined })"
          >
            解除限定
          </button>
        </p>
        <label v-if="fixed && loaded"
          >消费组
          <select
            aria-label="接入消费组"
            :value="groupId"
            :disabled="busy"
            @change="
              navigate({
                group: ($event.target as HTMLSelectElement).value,
                keyId: undefined,
                channel: undefined
              })
            "
          >
            <option value="" disabled>请选择消费组</option>
            <option
              v-if="
                groupId && !compatibleGroups.some((g) => g.groupIdentity === groupId)
              "
              :value="groupId"
              disabled
            >
              {{ chosen?.name || "原消费组" }} · 不适用
            </option>
            <option
              v-for="g in compatibleGroups"
              :key="g.groupIdentity"
              :value="g.groupIdentity"
            >
              {{ g.name }}
              {{ target && !chosen ? " · " + quoteFor(g, target).label : "" }}
            </option>
          </select>
        </label>
        <label v-if="personal"
          >个人 API Key
          <select
            aria-label="接入 Key"
            :value="key?.keyId ?? pinned"
            :disabled="busy || !options.length"
            @change="
              navigate({
                keyId: ($event.target as HTMLSelectElement).value || undefined,
                group: fixed ? groupId : undefined
              })
            "
          >
            <option value="" disabled>
              {{
                !loaded ? "正在读取…" : options.length ? "选择个人 Key" : "暂无个人 Key"
              }}
            </option>
            <option v-if="pinned && !key" :value="pinned" disabled>
              原 Key 已失效
            </option>
            <option
              v-for="item in options"
              :key="item.key.keyId"
              :value="item.key.keyId"
              :disabled="!item.valid"
            >
              {{ item.key.name }} · {{ item.key.keyId.slice(0, 8) }}
              <template
                v-if="
                  item.valid &&
                  available.length > 1 &&
                  recall(clientSlot, groupId) === item.key.keyId
                "
              >
                · 最近使用</template
              >
              <template v-if="!item.valid"> · 当前不适用</template>
              <template v-else-if="!focused">
                · {{ Object.keys(item.key.assignments).length }} 个厂商 ·
                {{ item.count }} 个模型
              </template>
            </option>
          </select></label
        >
        <p v-else>此部署未启用个人 Key。平台登录密钥不能用于调用模型。</p>
        <label v-if="!focused"
          >模型厂商
          <select
            aria-label="接入厂商"
            :value="maker"
            :disabled="busy || !makers.length"
            @change="navigate({ maker: ($event.target as HTMLSelectElement).value })"
          >
            <option value="" :disabled="mapped">
              {{ mapped ? "请选择映射厂商" : "全部授权厂商" }}
            </option>
            <option v-for="id in makers" :key="id" :value="id">
              {{ makerName(id)
              }}{{
                mapped && !authorized.some((m) => m.maker === id && m.desktop.length)
                  ? " · 暂无映射"
                  : ""
              }}
            </option>
          </select></label
        >
        <label v-if="desktop && personal" class="check"
          ><input
            type="checkbox"
            :checked="!mapped"
            @change="navigate({ native: mapped ? '1' : undefined })"
          />使用原生 API 配置</label
        >
        <p v-if="(scope || target) && !mapped && !focused" class="hint">
          厂商筛选只影响预览、清单和示例。原生 API 的模型发现仍按{{
            personal ? "整把 Key" : "账号"
          }}的权限返回模型。
        </p>
        <p v-if="focused && !problem" class="ready">
          <Check />已获授权
          <span v-if="key && targetMaker">
            · {{ channelName(assigned(key)[targetMaker]) }} ·
            {{ responses ? "Responses" : "Messages" }}</span
          >
        </p>
        <p
          v-if="
            chosen && (pick || target) && groupOffers(chosen, pick || target, protocol)
          "
          class="focus"
        >
          {{ quoteFor(chosen, pick || target).label }}
        </p>
        <p v-else-if="channel && choices[channel] && pick" class="focus">
          {{ priceSummary(prices[pick]?.rates, choices[channel].multiplier) }}
        </p>
        <p v-if="problem" role="status" class="notice">
          {{ problem }} <router-link v-if="missing" to="/llm/">返回模型页</router-link>
        </p>
        <button
          v-if="
            personal &&
            loaded &&
            !busy &&
            !error &&
            journey.joinFor &&
            (groupGap ||
              missing ||
              (!authorized.some(suitable) && (!fixed || !compatibleGroups.length)))
          "
          class="solid-action"
          @click="createKey(true)"
        >
          选择分组并继续配置
        </button>
        <template v-if="playground">
          <button class="solid-action" :disabled="busy" @click="tryModel">
            <VideoPlay />在 Playground 验证 {{ responses ? "Responses" : "Messages" }}
          </button>
          <small class="hint"
            >发送后可核对原生协议和消费。客户端配置与工具执行仍需在客户端验证。</small
          >
        </template>
        <button
          v-if="canCreate"
          :class="problem && !available.length ? 'solid-action' : 'llm-text new-key'"
          :disabled="busy || (keys.length >= 32 && !canExpand)"
          @click="createKey()"
        >
          <Plus />{{
            canExpand
              ? "为已有 Key 补选厂商"
              : keys.length >= 32
                ? "已达到 Key 数量上限"
                : available.length
                  ? "创建独立 Key"
                  : target
                    ? "为 " + target + " 创建 Key"
                    : maker
                      ? "为 " + makerName(maker) + " 创建 Key"
                      : "创建个人 API Key"
          }}
        </button>
        <DeliveryCheck
          v-if="key && pick && channel"
          :key="[key.keyId, entry, pick, channel, client].join('/')"
          :base="base"
          :key-id="key.keyId"
          :group-identity="fixed ? chosen?.groupIdentity : undefined"
          :model="pick"
          :entry="entry"
          :channel="channel"
          @recorded="session.creditEpoch.value++"
        />
        <template v-if="!problem && !focused">
          <div class="range">
            <div class="section-heading">
              <h3>接入范围</h3>
              <span class="ready"><Check />具备调用资格</span>
            </div>
            <p class="summary">
              {{ new Set(included.map((m) => m.maker).filter(Boolean)).size }} 个厂商 ·
              {{ included.length }} 个模型<template v-if="personal">
                · {{ channels.size }} 个渠道</template
              >
            </p>
            <div v-if="pi" class="modes">
              <button :aria-pressed="!subset" @click="mode('all')">全部模型</button>
              <button v-if="target" :aria-pressed="targetOnly" @click="mode('one')">
                仅当前目标
              </button>
              <button :aria-pressed="!!subset && !targetOnly" @click="mode('custom')">
                自定义范围
              </button>
            </div>
            <p v-if="pi && selectionChanged" role="status">
              已移除超出当前范围的选择，请核对清单。
            </p>
            <label v-if="included.length > 4" class="finder"
              ><Search /><input
                v-model="search"
                aria-label="搜索接入模型"
                type="search"
                placeholder="搜索模型、厂商或别名"
            /></label>
            <p v-if="!groups.length">没有匹配项。搜索不改变配置范围。</p>
            <section v-for="[id, items] in groups" :key="id" class="model-group">
              <button
                type="button"
                class="group-title"
                :aria-expanded="!folded.has(id)"
                @click="toggle(id)"
              >
                <ArrowDown /><b>{{ makerName(id) }}</b
                ><span>{{ items.length }}</span
                ><small v-if="key">{{ channelName(assigned(key)[id]) }}</small>
              </button>
              <template v-if="!folded.has(id)">
                <div
                  v-for="m in items"
                  :key="m.id"
                  class="model-row"
                  :class="{ highlight: m.id === target }"
                >
                  <input
                    v-if="pi && subset"
                    v-model="subset"
                    type="checkbox"
                    :aria-label="'清单包含 ' + m.id"
                    :value="m.id"
                    @change="selectionChanged = false"
                  />
                  <div>
                    <b>{{ m.name }}</b>
                    <small v-if="m.id === target" class="tag">当前目标</small>
                    <code v-if="m.name !== m.id">{{ m.id }}</code>
                    <template v-if="mapped"
                      ><small v-for="alias in m.desktop" :key="alias"
                        >{{ alias }} → {{ m.id }}</small
                      ></template
                    >
                    <template v-else>
                      <small v-if="m.aliases.length"
                        >入口别名 {{ m.aliases.join("、") }}</small
                      >
                      <small v-if="client === 'claude'">{{
                        [m.id, ...m.aliases].some((name) =>
                          /claude|anthropic/i.test(name)
                        )
                          ? "名称符合发现筛选条件"
                          : "可能被过滤，可用 ID 启动"
                      }}</small>
                    </template>
                  </div>
                  <CopyValue :value="m.id" label="模型 ID" /></div
              ></template>
            </section>
            <small v-if="removed.length"
              >{{
                removed.map((m) => m.id).join("、")
              }}
              缺少启用的兼容映射，未包含在此入口中。</small
            >
            <small class="hint"
              >范围按模型和渠道授权计算，实际可执行情况以调用结果为准。</small
            >
          </div></template
        >
      </div>
      <div class="llm-panel config">
        <div class="section-heading">
          <h3>接入配置</h3>
          <span class="tag">{{ step }}</span>
        </div>
        <div v-if="!output.length" class="empty">
          <Key /><b>{{ problem ? "准备接入配置" : "尚未选择模型" }}</b>
          <p>
            {{
              problem
                ? "确认接入身份和模型范围后，这里将生成 " +
                  clients[client] +
                  " 的配置。"
                : "请在自定义范围中勾选模型，或主动切换到全部模型。"
            }}
          </p>
        </div>
        <GuideConfig
          v-else
          :key="[client, protocol, key?.keyId, expected].join(':')"
          v-model:pick="pick"
          :client="client"
          :responses="responses"
          :models="configModels"
          :env="personal ? 'XA_LLM_API_KEY' : 'XA_MASS_API_KEY'"
          :base="mapped ? base + '/desktop/' + maker : base"
          :mapped="mapped"
          :target="target"
          :preview="isPreview"
        />
      </div>
    </div>
  </section>
</template>
<style scoped>
.guide {
  max-width: 1200px;
  display: grid;
  gap: 18px;
  color: var(--rv-text);
  font-size: 14px;
  line-height: 1.55;
  overflow-wrap: anywhere;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr);
}
h2,
h3,
p {
  margin: 0;
}
h2 {
  font-size: 23px;
}
h3 {
  font-size: 16px;
}
.heading,
.section-heading,
.ready,
.focus,
.check,
.group-title,
.model-row,
.modes,
.new-key {
  display: flex;
  align-items: center;
  gap: 8px;
}
.heading,
.section-heading {
  justify-content: space-between;
  flex-wrap: wrap;
}
.heading p,
p,
.model-group small,
.hint,
.summary,
.empty {
  color: var(--rv-text-secondary);
}
svg {
  width: 16px;
  flex: none;
}
p,
.new-key,
.section-heading a {
  font-size: 13px;
}
.guide a {
  color: var(--rv-primary);
  text-decoration: none;
}
.guide a:hover {
  text-decoration: underline;
}
.gateway-tabs {
  justify-self: start;
  flex-wrap: wrap;
  max-width: 100%;
}
.layout {
  display: grid;
  grid-template-columns: minmax(335px, 0.8fr) minmax(0, 1.2fr);
  align-items: start;
  gap: 18px;
}
.scope,
.config,
.range {
  display: grid;
  align-content: start;
  grid-template-columns: minmax(0, 1fr);
  min-width: 0;
  gap: 15px;
}
.scope,
.config {
  padding: 22px;
}
.scope label:not(.check) {
  display: grid;
  gap: 6px;
  font-weight: 500;
  font-size: 13px;
}
select,
.finder input {
  display: block;
  box-sizing: border-box;
  min-width: 0;
  width: 100%;
  padding: 0 10px;
  height: 38px;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  color: var(--rv-text);
  font: inherit;
}
.finder {
  position: relative;
}
.finder svg {
  position: absolute;
  left: 10px;
  top: 11px;
  color: var(--rv-text-secondary);
}
.finder input {
  padding-left: 33px;
}
.notice,
.focus,
.tag {
  background: var(--rv-primary-soft);
  padding: 10px 12px;
  border-radius: 8px;
  color: var(--rv-text);
}
.focus {
  flex-wrap: wrap;
}
.focus button {
  margin-left: auto;
}
.notice {
  line-height: 1.65;
}
.new-key {
  justify-self: start;
}
.tag {
  font-size: 12px;
  padding: 3px 8px;
  color: var(--rv-primary);
}
.ready {
  font-size: 12px;
  color: var(--el-color-success);
  gap: 3px;
}
.range {
  border-top: 1px solid var(--rv-border);
  padding-top: 18px;
  gap: 9px;
}
.group-title,
.modes button {
  font: inherit;
  cursor: pointer;
  color: inherit;
  background: none;
  border: 0;
  text-align: left;
}
.modes {
  font-size: 12px;
  gap: 2px;
  padding: 3px;
  border-radius: 8px;
  flex-wrap: wrap;
  background: var(--rv-bg);
}
.modes button {
  flex: auto;
  padding: 6px;
  text-align: center;
  border-radius: 6px;
}
.modes button[aria-pressed="true"] {
  color: var(--rv-primary);
  background: var(--rv-surface);
}
.group-title {
  width: 100%;
  padding: 10px 0;
  flex-wrap: wrap;
}
.group-title svg {
  width: 13px;
}
.group-title[aria-expanded="false"] svg {
  transform: rotate(-90deg);
}
.group-title span {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.group-title small {
  margin-left: auto;
}
.model-group + .model-group {
  border-top: 1px solid var(--rv-border);
}
.model-row {
  padding: 7px 4px 7px 21px;
  align-items: flex-start;
  border-radius: 7px;
}
input[type="checkbox"] {
  accent-color: var(--rv-primary);
}
.model-row > div {
  flex: 1;
  min-width: 0;
}
.model-row b {
  font-size: 13px;
  font-weight: 500;
}
.model-row small:not(.tag),
.model-row code {
  display: block;
  font-size: 12px;
}
.model-row.highlight {
  background: var(--rv-primary-soft);
}
.empty {
  text-align: center;
  display: grid;
  justify-items: center;
  gap: 9px;
  padding: 65px 15px;
}
.empty svg {
  width: 32px;
  margin-bottom: 6px;
}
.empty b {
  font-size: 16px;
  color: var(--rv-text);
}
@media (max-width: 1010px) {
  .layout {
    grid-template-columns: minmax(0, 1fr);
  }
  .scope,
  .config {
    padding: 16px;
  }
  .heading p {
    max-width: 56vw;
  }
}
@media (max-width: 560px) {
  .guide {
    gap: 14px;
  }
  .heading p {
    display: none;
  }
  .gateway-tabs {
    gap: 2px;
    width: 100%;
    justify-content: space-between;
  }
  .gateway-tabs[aria-label="接入客户端"] {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
  .gateway-tabs button {
    font-size: 12px;
    padding-inline: 3px;
  }
  .sdk-name {
    display: none;
  }
  .model-row {
    padding-left: 8px;
  }
}
</style>
