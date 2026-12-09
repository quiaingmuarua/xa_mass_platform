<script setup lang="ts">
import { computed, inject, nextTick, onMounted, ref, watch } from "vue";
import {
  ChatDotRound,
  ChatLineRound,
  EditPen,
  Promotion,
  VideoPause
} from "@element-plus/icons-vue";
import { chatSessionKey, INPUT_LIMIT } from "./session";
import { utf8Bytes } from "./source";

const chat = inject(chatSessionKey)!;
const { current, conversations, selected, availability } = chat;
const textarea = ref<HTMLTextAreaElement>();
const transcript = ref<HTMLElement>();
const latest = computed(() => current.value.turns.at(-1));
const busy = computed(() => latest.value?.status === "streaming");
const oversized = computed(() => utf8Bytes(current.value.draft) > INPUT_LIMIT);
const title = (prompt?: string) =>
  prompt?.trim().split("\n")[0]?.slice(0, 42) || "新会话";
const statuses = {
  streaming: "生成中",
  stopped: "已停止",
  incomplete: "回复不完整",
  complete: "已完成"
};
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
</script>

<template>
  <section v-if="availability !== 'enabled'" class="chat-notice" aria-live="polite">
    <p v-if="availability === 'loading'">正在连接 Chat…</p>
    <p v-else-if="availability === 'disabled'">当前环境未启用 Chat。</p>
    <template v-else
      ><p>无法连接 Chat。</p>
      <el-button @click="chat.load(true)">重新连接</el-button></template
    >
  </section>
  <section v-else class="chat-workspace" aria-label="Chat">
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
        <ChatLineRound />
        <h1>{{ title(current.turns[0]?.prompt) }}</h1>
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
          <div class="chat-empty-icon"><ChatDotRound /></div>
          <h2>开始对话</h2>
        </div>
        <div v-for="turn in current.turns" :key="turn.id" class="chat-turn">
          <div class="chat-user" data-testid="chat-user-message">{{ turn.prompt }}</div>
          <div class="chat-response">
            <div class="chat-avatar" aria-hidden="true"><ChatDotRound /></div>
            <div class="chat-response-body">
              <div class="chat-author">
                <strong>助手</strong>
                <span
                  :class="['chat-status', turn.status]"
                  data-testid="chat-turn-status"
                  role="status"
                  >{{ statuses[turn.status] }}</span
                >
              </div>
              <div class="chat-answer" data-testid="chat-assistant-message">
                {{ turn.reply }}
              </div>
            </div>
          </div>
        </div>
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
          <small v-else>Enter 发送 · Shift + Enter 换行</small>
          <button
            v-if="busy && latest"
            type="button"
            class="chat-stop"
            @click="chat.stop(latest)"
          >
            <VideoPause />停止生成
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
.chat-workspace {
  display: grid;
  grid-template-columns: minmax(166px, 225px) minmax(0, 1fr);
  height: calc(100dvh - var(--rv-topbar-height) - 48px);
  min-height: 430px;
  overflow: hidden;
}
.chat-workspace button {
  font: inherit;
  cursor: pointer;
}
.chat-workspace button:focus-visible,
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
  min-height: 64px;
  align-items: center;
  gap: 9px;
  padding: 0 16px;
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
.chat-detail-heading h1 {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.chat-detail-heading svg {
  color: var(--rv-text-secondary);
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
  padding: 22px clamp(14px, 4vw, 62px);
}
.chat-empty {
  height: 100%;
  display: grid;
  place-content: center;
  justify-items: center;
  gap: 14px;
}
.chat-empty-icon,
.chat-avatar {
  display: grid;
  place-items: center;
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
}
.chat-empty-icon {
  width: 54px;
  height: 54px;
  border-radius: 16px;
}
.chat-empty-icon svg {
  width: 26px;
  height: 26px;
}
.chat-empty h2 {
  margin: 0;
  font-size: 21px;
  font-weight: 600;
}
.chat-turn {
  display: flex;
  flex-direction: column;
  gap: 16px;
  margin-bottom: 24px;
}
.chat-user,
.chat-answer {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: 15px;
  line-height: 1.65;
}
.chat-user {
  align-self: flex-end;
  max-width: 85%;
  background: var(--rv-primary-soft);
  padding: 9px 14px;
  border-radius: 14px 14px 4px 14px;
}
.chat-response {
  display: flex;
  gap: 10px;
}
.chat-avatar {
  width: 30px;
  height: 30px;
  flex: none;
  border-radius: 9px;
}
.chat-response-body {
  min-width: 0;
}
.chat-author {
  display: flex;
  gap: 10px;
  align-items: center;
  min-height: 28px;
  font-size: 13px;
}
.chat-status {
  color: var(--rv-text-secondary);
  font-size: 12px;
}
.chat-status.streaming {
  color: var(--rv-primary);
}
.chat-status.incomplete {
  color: var(--el-color-warning-dark-2);
}
.chat-composer {
  margin: 6px clamp(12px, 3vw, 42px) 18px;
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
.chat-send:disabled {
  opacity: 0.5;
  cursor: default;
}
.chat-stop {
  background: var(--rv-bg);
  color: var(--rv-text);
  border: 1px solid var(--rv-border-strong);
}
@media (max-width: 760px) {
  .chat-workspace {
    display: flex;
    flex-direction: column;
    min-height: 480px;
    height: calc(100dvh - var(--rv-topbar-height) - 24px);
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
    flex: 1;
  }
  .chat-detail-heading {
    min-height: 44px;
  }
}
</style>
