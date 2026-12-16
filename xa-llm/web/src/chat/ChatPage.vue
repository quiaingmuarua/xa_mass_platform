<script setup lang="ts">
import { computed, inject, nextTick, onMounted, ref, watch } from "vue";
import { ChatLineRound, EditPen, Promotion, VideoPause } from "@element-plus/icons-vue";
import type { ChatMockControls } from "./mock";
import { chatSessionKey, INPUT_LIMIT, turnStatusText } from "./session";
import { utf8Bytes } from "./source";

defineProps<{ mock?: ChatMockControls }>();

const chat = inject(chatSessionKey)!;
const { current, conversations, selected, availability, catalog } = chat;
const textarea = ref<HTMLTextAreaElement>();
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
  chat.create();
  void nextTick(() => textarea.value?.focus());
}
function submit() {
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
    <p v-else-if="availability === 'disabled'">
      当前环境未启用 XA LLM 或缺少访问权限。
    </p>
    <template v-else
      ><p>无法读取模型目录。</p>
      <button type="button" class="chat-new" @click="chat.load(true)">
        重新连接
      </button></template
    >
  </section>
  <section v-else class="chat-workspace" aria-label="Messages Playground">
    <aside class="chat-library" aria-label="会话列表">
      <header class="chat-library-heading">
        <h2>会话</h2>
        <button type="button" class="chat-new" @click="newConversation">
          <EditPen />新建会话
        </button>
      </header>
      <div class="chat-threads">
        <button
          v-for="item in conversations"
          :key="item.id"
          type="button"
          class="chat-thread"
          data-testid="chat-conversation"
          :aria-current="item.id === selected ? 'true' : undefined"
          @click="selected = item.id"
        >
          <ChatLineRound /><span>{{ title(item.turns[0]?.prompt) }}</span>
          <i
            v-if="item.turns.at(-1)?.status === 'streaming'"
            class="chat-live"
            aria-label="生成中"
          />
        </button>
      </div>
      <p class="chat-retention">会话仅保留在本标签页，刷新后清空。</p>
    </aside>
    <div class="chat-detail">
      <header class="chat-detail-heading">
        <div class="chat-heading-text">
          <h1>Messages Playground</h1>
          <small v-if="mock">Mock 数据</small>
          <small v-else-if="current.turns.length">{{
            title(current.turns[0]?.prompt)
          }}</small>
        </div>
        <select v-model="current.model" class="chat-model-select" aria-label="模型">
          <option
            v-for="model in catalog?.playgroundModels"
            :key="model"
            :value="model"
          >
            {{ model }}
          </option>
        </select>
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
          <h2>发送一轮请求</h2>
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
              <span>输出</span>
              <div class="chat-text" data-testid="chat-assistant-message">
                {{ turn.reply }}
              </div>
              <span v-if="!turn.reply" class="chat-execution">
                {{ turn.status === "streaming" ? "等待首段" : "未收到输出" }}
              </span>
            </div>
            <div class="chat-execution diagnostics">
              <span v-if="turn.trace.firstDataMs !== undefined"
                >首段 {{ turn.trace.firstDataMs }} ms</span
              >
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
              <span v-if="turn.trace.provider">Provider {{ turn.trace.provider }}</span>
              <span v-if="turn.trace.selection" data-testid="chat-selection">
                {{ selectionLabels[turn.trace.selection ?? ""] ?? "未知" }}</span
              >
              <code v-if="turn.trace.workerId" data-testid="chat-worker"
                >Worker {{ turn.trace.workerId }}</code
              >
              <code v-if="turn.trace.messageId">请求 {{ turn.trace.messageId }}</code>
              <code v-if="turn.trace.requestId">上游 {{ turn.trace.requestId }}</code>
            </div>
            <code v-if="turn.reason" class="chat-execution">{{ turn.reason }}</code>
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
            >消息超过 4 KiB，请缩短后再发送。</small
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
            :disabled="!current.draft.trim() || oversized"
          >
            <Promotion />发送
          </button>
        </div>
      </form>
    </div>
  </section>
</template>

<style scoped>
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
  grid-template-columns: minmax(147px, 172px) minmax(0, 1fr);
  height: calc(100dvh - var(--rv-topbar-height) - 48px - var(--llm-tabs-height, 0px));
  min-height: 430px;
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
.chat-detail-heading h1 {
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
.chat-detail {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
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
  margin-bottom: 12px;
  border: 1px solid var(--rv-border);
  border-radius: 9px;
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
  gap: 9px;
  padding: 10px 11px;
}
.chat-payload {
  display: grid;
  grid-template-columns: 34px minmax(0, 1fr);
  align-items: baseline;
  gap: 0 5px;
}
.chat-payload > span {
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.chat-payload > .chat-execution {
  grid-column: 2;
}
.chat-text {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: 14px;
  line-height: 1.55;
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
@media (max-width: 1060px) {
  .chat-workspace {
    grid-template-columns: 150px minmax(0, 1fr);
    height: auto;
  }
  .chat-detail {
    height: min(60dvh, 590px);
    min-height: 340px;
  }
}
@media (max-width: 760px) {
  :global(.chat-mock-root) {
    padding: 12px;
  }
  .chat-workspace {
    display: flex;
    flex-direction: column;
    min-height: 480px;
    height: auto;
  }
  .chat-library {
    border: 0;
    border-bottom: 1px solid var(--rv-border);
  }
  .chat-library-heading {
    min-height: 46px;
    border: 0;
  }
  .chat-threads {
    display: flex;
    flex: none;
    gap: 5px;
    padding: 0 8px 8px;
    overflow-x: auto;
  }
  .chat-thread {
    width: auto;
    max-width: 155px;
    flex-shrink: 0;
  }
  .chat-retention {
    font-size: 11px;
    padding: 0 12px 7px;
  }
  .chat-detail {
    flex: none;
  }
  .chat-detail-heading {
    min-height: 44px;
  }
}
</style>
