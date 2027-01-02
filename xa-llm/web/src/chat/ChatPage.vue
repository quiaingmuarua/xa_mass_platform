<script setup lang="ts">
import { computed, inject, nextTick, onMounted, ref, watch } from "vue";
import { ElSelect, ElOption, ElDrawer } from "element-plus";
import "element-plus/es/components/select/style/css";
import "element-plus/es/components/option/style/css";
import {
  ChatLineRound,
  Clock,
  Cpu,
  Delete,
  EditPen,
  Promotion,
  VideoPause,
  VideoCamera,
  Document,
  Key
} from "@element-plus/icons-vue";
import CopyValue from "../shared/CopyValue.vue";
import PriceTable from "../shared/PriceTable.vue";
import { useJourney } from "../shared/journey";
import {
  destinationFor,
  guideLocation,
  clients,
  textProtocols,
  canExtend
} from "../consumption/access";
import { useKeys, quoteFor, groupOffers } from "../consumption/keys";
import { priceSummary, sumPoints } from "../shared/pricing";
import type { ChatMockControls } from "./mock";
import {
  chatSessionKey,
  INPUT_LIMIT,
  turnStatusText,
  type Turn,
  type Destination
} from "./session";
import { utf8Bytes, type TextProtocol } from "./source";
import { diagnostics, executions, failureMessage, requests } from "./report";

const props = defineProps<{ mock?: ChatMockControls; base?: string }>();
const journey = useJourney();
const chat = inject(chatSessionKey)!;
const { current, conversations, selected, availability, catalog, videoMode } = chat;
const {
  select,
  keys,
  choices,
  fixed,
  scope,
  chosen,
  visible: groups,
  forKey,
  remember,
  recall,
  prices,
  error,
  run,
  load,
  busy: reading,
  groupGap,
  membership,
  authorization
} = useKeys(props.base ?? "");
const videoModels = computed(
  () =>
    catalog.value?.videoModels?.filter((model) =>
      groups.value.some((g) => groupOffers(g, model, "seedance"))
    ) ?? []
);
const videoSelection = computed(
  () =>
    catalog.value &&
    select(catalog.value, {
      model: chat.video.model,
      protocol: "seedance",
      group: chat.video.group,
      keyId: chat.video.keyId
    })
);
const videoKeys = computed(() => videoSelection.value?.matches.map((m) => m.key) ?? []);
const toolSupport = computed(
  () => catalog.value?.modelProfiles?.[current.value.model]?.capabilities?.toolCalling
);
const usedTools = computed(() => current.value.turns.some((t) => executions(t) > 0));
const ready = ref(false);
const historyDrawer = ref(false),
  dataDrawer = ref(false),
  secret = ref(""),
  raw = ref(""),
  dataError = ref("");
const modelName = (id: string) => catalog.value?.modelDisplayNames?.[id] || id;
const activeKey = computed(() =>
  keys.value.find((k) => k.keyId === current.value.keyId)
);
const requiresKey = computed(() => !!catalog.value?.consumptionEnabled);
const options = computed(() =>
  (catalog.value?.playgroundModels ?? []).filter(
    (m) => !fixed || groups.value.some((g) => groupOffers(g, m))
  )
);
const selection = computed(() => {
  const c = current.value;
  return (
    catalog.value &&
    select(catalog.value, {
      model: c.model,
      keyId: c.keyId,
      group: c.keyId ? undefined : c.group
    })
  );
});
const available = computed(() => selection.value?.matches.map((m) => m.key) ?? []);
const protocolLabel = (p?: TextProtocol) =>
  p === "openai_responses" ? "Responses" : "Messages";
const allowedProtocols = computed(() => {
  if (!requiresKey.value && !fixed) return ["anthropic_messages"] as TextProtocol[];
  const result = selection.value;
  return textProtocols.filter((p) =>
    current.value.keyId
      ? result?.selected?.protocols.includes(p)
      : result?.offers.some((o) => o.protocols.includes(p))
  );
});
const routed = computed(() => selection.value?.selected?.channel);
const incompatible = computed(
  () =>
    current.value.protocol &&
    allowedProtocols.value.length &&
    !allowedProtocols.value.includes(current.value.protocol)
);
const changed = computed(() => {
  const c = current.value;
  return (
    !!c.keyId &&
    !!routed.value &&
    ((!!c.channel && c.channel !== routed.value) ||
      (!!c.authorization && authorization.value !== c.authorization) ||
      (!!c.group && c.group !== activeKey.value?.groupIdentity))
  );
});
function target(
  model: string,
  keyId = current.value.keyId,
  protocol = current.value.protocol
): Destination {
  const result = select(catalog.value!, { model, keyId, protocol });
  if (result.selected)
    return destinationFor(model, result.selected, authorization.value, protocol);
  // Keep the requested pair visible even if it cannot be sent. Changing a
  // model or credential must never implicitly change the wire protocol.
  return { model, keyId, protocol };
}
function refresh() {
  if (reading.value) return;
  ready.value = false;
  void run(async () => {
    await load();
    chat.checkSecrets(keys.value);
    ready.value = true;
  });
}
watch(
  [current, selection, ready, () => current.value.model, () => current.value.protocol],
  () => {
    const c = current.value;
    if (!c || !ready.value || !requiresKey.value || c.keyRevoked) return;
    const chosen = selection.value?.selected;
    if (fixed) scope.value = activeKey.value?.groupIdentity ?? c.group ?? "";
    if (!chosen || incompatible.value) return;
    if (!c.keyId && !c.turns.length && !c.draft) {
      Object.assign(
        c,
        destinationFor(c.model, chosen, authorization.value, c.protocol)
      );
    }
    if (!c.keyId) return;
    c.channel ??= chosen.channel;
    c.protocol ??= allowedProtocols.value[0];
    c.group ??= chosen.key.groupIdentity;
    c.authorization ??= authorization.value;
    if (!changed.value) remember("playground", chosen.key);
  },
  { immediate: true }
);
const access = computed(() => {
  const c = current.value;
  if (!requiresKey.value && !c.keyId)
    return chat.personalBearer ? "当前部署未开通个人 Key 消费，请联系管理员。" : "";
  if (error.value) return error.value;
  if (!ready.value || reading.value) return "正在核对个人 Key…";
  if (groupGap.value) return groupGap.value;
  if (c.keyRevoked) return "原 Key 已撤销，请选择其他 Key 或创建新 Key。";
  if (changed.value) return "授权或渠道已变化，请确认当前价格后另开会话。";
  if (!catalog.value || !options.value.includes(c.model))
    return "当前型号无法对话，请核对授权。";
  if (incompatible.value)
    return (
      "当前选择不支持 " +
      protocolLabel(c.protocol) +
      "，请明确选择其他协议、型号或 Key。"
    );
  if (!c.keyId)
    return available.value.length
      ? "请选择个人 Key，确认消费组和价格。"
      : "请为此模型创建个人 Key。";
  if (selection.value?.reason) return selection.value.reason;
  if (!routed.value || !c.channel) return "请核对授权后重新选择个人 Key。";
  return "";
});
const canCreate = computed(
  () =>
    ready.value &&
    !error.value &&
    !changed.value &&
    !groupGap.value &&
    options.value.includes(current.value.model) &&
    !available.value.length &&
    !!selection.value?.offers.length
);
const keyAction = computed(() => {
  const maker = catalog.value?.modelProviders?.[current.value.model];
  return maker && keys.value.some((k) => canExtend(k, maker, forKey(k)))
    ? "扩展已有 Key 或新建"
    : "为 " + current.value.model + " 创建 Key";
});
function goal() {
  const model = current.value.model;
  return {
    destination: "playground" as const,
    model,
    group: current.value.group,
    channel: current.value.channel,
    protocol:
      (current.value.protocol ?? allowedProtocols.value[0]) === "openai_responses"
        ? ("responses" as const)
        : ("messages" as const)
  };
}
const latest = computed(() => current.value.turns.at(-1));
const busy = computed(() => latest.value?.status === "streaming");
const oversized = computed(() => utf8Bytes(current.value.draft) > INPUT_LIMIT);
const needSecret = computed(
  () => !!current.value?.keyId && !chat.hasSecret(current.value.keyId)
);
const title = (prompt?: string) =>
  prompt?.trim().split("\n")[0]?.slice(0, 42) || "新会话";
const textarea = ref<HTMLTextAreaElement>(),
  transcript = ref<HTMLElement>();
let follow = true;
function scroll() {
  void nextTick(() => {
    if (follow && transcript.value)
      transcript.value.scrollTop = transcript.value.scrollHeight;
  });
}
function scrolled() {
  const t = transcript.value;
  if (t) follow = t.scrollHeight - t.scrollTop - t.clientHeight < 56;
}
function switchMode(mode: "text" | "agent" | "video") {
  videoMode.value = mode === "video";
  if (videoMode.value) return;
  const { model, keyId, channel, protocol, group, authorization, returnGuide } =
    current.value;
  chat.switchTo({
    model,
    keyId,
    channel,
    protocol,
    group,
    authorization,
    returnGuide,
    agent: mode === "agent"
  });
}
function updateSecret() {
  if (current.value.keyId && /^xllm_[\w-]{43}$/.test(secret.value.trim())) {
    chat.provideSecret(current.value.keyId, secret.value);
    secret.value = "";
    textarea.value?.focus();
  }
}
function clearLocal() {
  if (
    !window.confirm(
      "清空当前标签页的对话、数据和草稿？未完成的文本任务会停止。账单和视频任务不会删除。"
    )
  )
    return;
  chat.reset();
  historyDrawer.value = false;
}
function openData() {
  raw.value = current.value.data ? JSON.stringify(current.value.data, null, 2) : "";
  dataError.value = "";
  dataDrawer.value = true;
}
async function example() {
  const c = current.value;
  const drawer = dataDrawer.value;
  const { exampleData, parseData } = await import("./data-tools");
  if (current.value !== c || drawer !== dataDrawer.value || busy.value) return;
  chat.setData(parseData(exampleData));
  raw.value = "";
  dataDrawer.value = false;
  if (!current.value.draft)
    current.value.draft = "比较各区域的销售额，并找出金额最大的订单。";
}
async function applyData() {
  const c = current.value;
  try {
    const { parseData } = await import("./data-tools");
    if (current.value !== c || !dataDrawer.value || busy.value) return;
    chat.setData(parseData(raw.value));
    raw.value = "";
    dataDrawer.value = false;
  } catch (e) {
    dataError.value = e instanceof Error ? e.message : "数据格式错误";
  }
}
function clearData() {
  if (busy.value) return;
  chat.clearData();
  raw.value = "";
  dataDrawer.value = false;
}
function newConversation() {
  historyDrawer.value = false;
  chat.create();
  void nextTick(() => textarea.value?.focus());
}
function remove(id: number) {
  if (window.confirm("删除这段会话？正在执行的任务会停止。")) chat.remove(id);
}
function submit() {
  if (access.value || busy.value || needSecret.value) return;
  follow = true;
  void chat.send();
}
function keydown(e: KeyboardEvent) {
  if (e.key === "Enter" && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
    e.preventDefault();
    if (!e.repeat) submit();
  }
}
function consumption(turn: Turn) {
  const steps = requests(turn);
  const charged = steps.flatMap((s) => (s.debited ? [s.debited] : []));
  const states = new Set(
    steps
      .filter((s) => !s.debited)
      .map(
        (s) =>
          s.settlement ??
          (s.lookup === "mismatch"
            ? "记录与本次请求不符"
            : s.lookup === "unavailable"
              ? "消费记录读取失败"
              : "消费待核对")
      )
  );
  return [
    ...(charged.length ? ["已扣款 " + sumPoints(charged) + " 积分"] : []),
    ...(steps.some((s) => s.unpriced) ? ["缺少标准价"] : []),
    ...states
  ].join(" · ");
}
function total(t: Turn, key: "inputTokens" | "outputTokens" | "cacheRead") {
  const steps = requests(t);
  if (!steps.length || steps.some((s) => s[key] == null)) return "—";
  const sum = steps.reduce((n, s) => n + s[key]!, 0);
  return Number.isSafeInteger(sum) ? sum : "—";
}
watch([selected, () => current.value.keyId, videoMode], () => {
  secret.value = "";
  raw.value = "";
  dataDrawer.value = false;
  follow = true;
  scroll();
});
watch(
  () => [
    latest.value?.id,
    latest.value?.reply,
    latest.value?.status,
    latest.value?.tools.length
  ],
  scroll
);
watch(
  () => current.value.draft,
  () =>
    void nextTick(() => {
      const el = textarea.value;
      if (el) {
        el.style.height = "auto";
        el.style.height = Math.min(160, Math.max(el.scrollHeight, 48)) + "px";
      }
    })
);
onMounted(async () => {
  await chat.load();
  if (requiresKey.value || (props.mock && props.base)) refresh();
  scroll();
});
const toolLabels: Record<string, string> = {
  describe_data: "读取字段和记录数",
  aggregate_rows: "统计数据",
  query_rows: "查询记录"
};
const selectionLabels: Record<string, string> = {
  initial: "首次选择",
  reused: "复用首选",
  borrowed: "借用其他 Provider",
  independent: "独立选择"
};
</script>

<template>
  <section
    v-if="availability !== 'enabled'"
    class="llm-panel chat-notice"
    role="status"
  >
    <p>
      {{
        availability === "loading"
          ? "正在读取模型目录…"
          : availability === "disabled"
            ? "当前环境未启用 XA LLM。"
            : chat.catalogError.value
      }}
    </p>
    <button
      v-if="availability === 'unavailable'"
      class="llm-button"
      @click="chat.load(true)"
    >
      重新连接
    </button>
  </section>
  <section v-else class="chat-workspace" aria-label="Playground">
    <header class="toolbar">
      <div class="modes">
        <button
          :aria-pressed="!videoMode && !current.agent"
          @click="switchMode('text')"
        >
          <ChatLineRound />文本对话
        </button>
        <button
          :aria-pressed="!videoMode && !!current.agent"
          @click="switchMode('agent')"
        >
          <Cpu />Agent 体验
        </button>
        <button
          v-if="fixed && fixed.video"
          :aria-pressed="videoMode"
          @click="switchMode('video')"
        >
          <VideoCamera />视频生成
        </button>
      </div>
      <div class="actions">
        <button v-if="!videoMode" aria-label="新建会话" @click="newConversation">
          <EditPen /><span>新建会话</span>
        </button>
        <button aria-label="历史记录" @click="historyDrawer = true">
          <Clock /><span>历史</span>
        </button>
      </div>
    </header>
    <ElDrawer
      v-model="historyDrawer"
      title="会话记录"
      size="min(370px,100%)"
      direction="rtl"
    >
      <div class="library">
        <p>仅当前标签页保留。退出登录将清空记录，刷新后须重新输入个人 Key。</p>
        <div v-for="item in conversations" :key="item.id" class="thread">
          <button
            data-testid="chat-conversation"
            :aria-current="item.id === selected ? 'true' : undefined"
            @click="
              selected = item.id;
              videoMode = false;
              historyDrawer = false;
            "
          >
            <strong>{{ title(item.turns[0]?.prompt || item.draft) }}</strong>
            <small
              >{{ item.agent ? "Agent · " : "" }}{{ modelName(item.model) }} ·
              {{ item.turns.length }} 轮{{
                item.turns.at(-1)?.status === "streaming" ? " · 运行中" : ""
              }}</small
            >
          </button>
          <button aria-label="删除会话" @click="remove(item.id)"><Delete /></button>
        </div>
        <button class="llm-text" @click="clearLocal">清空体验记录</button>
      </div>
    </ElDrawer>
    <small v-if="chat.memoryOnly.value" role="status"
      >浏览器存储不可用或已满，当前内容仅保留在内存。</small
    >
    <component
      :is="fixed.video"
      v-if="videoMode && fixed && fixed.video"
      :base="base"
      :models="videoModels"
      :matches="videoKeys"
      :preferred="videoSelection?.selected?.key.keyId"
      :recent="recall('seedance', chat.video.group)"
      :busy="reading"
      :error="error"
      @refresh="refresh"
      @chosen="remember('seedance', $event)"
    />
    <template v-else>
      <div class="selection">
        <div class="pickers">
          <ElSelect
            :model-value="current.model"
            :disabled="busy"
            filterable
            placeholder="搜索模型"
            aria-label="模型"
            class="model-picker"
            @change="(model: string) => journey.play(target(model))"
          >
            <ElOption
              v-for="model in options"
              :key="model"
              :value="model"
              :label="modelName(model)"
            >
              <span>{{ modelName(model) }}</span
              ><small v-if="model !== modelName(model)"> · {{ model }}</small>
            </ElOption>
          </ElSelect>
          <label v-if="requiresKey || keys.length" class="keys">
            <Key /><select
              aria-label="使用个人 Key"
              :disabled="busy || reading"
              :value="current.keyId ?? ''"
              @change="
                journey.play(
                  target(current.model, ($event.target as HTMLSelectElement).value)
                )
              "
            >
              <option disabled value="">选择个人 Key</option>
              <option
                v-for="k in keys"
                :key="k.keyId"
                :value="k.keyId"
                :disabled="!available.includes(k)"
              >
                {{ k.name }} ·
                {{
                  k.groupName ||
                  selection?.matches.find((m) => m.key.keyId === k.keyId)?.choice
                    .displayName ||
                  "不适用"
                }}
                · {{ k.keyId.slice(0, 8)
                }}{{
                  k.keyId === recall("playground") && available.length > 1
                    ? " · 最近使用"
                    : ""
                }}
              </option>
            </select>
          </label>
          <select
            aria-label="调用协议"
            class="protocol"
            :disabled="
              busy || reading || (!incompatible && allowedProtocols.length < 2)
            "
            :value="current.protocol || allowedProtocols[0]"
            @change="
              journey.play(
                target(
                  current.model,
                  current.keyId,
                  ($event.target as HTMLSelectElement).value as TextProtocol
                )
              )
            "
          >
            <option
              v-if="current.protocol && !allowedProtocols.includes(current.protocol)"
              disabled
              :value="current.protocol"
            >
              {{ protocolLabel(current.protocol) }} · 不适用
            </option>
            <option v-for="p in allowedProtocols" :key="p" :value="p">
              {{ protocolLabel(p) }}
            </option>
          </select>
          <router-link
            v-if="current.returnGuide"
            :to="guideLocation(current.returnGuide)"
            >返回 {{ clients[current.returnGuide.client] }} 配置</router-link
          >
          <router-link
            v-if="requiresKey"
            :to="{ path: '/llm/keys', state: { fromPlayground: true } }"
            >管理 Key</router-link
          >
        </div>
        <div v-if="routed && ready && !error && choices[routed]" class="cost">
          <details class="chat-price">
            <summary>
              {{ chosen?.name || membership?.name }} ·
              {{ choices[routed].displayName }} ·
              {{
                fixed && chosen
                  ? quoteFor(chosen, current.model).label
                  : priceSummary(
                      prices[current.model]?.rates,
                      choices[routed].multiplier
                    )
              }}
            </summary>
            <PriceTable
              :rates="prices[current.model]?.rates"
              :revision="prices[current.model]?.revision"
              :multiplier="choices[routed].multiplier"
            />
            <small>按每次请求准入时的价格结算。</small>
            <button class="llm-text" :disabled="busy || reading" @click="refresh">
              刷新价格
            </button>
          </details>
          <button
            v-if="requiresKey && !needSecret && !mock"
            class="llm-text"
            :disabled="busy"
            @click="chat.provideSecret(current.keyId!)"
          >
            清除密钥
          </button>
        </div>
        <div v-if="access" class="hint" role="status">
          <span>{{ access }}</span>
          <button
            v-if="changed"
            class="llm-button"
            @click="journey.play(target(current.model, current.keyId))"
          >
            确认并新建会话
          </button>
          <button
            v-if="canCreate"
            class="llm-button primary-action"
            @click="journey.createFor(goal())"
          >
            {{ keyAction }}
          </button>
          <button
            v-if="groupGap && journey.joinFor"
            class="llm-button"
            @click="journey.joinFor(current.model ? goal() : undefined)"
          >
            选择分组并继续
          </button>
          <button v-if="!reading" class="llm-text" @click="refresh">
            {{ error ? "重新读取" : "刷新资格" }}
          </button>
        </div>
        <div v-else-if="needSecret" class="unlock">
          <input
            v-model="secret"
            aria-label="个人 Key 密钥"
            placeholder="粘贴所选个人 Key，xllm_…"
            autocomplete="off"
            spellcheck="false"
            type="password"
            @keydown.enter.prevent="updateSecret"
          />
          <button
            class="llm-button"
            :disabled="!/^xllm_[\w-]{43}$/.test(secret.trim())"
            @click="updateSecret"
          >
            本次使用
          </button>
          <small>密钥只留在内存，不会随页面刷新恢复。</small>
        </div>
        <div v-if="current.agent" class="data-line">
          <button :disabled="busy" class="llm-text" @click="openData">
            <Document />{{
              current.data ? current.data.length + " 行数据" : "提供本页数据"
            }}
          </button>
          <template v-if="!current.data && current.turns.length">
            <small>原始数据和工具上下文已清除。重新提供数据会新建任务。</small>
            <button class="llm-text" @click="current.agent = false">
              仅用问答继续
            </button>
          </template>
          <small v-else
            ><template v-if="usedTools">本会话已执行工具。</template
            ><template v-else-if="toolSupport === false"
              >模型资料标记为不支持工具。</template
            ><template v-else-if="toolSupport == null">模型工具能力待验证。</template
            >工具结果会发给所选模型，每次任务最多调用模型 6
            次，按组内规则逐次计量。</small
          >
        </div>
      </div>
      <ElDrawer
        v-model="dataDrawer"
        size="min(490px,100%)"
        title="本页数据"
        @closed="raw = ''"
      >
        <div class="library">
          <p>
            粘贴 JSON 数组，最多 1,000 行、256
            KiB。数据仅留在当前会话内存，刷新后清空。更换数据会新建会话。
          </p>
          <textarea
            v-model="raw"
            aria-label="本页 JSON 数据"
            rows="12"
            placeholder='[{"region":"上海","amount":1280}]'
          />
          <p v-if="dataError" role="alert">{{ dataError }}</p>
          <strong>允许使用的工具</strong>
          <p>查看字段和行数 · 条件查询和排序 · 分组统计</p>
          <small
            >工具在本页执行。返回给模型的行数据和统计结果会进入请求，请避免提供敏感信息。</small
          >
          <button
            class="llm-button primary-action"
            :disabled="busy || !raw.trim()"
            @click="applyData"
          >
            使用这份数据
          </button>
          <button class="llm-text" @click="example">载入示例数据</button>
          <template v-if="current.data">
            <small
              >清除数据会移除本会话的数据集和工具输入输出。问答和草稿仍会保留，可能含有引用。要移除这些内容，请删除会话。</small
            >
            <button class="llm-text" :disabled="busy" @click="clearData">
              清除数据
            </button>
          </template>
        </div>
      </ElDrawer>
      <div
        ref="transcript"
        class="chat-transcript"
        role="log"
        aria-label="对话消息"
        aria-live="off"
        @scroll="scrolled"
      >
        <div v-if="!current.turns.length" class="chat-empty">
          <span class="symbol"
            ><Cpu v-if="current.agent" /><ChatLineRound v-else
          /></span>
          <h2>
            {{
              current.agent
                ? "让模型使用本页工具"
                : modelName(current.model) || "选择可用模型"
            }}
          </h2>
          <p v-if="current.agent">
            {{
              current.data
                ? "可以提问了，模型将根据需要查询或统计数据。"
                : "提供一份数据，体验模型自主选择工具和多步分析。"
            }}
          </p>
          <p v-else>输入问题，查看流式回复与本次消费。</p>
          <button
            v-if="current.agent && !current.data"
            class="llm-button"
            @click="example"
          >
            载入示例数据
          </button>
          <div v-if="!current.keyId && available.length" class="identity-list">
            <button
              v-for="k in available"
              :key="k.keyId"
              class="llm-button"
              @click="journey.play(target(current.model, k.keyId))"
            >
              {{ k.name }} · {{ k.groupName || k.keyId.slice(0, 8) }}
              <small v-if="k.keyId === recall('playground')">最近使用</small>
            </button>
          </div>
        </div>
        <article v-for="turn in current.turns" :key="turn.id" class="chat-turn">
          <div class="question" data-testid="chat-user-message">{{ turn.prompt }}</div>
          <div class="speaker">
            <b>{{ modelName(turn.model) }}</b>
            <span
              class="chat-status"
              data-testid="chat-turn-status"
              :class="turn.status"
              role="status"
              >{{
                turn.status === "incomplete" && turn.agent
                  ? "Agent 任务未完成"
                  : turn.status === "complete" && turn.agent && !executions(turn)
                    ? "已回答，本次未执行工具"
                    : turnStatusText[turn.status]
              }}</span
            >
            <CopyValue v-if="turn.reply" :value="turn.reply" label="回答" />
          </div>
          <details v-for="call in turn.tools" :key="call.id" class="tool">
            <summary>
              {{ toolLabels[call.name] ?? call.name }} ·
              {{
                call.ms != null
                  ? call.ms < 1
                    ? "不到 1 ms"
                    : call.ms + " ms"
                  : turn.status === "streaming"
                    ? "准备执行"
                    : "未完成"
              }}
            </summary>
            <code>{{ call.name }}</code>
            <pre v-if="call.output !== undefined">{{
              JSON.stringify({ input: call.input, output: call.output }, null, 2)
            }}</pre>
            <small v-else>没有保留工具数据。</small>
          </details>
          <div class="answer" data-testid="chat-assistant-message">
            <template v-if="turn.status === 'streaming'">{{ turn.reply }}</template
            ><template v-else
              ><template v-for="(part, i) in turn.reply.split('```')" :key="i">
                <pre v-if="i % 2"><code>{{part}}</code></pre>
                <template v-else>{{ part }}</template></template
              ></template
            >
          </div>
          <small v-if="!turn.reply && turn.status === 'streaming'">等待模型响应…</small>
          <p
            v-if="turn.status === 'incomplete' || turn.status === 'stopped'"
            role="status"
            class="hint"
          >
            {{ failureMessage(turn) }}。本轮不会进入下次上下文，请核对已发生的消费。
            <button
              class="llm-text"
              :disabled="busy || !!current.draft"
              @click="
                current.draft = turn.prompt;
                textarea?.focus();
              "
            >
              放回输入框
            </button>
          </p>
          <div v-if="turn.status !== 'streaming'" class="chat-meta">
            <span v-if="turn.agent || turn.tools.length"
              >{{ requests(turn).length }} 次模型请求 ·
              {{ executions(turn) }} 次工具执行</span
            >
            <span v-if="turn.firstDataMs != null">首段 {{ turn.firstDataMs }} ms</span>
            <span v-if="turn.elapsedMs != null">耗时 {{ turn.elapsedMs }} ms</span>
            <span
              v-if="
                turn.steps.some((t) => t.inputTokens != null || t.outputTokens != null)
              "
              >总输入 {{ total(turn, "inputTokens") }}
              <template v-if="turn.steps.some((t) => t.cacheRead != null)">
                · 缓存读取 {{ total(turn, "cacheRead") }}</template
              >
              · 输出 {{ total(turn, "outputTokens") }} Tokens</span
            >
            <template v-if="requiresKey">
              <span v-if="turn.steps.some((s) => s.messageId)">
                平台交付 {{ turn.steps.filter((s) => s.verified).length }} /
                {{ requests(turn).length }} 已确认
              </span>
              <b>{{ consumption(turn) }}</b>
            </template>
            <CopyValue
              :value="() => diagnostics(current, turn)"
              label="诊断信息"
              caption
            />
            <router-link
              v-if="turn.steps.length === 1 && turn.trace.messageId"
              :to="{ path: '/llm/usage', query: { messageId: turn.trace.messageId } }"
              >查看本次调用</router-link
            >
          </div>
          <details v-if="turn.steps.some((s) => s.messageId)" class="receipt">
            <summary>执行详情</summary>
            <div v-for="(s, i) in turn.steps" :key="i" class="step">
              <strong>第 {{ i + 1 }} 次 · {{ protocolLabel(current.protocol) }}</strong>
              <span v-if="current.channel">渠道 {{ current.channel }}</span>
              <span v-if="s.omittedArguments"
                >浏览器已兼容工具开始事件省略的初始参数</span
              >
              <code v-if="s.messageId">请求 {{ s.messageId }}</code>
              <span v-if="s.elapsedMs != null"
                >耗时 {{ s.elapsedMs }} ms<template v-if="s.firstDataMs != null">
                  · 首段 {{ s.firstDataMs }} ms</template
                ></span
              >
              <span v-if="s.inputTokens != null || s.outputTokens != null"
                >总输入 {{ s.inputTokens ?? "—" }} · 输出
                {{ s.outputTokens ?? "—" }} Tokens</span
              >
              <span v-if="s.responseModel"
                >{{ s.responseModel }} · {{ s.stopReason }}</span
              >
              <span
                v-if="
                  s.ordinaryInput != null || s.cacheRead != null || s.cacheWrite != null
                "
                >普通输入 {{ s.ordinaryInput ?? "—" }} · 缓存读取
                {{ s.cacheRead ?? "—" }} · 缓存写入 {{ s.cacheWrite ?? "—" }}</span
              >
              <span v-if="s.provider">Provider {{ s.provider }}</span>
              <span v-if="s.preferredProvider">首选 {{ s.preferredProvider }}</span>
              <span v-if="s.selection" data-testid="chat-selection">{{
                selectionLabels[s.selection]
              }}</span>
              <span v-if="s.workerId" data-testid="chat-worker"
                >Worker {{ s.workerId }}</span
              >
              <span v-if="s.verified != null">{{
                s.verified ? "已确认平台交付" : "未确认完整交付"
              }}</span>
              <span v-else-if="s.messageId">{{
                s.lookup === "mismatch"
                  ? "调用身份不符"
                  : s.lookup === "unavailable"
                    ? "回执读取失败"
                    : "平台交付待核对"
              }}</span>
              <span>{{ s.settlement }}</span>
              <router-link
                v-if="s.messageId && turn.steps.length > 1"
                :to="{ path: '/llm/usage', query: { messageId: s.messageId } }"
                >查看本次调用</router-link
              >
            </div>
            <button
              v-if="
                !mock &&
                turn.status !== 'streaming' &&
                turn.steps.some(
                  (s) => s.messageId && (s.verified === undefined || !s.settlement)
                )
              "
              class="llm-text"
              @click="chat.reconcile(turn, current)"
            >
              核对消费
            </button>
          </details>
        </article>
      </div>
      <form class="chat-composer" @submit.prevent="submit">
        <textarea
          ref="textarea"
          v-model="current.draft"
          aria-label="消息"
          autocomplete="off"
          placeholder="输入消息…"
          rows="2"
          :aria-invalid="oversized"
          @keydown="keydown"
        />
        <div class="chat-controls">
          <small v-if="oversized" role="alert"
            >消息超过 {{ INPUT_LIMIT / 1024 }} KiB，请缩短后再发送。</small
          >
          <label v-else-if="mock"
            >模拟场景
            <select
              aria-label="模拟场景"
              :value="mock.scenario"
              @change="mock.selectScenario(($event.target as HTMLSelectElement).value)"
            >
              <option v-for="s in mock.scenarios" :key="s.id" :value="s.id">
                {{ s.label }}
              </option>
            </select></label
          >
          <small v-else>Enter 发送 · Shift + Enter 换行</small>
          <button
            v-if="busy && latest"
            type="button"
            class="send"
            @click="chat.stop(latest)"
          >
            <VideoPause />停止接收
          </button>
          <button
            v-else
            type="submit"
            class="send"
            :disabled="
              !!access ||
              !current.model ||
              !current.draft.trim() ||
              oversized ||
              needSecret ||
              (!!current.agent && !current.data)
            "
          >
            <Promotion />发送
          </button>
        </div>
      </form>
    </template>
  </section>
</template>

<style scoped>
.chat-workspace,
.chat-notice {
  color: var(--rv-text);
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 16px;
}
.chat-workspace {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  overflow: auto;
  font-size: 14px;
}
:global(.chat-mock-root) {
  height: 100dvh;
  max-width: 1280px;
  margin: auto;
  padding: 20px;
}
button,
select,
summary {
  cursor: pointer;
}
button,
select,
input,
textarea {
  color: inherit;
  font: inherit;
}
button:disabled {
  opacity: 0.55;
  cursor: default;
}
button:focus-visible,
select:focus-visible,
input:focus-visible,
textarea:focus-visible {
  outline: 2px solid var(--rv-primary);
  outline-offset: 2px;
}
button,
select,
input {
  border-radius: 8px;
}
select,
input,
.library textarea {
  padding: 7px 10px;
  min-width: 0;
  border: 1px solid var(--rv-border);
  background: var(--rv-surface);
  font-size: 13px;
}
svg {
  flex: none;
  width: 17px;
  height: 17px;
}
small,
.cost,
.chat-meta,
.tool,
.receipt,
.library p,
.chat-controls {
  color: var(--rv-text-secondary);
  font-size: 12px;
  line-height: 1.6;
}
a,
.llm-text {
  color: var(--rv-primary);
  font-size: 13px;
}
.toolbar,
.actions,
.modes,
.pickers,
.keys,
.cost,
.data-line,
.hint,
.unlock,
.speaker,
.chat-meta,
.chat-controls,
.thread,
.identity-list {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.toolbar,
.chat-controls,
.thread {
  justify-content: space-between;
}
.toolbar {
  padding: 14px 20px 10px;
}
.modes {
  background: var(--rv-bg);
  border-radius: 10px;
  padding: 4px;
  gap: 2px;
}
.modes button,
.actions button,
.thread button,
.data-line button,
.send {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  background: none;
  border: 0;
  padding: 7px 12px;
  font: inherit;
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.modes button[aria-pressed="true"] {
  color: var(--rv-primary);
  font-weight: 600;
  background: var(--rv-surface);
  box-shadow: 0 1px 4px #10182015;
}
.actions button:hover,
.modes button:hover,
.thread button:hover,
.thread button[aria-current] {
  background: var(--rv-bg);
  color: var(--rv-primary);
}
.selection {
  padding: 6px 20px 12px;
  border-bottom: 1px solid var(--rv-border);
}
.model-picker {
  width: min(260px, 30%);
}
.keys {
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  padding-left: 9px;
  min-width: 0;
  gap: 3px;
  max-width: 380px;
  flex-wrap: nowrap;
}
.keys select {
  flex: 1;
  min-width: 0;
  max-width: 100%;
  border: none;
  padding-block: 6px;
}
.protocol:disabled {
  opacity: 1;
  cursor: default;
  color: var(--rv-text-secondary);
}
.cost,
.data-line,
.unlock,
.hint {
  margin-top: 10px;
}
.hint {
  font-size: 13px;
  overflow-wrap: anywhere;
}
.data-line button {
  background: var(--rv-bg);
  color: var(--rv-primary);
}
.unlock input {
  width: min(320px, 100%);
}
.chat-price summary:hover,
.receipt summary:hover {
  color: var(--rv-primary);
}
.chat-price[open] {
  max-height: 240px;
  overflow: auto;
  width: 100%;
}
.chat-transcript {
  flex: 1 1 0;
  min-height: 176px;
  overflow: auto;
  overscroll-behavior: contain;
  padding: 0 24px;
}
.chat-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 100%;
  text-align: center;
  gap: 10px;
  padding: 20px;
  box-sizing: border-box;
}
.symbol {
  display: grid;
  place-items: center;
  width: 50px;
  height: 50px;
  border-radius: 16px;
  background: color-mix(in srgb, var(--rv-primary) 10%, transparent);
  color: var(--rv-primary);
}
.symbol svg {
  width: 26px;
  height: 26px;
}
.chat-empty h2 {
  margin: 4px 0 0;
  font-size: 21px;
  font-weight: 600;
}
.chat-empty p {
  margin: 0 0 6px;
  color: var(--rv-text-secondary);
}
.chat-turn,
.chat-composer {
  width: min(100%, 900px);
  margin: 0 auto;
  box-sizing: border-box;
  overflow-wrap: anywhere;
}
.chat-turn {
  padding: 24px 0 16px;
}
.question {
  width: fit-content;
  margin: 0 0 22px auto;
  max-width: 82%;
  border-radius: 16px 16px 4px;
  padding: 10px 15px;
  background: color-mix(in srgb, var(--rv-primary) 11%, var(--rv-surface));
}
.question,
.answer,
pre {
  white-space: pre-wrap;
  line-height: 1.75;
}
.speaker {
  font-size: 13px;
  margin-bottom: 10px;
}
.chat-status {
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.streaming {
  color: var(--rv-primary);
}
.complete {
  color: var(--rv-success);
}
.incomplete {
  color: var(--rv-warning);
}
pre {
  padding: 14px;
  overflow: auto;
  background: var(--rv-bg);
  border: 1px solid var(--rv-border);
  border-radius: 10px;
}
.chat-meta {
  margin-top: 12px;
  gap: 5px 14px;
}
.receipt,
.tool {
  margin: 8px 0;
}
.step {
  margin: 6px 0;
  display: flex;
  flex-wrap: wrap;
  gap: 4px 16px;
  padding: 10px;
  background: var(--rv-bg);
  border-radius: 8px;
}
.chat-composer {
  width: min(calc(100% - 40px), 900px);
  margin: 12px auto 20px;
  padding: 14px 16px 10px;
  border: 1px solid var(--rv-border-strong);
  border-radius: 16px;
  box-shadow: 0 4px 20px #131c3009;
}
.chat-composer:focus-within {
  border-color: var(--rv-primary);
}
.chat-composer textarea {
  display: block;
  width: 100%;
  box-sizing: border-box;
  line-height: 1.6;
  background: transparent;
  border: 0;
  outline: none;
  resize: none;
  font-size: 15px;
}
.send {
  background: var(--rv-primary);
  color: white;
  padding: 8px 16px;
  margin-left: auto;
}
.library {
  display: flex;
  flex-direction: column;
  gap: 14px;
  color: var(--rv-text);
}
.thread {
  gap: 3px;
  flex-wrap: nowrap;
}
.thread button:first-child {
  display: grid;
  gap: 3px;
  overflow: hidden;
  text-align: left;
  flex: 1;
}
.thread strong,
.thread small {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
@media (max-width: 760px) {
  .toolbar,
  .selection {
    padding: 10px 10px 6px;
  }
  .selection {
    padding-bottom: 10px;
  }
  .modes button,
  .actions button {
    padding: 7px 8px;
    font-size: 12px;
  }
  .modes svg,
  .actions span {
    display: none;
  }
  .actions,
  .toolbar,
  .cost,
  .data-line,
  .hint,
  .unlock {
    gap: 5px;
  }
  .pickers {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 6px 8px;
  }
  .model-picker {
    width: 100%;
  }
  .protocol {
    grid-column: 2;
    grid-row: 1;
  }
  .keys {
    width: 100%;
    max-width: 100%;
    box-sizing: border-box;
  }
  .chat-transcript {
    padding: 0 12px;
  }
  .chat-composer {
    padding: 10px;
    margin: 8px auto;
    width: calc(100% - 16px);
  }
  .chat-controls small {
    font-size: 11px;
  }
  .chat-empty {
    padding: 8px;
    font-size: 13px;
  }
}
</style>
