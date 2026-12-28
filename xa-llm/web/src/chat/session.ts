import { computed, reactive, ref, type InjectionKey } from "vue";
import { HttpOriginError, TaskApiError } from "@/task-caller";
import {
  utf8Bytes,
  type ChatCatalog,
  type ChatSource,
  type Diagnostics,
  type Message
} from "./source";

export const turnStatusText = {
  streaming: "生成中",
  complete: "已完成",
  stopped: "已停止接收",
  incomplete: "回复未完整确认"
};
export interface Turn {
  id: string;
  model: string;
  prompt: string;
  reply: string;
  status: keyof typeof turnStatusText;
  trace: Diagnostics;
  reason?: string;
}
export type Destination = { model: string; keyId?: string; channel?: string };
interface Conversation extends Destination {
  id: number;
  sessionId: string;
  keyRevoked?: boolean;
  draft: string;
  turns: Turn[];
}
const INPUT_LIMIT = 64 * 1024;
const CONTEXT_LIMIT = 256 * 1024;

export function contextFor(
  turns: Pick<Turn, "status" | "prompt" | "reply">[],
  prompt: string
): Message[] {
  let size = utf8Bytes(prompt);
  if (!prompt.trim() || size > INPUT_LIMIT)
    throw new Error(`输入须为 ${INPUT_LIMIT / 1024} KiB 以内的文本`);
  const messages: Message[] = [{ role: "user", content: prompt }];
  for (let i = turns.length - 1; i >= 0 && messages.length < 17; i--) {
    const prior = turns[i]!;
    if (prior.status !== "complete" || !prior.reply.trim()) continue;
    size += utf8Bytes(prior.prompt) + utf8Bytes(prior.reply);
    if (size > CONTEXT_LIMIT) break;
    messages.unshift(
      { role: "user", content: prior.prompt },
      { role: "assistant", content: prior.reply }
    );
  }
  return messages;
}

export function createChatSession(source?: ChatSource) {
  const availability = ref<"loading" | "enabled" | "disabled" | "unavailable">(
    source ? "loading" : "disabled"
  );
  const conversations = ref<Conversation[]>([]);
  const catalog = ref<ChatCatalog | null>(null);
  const catalogError = ref("");
  const selected = ref(0);
  const current = computed(
    () => conversations.value.find((c) => c.id === selected.value)!
  );
  const creditEpoch = ref(0);
  const requests = new Map<string, AbortController>();
  let nextId = 0;
  let probe: AbortController | undefined;
  let disposed = false;

  function initialModel(c: ChatCatalog) {
    return c.playgroundModels.includes(c.defaultModel)
      ? c.defaultModel
      : (c.playgroundModels[0] ?? "");
  }
  function create() {
    const conversation = {
      id: ++nextId,
      sessionId: crypto.randomUUID(),
      model: catalog.value ? initialModel(catalog.value) : "",
      draft: "",
      turns: []
    };
    conversations.value.unshift(conversation);
    selected.value = conversation.id;
  }
  create();
  async function load(retry = false, preserveView = false) {
    if (!source || disposed || probe || (!retry && availability.value !== "loading"))
      return;
    probe = new AbortController();
    const timeout = setTimeout(() => probe?.abort(), 5000);
    if (!preserveView) availability.value = "loading";
    try {
      const config = await source.catalog(probe.signal);
      if (!disposed) {
        catalog.value = config;
        if (config) {
          for (const conversation of conversations.value) {
            if (
              !conversation.model &&
              !conversation.turns.length &&
              !conversation.draft
            )
              conversation.model = initialModel(config);
          }
        }
        availability.value = config ? "enabled" : "disabled";
      }
    } catch (error) {
      if (!disposed) {
        catalogError.value =
          error instanceof HttpOriginError || error instanceof TaskApiError
            ? error.message
            : "暂时无法读取模型目录。";
        availability.value = "unavailable";
      }
    } finally {
      clearTimeout(timeout);
      probe = undefined;
    }
  }

  function switching(to: Destination) {
    const c = current.value;
    return (
      !!c.keyRevoked ||
      c.model !== to.model ||
      c.keyId !== to.keyId ||
      c.channel !== to.channel
    );
  }
  function switchTo(to: Destination, copyDraft = false) {
    const old = current.value;
    if (!switching(to)) return;
    if (old.turns.length || old.draft || old.keyRevoked) create();
    const c = current.value;
    c.model = to.model;
    c.keyId = to.keyId;
    c.channel = to.channel;
    c.keyRevoked = false;
    if (copyDraft) c.draft = old.draft;
  }
  async function send() {
    const c = current.value;
    if (
      !source ||
      disposed ||
      availability.value !== "enabled" ||
      !catalog.value?.playgroundModels.includes(c.model) ||
      (catalog.value.consumptionEnabled && !c.keyId) ||
      c.keyRevoked ||
      !c.draft.trim() ||
      utf8Bytes(c.draft) > INPUT_LIMIT ||
      c.turns.at(-1)?.status === "streaming"
    )
      return;
    const messages = contextFor(c.turns, c.draft);
    const turn = reactive<Turn>({
      id: crypto.randomUUID(),
      model: c.model,
      prompt: c.draft,
      reply: "",
      status: "streaming",
      trace: {}
    });
    c.turns.push(turn);
    c.draft = "";
    const controller = new AbortController();
    requests.set(turn.id, controller);
    const started = performance.now();
    const elapsed = () => Math.round(performance.now() - started);
    try {
      await source.stream(
        turn.model,
        messages,
        controller.signal,
        turn.trace,
        (text) => {
          if (controller.signal.aborted) return;
          turn.trace.firstDataMs ??= elapsed();
          turn.reply += text;
        },
        c.sessionId,
        c.keyId,
        c.channel
      );
      if (!controller.signal.aborted) turn.status = "complete";
    } catch (error) {
      if (!controller.signal.aborted) {
        turn.status = "incomplete";
        turn.reason =
          error instanceof SyntaxError
            ? "响应格式错误"
            : error instanceof Error
              ? error.message
              : "连接中断";
      }
    } finally {
      turn.trace.elapsedMs = elapsed();
      requests.delete(turn.id);
      creditEpoch.value++;
    }
  }
  function stop(turn: Turn) {
    const active = requests.get(turn.id);
    if (!active || turn.status !== "streaming") return;
    turn.status = "stopped";
    active.abort();
  }
  function reset() {
    for (const controller of requests.values()) controller.abort();
    requests.clear();
    conversations.value = [];
    create();
  }
  function remove(id: number) {
    const index = conversations.value.findIndex((c) => c.id === id);
    if (index === -1) return;
    const c = conversations.value[index]!;
    for (const turn of c.turns) stop(turn);
    conversations.value.splice(index, 1);
    if (!conversations.value.length) create();
    else if (selected.value === id) selected.value = conversations.value[0]!.id;
  }
  function dispose() {
    disposed = true;
    probe?.abort();
    for (const controller of requests.values()) controller.abort();
    requests.clear();
    conversations.value = [];
    catalog.value = null;
  }
  return {
    conversations,
    creditEpoch,
    catalog,
    catalogError,
    selected,
    current,
    availability,
    create,
    send,
    switching,
    switchTo,
    remove,
    reset,
    stop,
    load,
    dispose
  };
}
export const chatSessionKey: InjectionKey<ReturnType<typeof createChatSession>> =
  Symbol("login-chat");
export { INPUT_LIMIT };
