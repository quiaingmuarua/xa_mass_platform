<script setup lang="ts">
import { computed, inject, nextTick, onMounted, ref, watch } from "vue";
import CopyValue from "../shared/CopyValue.vue";
import { ElSelect, ElOption } from "element-plus";
import "element-plus/es/components/select/style/css";
import "element-plus/es/components/option/style/css";
import { ElDrawer } from "element-plus";
import {
  Delete,
  Fold,
  Expand,
  ChatLineRound,
  EditPen,
  Promotion,
  VideoPause
} from "@element-plus/icons-vue";
import type { ChatMockControls } from "./mock";
import { chatSessionKey, INPUT_LIMIT, turnStatusText } from "./session";
import { utf8Bytes } from "./source";

import { useJourney } from "../shared/journey";
import { decide, explanation, canExtend, supports } from "../consumption/access";
import {
  useKeys,
  playgroundChannel,
  quoteFor,
  resolution,
  groupOffers
} from "../consumption/keys";
import PriceTable from "../shared/PriceTable.vue";
import { multiplierLabel, priceSummary, trim } from "../shared/pricing";
const props = defineProps<{ mock?: ChatMockControls; base?: string }>();
const journey = useJourney();
const {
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
  grouped
} = useKeys(props.base ?? "");

const collapsed = ref(false);
const historyDrawer = ref(false);
function toggleHistory() {
  if (window.matchMedia?.("(max-width: 760px)").matches) historyDrawer.value = true;
  else collapsed.value = !collapsed.value;
}
const chat = inject(chatSessionKey)!;
const { current, conversations, selected, availability, catalog } = chat;
const modelName = (id: string) => catalog.value?.modelDisplayNames?.[id] || id;
const activeKey = computed(() =>
  keys.value.find((k) => k.keyId === current.value?.keyId)
);
watch(
  activeKey,
  (key) => {
    if (!fixed) return;
    scope.value = key?.groupIdentity ?? "";
    if (key && playgroundChannel(key, forKey(key), current.value.model))
      remember("playground", key);
  },
  { immediate: true }
);
const options = computed(() => {
  if (fixed)
    return (catalog.value?.playgroundModels ?? []).filter((m) =>
      groups.value.some((g) => groupOffers(g, m, "anthropic_messages"))
    );
  const k = keys.value.find((item) => item.keyId === current.value.keyId);
  return (catalog.value?.playgroundModels ?? []).filter(
    (m) => !k || !!playgroundChannel(k, choices.value, m)
  );
});
const requiresKey = computed(() => !!catalog.value?.consumptionEnabled);
const available = computed(() =>
  keys.value.filter((k) => playgroundChannel(k, forKey(k), current.value.model))
);
const ready = ref(false);
function refresh() {
  if (reading.value) return;
  ready.value = false;
  const previous = current.value;
  void run(async () => {
    await load();
    ready.value = true;
    // A group change applies immediately. Keep any old history and draft on
    // their original conversation, even when the credential itself is unchanged.
    if (
      grouped &&
      previous === current.value &&
      previous.keyId &&
      previous.channel &&
      !previous.keyRevoked
    ) {
      const next = target(previous.model, previous.keyId);
      if (next.channel && next.channel !== previous.channel) chat.switchTo(next);
    }
  });
}
onMounted(() => {
  if (requiresKey.value || (props.mock && props.base)) refresh();
});
const access = computed(() => {
  const c = current.value;
  if (requiresKey.value) {
    if (error.value) return error.value;
    if (!ready.value || reading.value) return "正在核对个人 Key…";
    if (groupGap.value)
      return groupGap.value + (journey.joinFor ? "" : "请联系管理员核对分组。");
  }
  if (!catalog.value || !options.value.includes(c.model))
    return "当前模型无法在 Playground 中对话，请选择其他模型。";
  if (c.keyRevoked) return "原 Key 已撤销，请选择其他 Key 或创建新 Key。";
  if (!requiresKey.value && !c.keyId) return "";
  if (error.value) return error.value;
  if (!ready.value || reading.value) return "正在核对个人 Key…";
  if (fixed && !c.keyId)
    return available.value.length
      ? "选择个人 Key 以确认消费组和价格。"
      : "请为此模型创建个人 Key。";
  if (fixed && !available.value.includes(activeKey.value!))
    return "原 Key 不适用于当前型号，请切换 Key 或到 API Key 页核对授权。";
  const decision = decide(
    { ...catalog.value, consumptionEnabled: true },
    c.model,
    keys.value,
    choices.value,
    c.keyId
  );
  if (decision.state !== "ready") return explanation(decision);
  if (c.channel && c.channel !== decision.channel)
    return (
      "渠道已改变，从 " +
      c.channel +
      " 到 " +
      decision.channel +
      (grouped ? "。请在新会话中继续。" : "。请确认后另开会话。")
    );
  if (!c.keyId || !c.channel) return "请选择 Key，确认新的输入去向。";
  return "";
});
const routed = computed(() => {
  const c = current.value;
  const key = available.value.find((k) => k.keyId === c.keyId);
  return key && playgroundChannel(key, choices.value, c.model);
});
const otherKeys = computed(() =>
  keys.value
    .filter((k) => !available.value.includes(k))
    .map((k) => ({
      key: k,
      reason: catalog.value
        ? explanation(
            decide(
              { ...catalog.value, consumptionEnabled: true },
              current.value.model,
              keys.value,
              forKey(k),
              k.keyId
            )
          )
        : ""
    }))
);
const channelChanged = computed(
  () =>
    !!current.value.channel && !!routed.value && current.value.channel !== routed.value
);
const canCreate = computed(
  () =>
    catalog.value?.playgroundModels.includes(current.value.model) &&
    (fixed
      ? options.value.includes(current.value.model)
      : Object.values(choices.value).some((c) => supports(c, current.value.model)))
);
const keyAction = computed(() => {
  const { model, keyId } = current.value;
  const maker = catalog.value?.modelProviders?.[model];
  return maker &&
    keys.value.some(
      (k) => (!keyId || k.keyId === keyId) && canExtend(k, maker, choices.value)
    )
    ? "扩展已有 Key 或新建"
    : "为 " + model + " 创建 Key";
});
function target(model: string, keyId?: string) {
  if (!catalog.value) return { model };
  if (keyId) {
    const k = keys.value.find((item) => item.keyId === keyId);
    return { model, keyId, channel: k && playgroundChannel(k, forKey(k), model) };
  }
  if (fixed) {
    const { key } = resolution(
      groups.value,
      keys.value,
      model,
      "anthropic_messages",
      undefined,
      recall("playground")
    );
    return key && ready.value
      ? { model, keyId: key.keyId, channel: playgroundChannel(key, forKey(key), model) }
      : { model };
  }
  const result = decide(catalog.value, model, keys.value, choices.value);
  return result.state === "ready" && ready.value
    ? { model, keyId: result.keyId, channel: result.channel }
    : { model };
}
watch(
  [current, ready, available],
  () => {
    const c = current.value;
    if (
      !c ||
      !ready.value ||
      !requiresKey.value ||
      c.keyRevoked ||
      c.turns.length ||
      (fixed && !!c.draft) ||
      c.keyId
    )
      return;
    const next = target(c.model);
    if (next.keyId) {
      c.keyId = next.keyId;
      c.channel = next.channel;
    }
  },
  { immediate: true }
);
function selectKey(event: Event) {
  const input = event.target as HTMLSelectElement;
  const next = target(current.value.model, input.value || undefined);
  input.value = current.value.keyId ?? "";
  journey.play(next);
}
function changeModel(model: string) {
  if (model !== current.value.model) journey.play(target(model, current.value.keyId));
}
const textarea = ref<HTMLTextAreaElement>();
function restorePrompt(prompt: string) {
  if (current.value.draft || busy.value) return;
  current.value.draft = prompt;
  textarea.value?.focus();
}
const transcript = ref<HTMLElement>();
const latest = computed(() => current.value.turns.at(-1));
const busy = computed(() => latest.value?.status === "streaming");
const oversized = computed(() => utf8Bytes(current.value.draft) > INPUT_LIMIT);
const title = (prompt?: string) =>
  prompt?.trim().split("\n")[0]?.slice(0, 42) || "新会话";
let follow = true;

function scrollToLatest() {
  void nextTick(() => {
    if (follow && transcript.value)
      transcript.value.scrollTop = transcript.value.scrollHeight;
  });
}
function scrolled() {
  const el = transcript.value;
  if (el) follow = el.scrollHeight - el.scrollTop - el.clientHeight < 40;
}
function newConversation() {
  historyDrawer.value = false;
  chat.create();
  void nextTick(() => textarea.value?.focus());
}
function remove(id: number) {
  if (window.confirm("删除这段会话？正在生成的回复会停止。")) chat.remove(id);
}
watch(
  () => current.value.draft,
  () =>
    nextTick(() => {
      const box = textarea.value;
      if (box) {
        box.style.height = "auto";
        box.style.height = Math.min(188, Math.max(54, box.scrollHeight)) + "px";
      }
    })
);
function submit() {
  if (access.value) return;
  follow = true;
  void chat.send();
}
function keydown(e: KeyboardEvent) {
  if (e.key === "Enter" && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
    e.preventDefault();
    if (!e.repeat) submit();
  }
}
watch(selected, () => {
  follow = true;
  scrollToLatest();
});
watch(
  () => [latest.value?.id, latest.value?.reply, latest.value?.status],
  scrollToLatest
);
onMounted(() => {
  void chat.load();
  scrollToLatest();
});
const selectionLabels: Record<string, string> = {
  initial: "首次选择",
  reused: "复用首选",
  borrowed: "借用其他 Provider",
  independent: "独立选择"
};
</script>

<template>
  <section v-if="availability !== 'enabled'" class="chat-notice" aria-live="polite">
    <p v-if="availability === 'loading'">正在读取模型目录…</p>
    <p v-else-if="availability === 'disabled'">当前环境未启用 XA LLM。</p>
    <template v-else
      ><p>{{ chat.catalogError.value }}</p>
      <button type="button" class="chat-new" @click="chat.load(true)">
        重新连接
      </button></template
    >
  </section>
  <section
    v-else
    class="chat-workspace"
    :class="{ collapsed }"
    aria-label="模型对话 Playground"
  >
    <component
      :is="historyDrawer ? ElDrawer : 'aside'"
      v-bind="
        historyDrawer
          ? {
              modelValue: true,
              direction: 'ltr',
              size: '264px',
              title: '会话列表',
              withHeader: false
            }
          : {}
      "
      class="chat-library"
      aria-label="会话列表"
      @update:model-value="historyDrawer = false"
    >
      <header class="chat-library-heading">
        <h2>会话</h2>
        <button type="button" class="chat-new" @click="newConversation">
          <EditPen />新建会话
        </button>
      </header>
      <div class="chat-threads">
        <div v-for="item in conversations" :key="item.id" class="thread-line">
          <button
            type="button"
            class="chat-thread"
            data-testid="chat-conversation"
            :aria-current="item.id === selected ? 'true' : undefined"
            @click="
              selected = item.id;
              historyDrawer = false;
            "
          >
            <ChatLineRound /><span>{{ title(item.turns[0]?.prompt) }}</span>
            <i
              v-if="item.turns.at(-1)?.status === 'streaming'"
              class="chat-live"
              aria-label="生成中"
            /></button
          ><button class="delete-thread" aria-label="删除会话" @click="remove(item.id)">
            <Delete />
          </button>
        </div>
      </div>
      <p class="chat-retention">会话仅保留在本标签页，刷新后清空。</p>
    </component>
    <div class="chat-detail">
      <div
        v-if="requiresKey || keys.length || current.keyRevoked || current.keyId"
        class="personal-row"
      >
        <label
          >个人 Key
          <select
            aria-label="使用个人 Key"
            :disabled="busy || reading"
            :value="current.keyId || ''"
            @change="selectKey"
          >
            <option value="" :disabled="requiresKey">
              {{ requiresKey ? "选择个人 Key" : "普通模拟" }}
            </option>
            <option
              v-for="k in keys"
              :key="k.keyId"
              :value="k.keyId"
              :disabled="fixed && !available.includes(k)"
            >
              {{ k.name }} ·
              {{
                fixed
                  ? k.groupName + (available.includes(k) ? "" : " · 不适用")
                  : choices[playgroundChannel(k, choices, current.model)!]
                      ?.displayName || "需选择型号"
              }}
              ·
              {{ k.keyId.slice(0, 8) }}
            </option>
          </select>
        </label>
        <span v-if="!access || current.turns.length" role="status">{{
          access ||
          (fixed
            ? chosen?.name
            : routed
              ? "渠道 · " + choices[routed]?.displayName
              : "普通模拟")
        }}</span>
        <button
          v-if="channelChanged"
          class="llm-button"
          @click="journey.play(target(current.model, current.keyId))"
        >
          {{ grouped ? "开始新会话" : "确认新渠道" }}
        </button>
        <button
          v-if="error || (access && ready)"
          :disabled="reading"
          class="llm-text"
          @click="refresh"
        >
          {{ error ? "重新读取" : "刷新资格" }}
        </button>
        <button
          v-if="
            current.turns.length && canCreate && ready && !!access && !channelChanged
          "
          class="llm-button primary-action"
          @click="
            journey.createFor({
              model: current.model,
              destination: 'playground',
              keyId: current.keyId
            })
          "
        >
          {{ keyAction }}
        </button>
        <button
          v-if="requiresKey && groupGap && ready && journey.joinFor"
          class="llm-button primary-action"
          @click="
            journey.joinFor(
              current.model
                ? {
                    model: current.model,
                    destination: 'playground',
                    keyId: current.keyId
                  }
                : undefined
            )
          "
        >
          选择分组并继续
        </button>
        <small v-if="current.turns.length">切换 Key 将新建会话</small
        ><router-link to="/llm/keys">管理 Key</router-link>
      </div>
      <details
        v-if="routed && ready && !error && !channelChanged && choices[routed]"
        class="chat-price"
      >
        <summary>
          {{
            fixed && chosen
              ? quoteFor(chosen, current.model).label
              : priceSummary(prices[current.model]?.rates, choices[routed].multiplier)
          }}
          <template v-if="!fixed && trim(choices[routed].multiplier) !== '0'">
            · {{ multiplierLabel(choices[routed].multiplier) }}
          </template>
          · 按请求准入时定价，实际扣款见使用情况
        </summary>
        <PriceTable
          :rates="prices[current.model]?.rates"
          :revision="prices[current.model]?.revision"
          :multiplier="choices[routed].multiplier"
        />
        <button class="llm-text" :disabled="reading || busy" @click="refresh">
          刷新价格
        </button>
      </details>
      <header class="chat-detail-heading">
        <button
          type="button"
          class="chat-new history-toggle"
          aria-label="切换会话列表"
          @click="toggleHistory"
        >
          <Expand v-if="collapsed" /><Fold v-else />
        </button>
        <div class="chat-heading-text">
          <h2>对话</h2>
          <small v-if="mock">模拟对话</small>
          <small v-else-if="current.turns.length">{{
            title(current.turns[0]?.prompt)
          }}</small>
        </div>
        <ElSelect
          :model-value="current.model"
          :disabled="busy"
          filterable
          placeholder="搜索模型"
          aria-label="模型"
          class="model-picker"
          @change="changeModel"
        >
          <ElOption
            v-for="model in options"
            :key="model"
            :value="model"
            :label="modelName(model)"
            ><span>{{ modelName(model) }}</span
            ><small>
              {{
                modelName(model) !== model ? model : catalog?.modelProviders?.[model]
              }}</small
            ></ElOption
          ></ElSelect
        >
      </header>
      <div
        ref="transcript"
        class="chat-transcript"
        role="log"
        aria-label="对话消息"
        aria-live="off"
        @scroll="scrolled"
      >
        <div v-if="!current.turns.length" class="chat-empty">
          <ChatLineRound />
          <h2>{{ access ? "准备使用 " + modelName(current.model) : "开始新对话" }}</h2>
          <template v-if="access"
            ><p role="status">{{ access }}</p>
            <button
              v-if="canCreate && ready && !channelChanged"
              :class="fixed && available.length ? 'llm-text' : 'solid-action'"
              @click="
                journey.createFor({
                  model: current.model,
                  destination: 'playground',
                  keyId: current.keyId
                })
              "
            >
              {{ fixed && available.length ? "创建另一把 Key" : keyAction }}
            </button>
            <div v-if="fixed && available.length" class="play-identities">
              <button
                v-for="key in available"
                :key="key.keyId"
                class="llm-button"
                @click="journey.play(target(current.model, key.keyId))"
              >
                {{ key.name }} · {{ key.groupName }}
              </button>
            </div>
            <details v-if="otherKeys.length && ready">
              <summary>其他 Key 暂不可用 · {{ otherKeys.length }}</summary>
              <p v-for="item in otherKeys" :key="item.key.keyId">
                {{ item.key.name }} · {{ item.reason }}
              </p>
            </details>
          </template>
          <p v-else>
            {{
              current.model
                ? "使用 " + modelName(current.model) + " 进行流式对话"
                : "暂无可对话的模型"
            }}
          </p>
        </div>
        <article
          v-for="(turn, index) in current.turns"
          :key="turn.id"
          class="chat-turn"
        >
          <div class="chat-turn-head">
            <code class="chat-turn-number">#{{ index + 1 }}</code>
            <code class="chat-execution">{{ turn.model }}</code>
            <span
              :class="['chat-status', turn.status]"
              data-testid="chat-turn-status"
              role="status"
            >
              {{ turnStatusText[turn.status] }}
            </span>
            <code v-if="turn.trace.elapsedMs !== undefined" class="chat-turn-duration">
              {{ turn.trace.elapsedMs }} ms
            </code>
          </div>
          <div class="chat-turn-content">
            <div class="chat-payload">
              <span>请求</span>
              <div class="chat-text" data-testid="chat-user-message">
                {{ turn.prompt }}
              </div>
            </div>
            <div class="chat-payload">
              <span
                >输出 <CopyValue v-if="turn.reply" :value="turn.reply" label="回答"
              /></span>
              <div class="chat-text" data-testid="chat-assistant-message">
                <template v-if="turn.status === 'streaming'">{{ turn.reply }}</template>
                <template v-else>
                  <template v-for="(part, i) in turn.reply.split('```')" :key="i">
                    <pre v-if="i % 2"><code>{{part}}</code></pre>
                    <template v-else>{{ part }}</template></template
                  >
                </template>
              </div>
              <span v-if="!turn.reply" class="chat-execution">
                {{ turn.status === "streaming" ? "等待首段" : "未收到输出" }}
              </span>
            </div>
            <div class="chat-meta">
              <span v-if="turn.trace.firstDataMs !== undefined" class="chat-execution"
                >首段 {{ turn.trace.firstDataMs }} ms</span
              >
              <span v-if="turn.trace.settlement" class="chat-execution">{{
                turn.trace.settlement
              }}</span>
              <details>
                <summary>执行详情</summary>
                <div class="chat-execution diagnostics">
                  <span v-if="turn.trace.responseModel"
                    >响应模型 {{ turn.trace.responseModel }}</span
                  >
                  <span v-if="turn.trace.stopReason">{{ turn.trace.stopReason }}</span>
                  <span v-if="turn.trace.inputTokens !== undefined"
                    >输入 {{ turn.trace.inputTokens }} tokens</span
                  >
                  <span v-if="turn.trace.outputTokens !== undefined"
                    >输出 {{ turn.trace.outputTokens }} tokens</span
                  >
                  <span v-if="turn.trace.cacheRead !== undefined"
                    >缓存读取 {{ turn.trace.cacheRead }} tokens</span
                  >
                  <span v-if="turn.trace.cacheWrite !== undefined"
                    >缓存写入 {{ turn.trace.cacheWrite }} tokens</span
                  >
                  <span v-if="turn.trace.preferredProvider"
                    >首选 {{ turn.trace.preferredProvider }}</span
                  >
                  <span v-if="turn.trace.provider"
                    >Provider {{ turn.trace.provider }}</span
                  >
                  <span v-if="turn.trace.selection" data-testid="chat-selection">
                    {{ selectionLabels[turn.trace.selection ?? ""] ?? "未知" }}</span
                  >
                  <code v-if="turn.trace.workerId" data-testid="chat-worker"
                    >Worker {{ turn.trace.workerId }}</code
                  >
                  <code v-if="turn.trace.messageId"
                    >请求 {{ turn.trace.messageId }}</code
                  >
                  <code v-if="turn.trace.requestId"
                    >上游 {{ turn.trace.requestId }}</code
                  >
                </div>
              </details>
              <router-link
                v-if="turn.trace.messageId && turn.status !== 'streaming'"
                :to="{ path: '/llm/usage', query: { messageId: turn.trace.messageId } }"
                >查看本次调用</router-link
              >
            </div>
            <p
              v-if="turn.status === 'incomplete' && turn.reply"
              class="chat-execution"
              role="status"
            >
              已收到模型输出，但未能确认本次调用完整结束。可能已产生上游用量，系统没有自动重试。本轮内容不会带入下一次请求。
            </p>
            <code v-else-if="turn.reason" class="chat-execution">{{
              turn.reason === "api_error"
                ? "上游调用未完成，请核对本次调用记录后再试。"
                : turn.reason
            }}</code>
            <div
              v-if="turn.status === 'incomplete' || turn.status === 'stopped'"
              class="chat-execution"
            >
              <button
                type="button"
                class="llm-text"
                :disabled="busy || !!current.draft"
                @click="restorePrompt(turn.prompt)"
              >
                放回输入框
              </button>
              <small v-if="current.draft">请先处理已有草稿</small>
            </div>
          </div>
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
          :aria-describedby="oversized ? 'chat-input-error' : undefined"
          @keydown="keydown"
        />
        <div class="chat-controls">
          <small v-if="oversized" id="chat-input-error" role="alert"
            >消息超过 {{ INPUT_LIMIT / 1024 }} KiB，请缩短后再发送。</small
          >
          <label v-else-if="mock" class="chat-mock-controls">
            <span>模拟场景</span>
            <select
              :value="mock.scenario"
              class="chat-model-select"
              aria-label="模拟场景"
              @change="mock.selectScenario(($event.target as HTMLSelectElement).value)"
            >
              <option
                v-for="scenario in mock.scenarios"
                :key="scenario.id"
                :value="scenario.id"
              >
                {{ scenario.label }}
              </option>
            </select>
          </label>
          <small v-else>Enter 发送 · Shift + Enter 换行</small>
          <button
            v-if="busy && latest"
            type="button"
            class="chat-stop"
            @click="chat.stop(latest)"
          >
            <VideoPause />停止接收
          </button>
          <button
            v-else
            type="submit"
            class="chat-send"
            :disabled="!!access || !current.model || !current.draft.trim() || oversized"
          >
            <Promotion />发送
          </button>
        </div>
      </form>
    </div>
  </section>
</template>

<style scoped>
.personal-row,
.chat-empty {
  overflow-wrap: anywhere;
}
.chat-empty details {
  margin: 12px 0;
}
.chat-empty summary {
  cursor: pointer;
}
.chat-empty button {
  justify-self: center;
  max-width: 100%;
  white-space: normal;
}
.personal-row button {
  cursor: pointer;
}
.personal-row label {
  min-width: 0;
  max-width: 100%;
}

.diagnostics {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 16px;
  overflow-wrap: anywhere;
}
.chat-workspace,
.chat-notice {
  color: var(--rv-text);
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 16px;
  box-shadow: var(--rv-shadow);
}
.chat-notice {
  padding: 24px;
}
.chat-notice p {
  margin: 0 0 8px;
}
:global(.chat-mock-root) {
  --rv-topbar-height: 0px;
  max-width: 1440px;
  margin-inline: auto;
  padding: 24px;
}
.chat-workspace {
  display: grid;
  grid-template-columns: 200px minmax(0, 1fr);
  height: 100%;
  min-height: 0;
  overflow: hidden;
}
.chat-workspace button {
  font: inherit;
  cursor: pointer;
}
.chat-workspace button:focus-visible,
.chat-workspace select:focus-visible,
.chat-workspace textarea:focus-visible {
  outline: 2px solid var(--rv-primary);
  outline-offset: 2px;
}
.chat-workspace svg {
  width: 18px;
  height: 18px;
  flex: none;
}
.chat-library {
  display: flex;
  flex-direction: column;
  min-height: 0;
  border-right: 1px solid var(--rv-border);
  background: color-mix(in srgb, var(--rv-bg) 55%, var(--rv-surface));
}
.chat-library-heading,
.chat-detail-heading {
  display: flex;
  min-height: 58px;
  align-items: center;
  gap: 9px;
  padding: 0 12px;
  border-bottom: 1px solid var(--rv-border);
}
.chat-library-heading {
  justify-content: space-between;
}
.chat-library-heading h2,
.chat-detail-heading h2 {
  margin: 0;
  font-size: 16px;
  font-weight: 650;
}
.chat-heading-text {
  display: grid;
  gap: 2px;
  min-width: 0;
}
.chat-heading-text small {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--rv-text-secondary);
  font-size: 11px;
}
.chat-model-select {
  margin-inline-start: auto;
  max-width: 48%;
  padding: 4px 8px;
  border: 1px solid var(--rv-border-strong);
  border-radius: 6px;
  color: var(--rv-text);
  background: var(--rv-surface);
  font: inherit;
  font-size: 12px;
}
.chat-mock-controls {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.chat-mock-controls .chat-model-select {
  max-width: none;
  margin-inline-start: 0;
}
.chat-new,
.chat-thread,
.chat-send,
.chat-stop {
  display: flex;
  align-items: center;
  gap: 7px;
  border-radius: 8px;
}
.chat-new {
  background: var(--rv-surface);
  border: 1px solid var(--rv-border-strong);
  color: var(--rv-text);
  padding: 7px 9px;
  font-size: 12px !important;
}
.chat-new svg {
  width: 15px;
  height: 15px;
}
.chat-threads {
  flex: 1;
  overflow: auto;
  padding: 12px 8px;
}
.chat-thread {
  width: 100%;
  padding: 10px;
  border: 0;
  background: transparent;
  color: var(--rv-text-secondary);
  text-align: left;
}
.chat-thread:hover {
  background: var(--rv-bg);
}
.chat-thread[aria-current="true"] {
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
}
.chat-thread span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 13px;
}
.chat-live {
  width: 6px;
  height: 6px;
  margin-left: auto;
  border-radius: 50%;
  background: var(--rv-primary);
  flex: none;
}
.chat-retention {
  margin: 0;
  padding: 14px 16px;
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.personal-row {
  padding: 10px 14px;
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  font-size: 13px;
}
.personal-row select {
  max-width: min(360px, 60vw);
  border: 1px solid var(--rv-border);
  color: inherit;
  background: var(--rv-surface);
  padding: 7px;
  border-radius: 7px;
}
.personal-row a {
  margin-left: auto;
  color: var(--el-color-primary);
}
.chat-detail {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}
.play-identities {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  justify-content: center;
}
.chat-price {
  font-size: 12px;
  line-height: 1.6;
  color: var(--rv-text-secondary);
  padding: 6px 14px;
  max-height: 35%;
  overflow: auto;
  flex: none;
}
.chat-price summary {
  cursor: pointer;
}
.chat-price[open] {
  background: var(--rv-bg);
}
.chat-price[open] summary {
  margin-bottom: 8px;
  color: var(--rv-primary);
}
.chat-transcript {
  flex: 1 1 0;
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
  padding: 14px;
}
.chat-empty {
  height: 100%;
  display: grid;
  place-content: center;
  color: var(--rv-text-secondary);
}
.chat-empty h2 {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
}
.chat-turn {
  margin: 0 auto 24px;
  max-width: 820px;
  padding: 10px 0 22px;
  border-bottom: 1px solid var(--rv-border);
}
.chat-turn-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 9px;
  width: 100%;
  padding: 9px 11px;
  border: 0;
  border-radius: 8px 8px 0 0;
  text-align: left;
  color: var(--rv-text);
  background: var(--rv-bg);
}
.chat-turn-number {
  color: var(--rv-primary);
  font-weight: 650;
}
.chat-turn-duration {
  margin-inline-start: auto;
  color: var(--rv-text-secondary);
  font-size: 11px;
}
.chat-turn-content {
  display: grid;
  gap: 22px;
  padding: 20px 12px 0;
}
.chat-payload {
  display: grid;
  grid-template-columns: 56px minmax(0, 1fr);
  align-items: baseline;
  gap: 0 5px;
}
.chat-payload > span {
  display: flex;
  align-items: center;
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.chat-payload > .chat-execution {
  grid-column: 2;
}
.chat-text {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: 15px;
  line-height: 1.75;
}
.chat-text:empty {
  display: none;
}
.chat-execution {
  color: var(--rv-text-secondary);
  font-size: 12px;
  overflow-wrap: anywhere;
}
.chat-status {
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--rv-surface);
  color: var(--rv-text-secondary);
  font-size: 11px;
  white-space: nowrap;
}
.chat-status.streaming {
  color: var(--rv-primary);
}
.chat-status.complete {
  background: var(--rv-success-soft);
  color: color-mix(in srgb, var(--rv-success) 54%, var(--rv-text));
}
.chat-status.incomplete {
  background: var(--rv-warning-soft);
  color: color-mix(in srgb, var(--rv-warning) 50%, var(--rv-text));
}
.chat-composer {
  margin: 6px 14px 14px;
  padding: 11px 13px;
  border: 1px solid var(--rv-border-strong);
  border-radius: 13px;
  background: var(--rv-surface-raised);
}
.chat-composer:focus-within {
  border-color: var(--rv-primary);
}
.chat-composer textarea {
  display: block;
  resize: vertical;
  min-height: 48px;
  max-height: 120px;
  width: 100%;
  box-sizing: border-box;
  border: none;
  outline: none !important;
  background: transparent;
  color: var(--rv-text);
  font: inherit;
}
.chat-controls {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 4px;
}
.chat-controls small {
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.chat-send,
.chat-stop {
  padding: 8px 13px;
  border: 0;
  white-space: nowrap;
}
.chat-send {
  background: var(--rv-primary);
  color: white;
}
.chat-send:disabled,
.chat-stop:disabled {
  opacity: 0.5;
  cursor: default;
}
.chat-stop {
  background: var(--rv-bg);
  color: var(--rv-text);
  border: 1px solid var(--rv-border-strong);
}

:global(.chat-mock-root) {
  height: 100dvh;
}
:global(.llm-chat .chat-workspace) {
  border: 0;
  border-radius: 0;
}
.chat-workspace.collapsed {
  grid-template-columns: minmax(0, 1fr);
}
.collapsed aside.chat-library {
  display: none;
}
.chat-workspace .history-toggle {
  padding: 6px;
}
.chat-library :deep(.el-drawer__body) {
  padding: 0;
  display: flex;
  flex-direction: column;
}
.chat-transcript,
.chat-composer {
  width: min(calc(100% - 32px), 940px);
  margin-inline: auto;
}
.chat-empty {
  text-align: center;
  color: var(--rv-text-secondary);
}
.chat-empty svg {
  margin: 0 auto 14px;
  width: 42px;
  height: 42px;
  color: var(--rv-primary);
}
.chat-empty h2 {
  font-size: 18px;
  color: var(--rv-text);
}
.chat-empty p {
  font-size: 13px;
}
@media (max-width: 760px) {
  .chat-workspace {
    grid-template-columns: minmax(0, 1fr);
  }
  aside.chat-library {
    display: none;
  }
  .chat-detail-heading {
    min-height: 48px;
  }
  .chat-transcript {
    width: 100%;
    padding: 12px;
  }
  .chat-composer {
    width: calc(100% - 24px);
  }
  .chat-heading-text small {
    display: none;
  }
  .chat-model-select {
    min-width: 0;
    max-width: 62%;
  }
  .personal-row {
    padding: 10px 14px;
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
    font-size: 13px;
  }
  .personal-row select {
    max-width: min(240px, 60vw);
    border: 1px solid var(--rv-border);
    color: inherit;
    background: var(--rv-surface);
    padding: 7px;
    border-radius: 7px;
  }
  .personal-row a {
    margin-left: auto;
    color: var(--el-color-primary);
  }
  .chat-detail {
    min-height: 0;
  }
  :global(.chat-mock-root) {
    padding: 10px;
  }
}
.thread-line,
.chat-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  min-width: 0;
}
.thread-line .chat-thread {
  min-width: 0;
  flex: 1;
}
.delete-thread {
  border: 0;
  background: none;
  color: var(--rv-text-secondary);
  padding: 6px;
  cursor: pointer;
  border-radius: 6px;
}
.delete-thread:hover {
  background: var(--rv-border);
}
.delete-thread svg {
  width: 14px;
}
.chat-meta {
  font-size: 12px;
  color: var(--rv-text-secondary);
  align-items: flex-start;
  flex-wrap: wrap;
}
.chat-meta summary {
  cursor: pointer;
}
.chat-text pre {
  white-space: pre-wrap;
  background: var(--rv-bg);
  padding: 14px;
  line-height: 1.65;
  border-radius: 8px;
  overflow-wrap: anywhere;
}
.chat-turn-content {
  overflow-wrap: anywhere;
}
.model-picker {
  width: min(320px, 55%);
}
.chat-empty p {
  overflow-wrap: anywhere;
}
.chat-meta details {
  min-width: 0;
  max-width: 100%;
}
.chat-meta .diagnostics {
  margin-top: 10px;
  padding: 12px;
  background: var(--rv-bg);
  border-radius: 8px;
}
</style>
