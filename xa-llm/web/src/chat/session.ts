import type { ModelMessage } from "ai";
import type { GuideIntent } from "../consumption/access";
import type { Rows } from "./data-tools";
import { tabHistory } from "./history";
import { computed, reactive, ref, watch, shallowRef, type InjectionKey } from "vue";
import { HttpOriginError, TaskApiError } from "@/task-caller";
import {
  utf8Bytes,
  type ChatCatalog,
  type ChatSource,
  type Diagnostics,
  type LocalTool,
  type TextProtocol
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
  agent?: boolean;
  prompt: string;
  reply: string;
  status: keyof typeof turnStatusText;
  trace: Diagnostics;
  steps: Diagnostics[];
  tools: LocalTool[];
  reason?: string;
  elapsedMs?: number;
  firstDataMs?: number;
}
export type Destination = {
  model: string;
  keyId?: string;
  channel?: string;
  protocol?: TextProtocol;
  video?: boolean;
  videoTask?: string;
  agent?: boolean;
  returnGuide?: GuideIntent;
  group?: string;
  authorization?: string;
};
export interface Conversation extends Destination {
  data?: Rows;
  id: number;
  sessionId: string;
  keyRevoked?: boolean;
  draft: string;
  turns: Turn[];
}
const INPUT_LIMIT = 64 * 1024;
const CONTEXT_LIMIT = 256 * 1024;

export function contextFor<T extends Pick<Turn, "status" | "prompt" | "reply">>(
  turns: T[],
  prompt: string,
  histories?: WeakMap<T, ModelMessage[]>
): ModelMessage[] {
  let size = utf8Bytes(prompt);
  if (!prompt.trim() || size > INPUT_LIMIT)
    throw new Error(`输入须为 ${INPUT_LIMIT / 1024} KiB 以内的文本`);
  const messages: ModelMessage[] = [{ role: "user", content: prompt }];
  let pairs = 0;
  for (let i = turns.length - 1; i >= 0 && pairs < 8; i--) {
    const prior = turns[i]!;
    if (prior.status !== "complete" || !prior.reply.trim()) continue;
    const native = histories?.get(prior);
    size += native
      ? utf8Bytes(JSON.stringify(native))
      : utf8Bytes(prior.prompt) + utf8Bytes(prior.reply);
    if (size > CONTEXT_LIMIT) break;
    pairs++;
    if (native) messages.unshift(...native);
    else
      messages.unshift(
        { role: "user", content: prior.prompt },
        { role: "assistant", content: prior.reply }
      );
  }
  return messages;
}

export function createChatSession(source?: ChatSource, owner?: string) {
  const storage = owner ? tabHistory(owner) : undefined;
  const saved = storage?.initial;
  const memoryOnly = ref(!!storage?.unavailable);
  const video = reactive(
    saved?.video ?? {
      group: undefined as string | undefined,
      prompt: "",
      model: "",
      keyId: "",
      resolution: "480p",
      ratio: "16:9",
      duration: 4,
      task: "",
      pending: ""
    }
  );
  const videoMode = ref(false);
  const vault = shallowRef(new Map<string, string>());
  function provideSecret(id: string, secret?: string, rejected?: Turn) {
    // Invalidate further steps before replacing a credential from the Key page.
    if (vault.value.has(id) && secret?.trim() !== vault.value.get(id)) {
      for (const conversation of conversations.value) {
        const last = conversation.turns.at(-1);
        if (conversation.keyId === id && last && last !== rejected) stop(last);
      }
    }
    const keys = new Map(vault.value);
    if (secret) keys.set(id, secret.trim());
    else keys.delete(id);
    vault.value = keys;
  }
  const known = new Map<string, number | undefined>();
  function checkSecrets(
    keys: {
      keyId: string;
      enabled?: boolean;
      expired?: boolean;
      secretRevision?: number;
    }[]
  ) {
    for (const id of vault.value.keys()) {
      const k = keys.find((item) => item.keyId === id);
      if (
        !k ||
        k.enabled === false ||
        k.expired ||
        (known.has(id) && known.get(id) !== k.secretRevision)
      )
        provideSecret(id);
    }
    known.clear();
    for (const k of keys) known.set(k.keyId, k.secretRevision);
  }
  const hasSecret = (id?: string) =>
    !source?.personalBearer || (!!id && vault.value.has(id));
  // Raw protocol histories stay private and are collected with the corresponding turn.
  const histories = new WeakMap<Turn, ModelMessage[]>();
  const availability = ref<"loading" | "enabled" | "disabled" | "unavailable">(
    source ? "loading" : "disabled"
  );
  const conversations = ref<Conversation[]>(saved?.conversations ?? []);
  const catalog = ref<ChatCatalog | null>(null);
  const catalogError = ref("");
  const selected = ref(saved?.selected ?? 0);
  const current = computed(
    () => conversations.value.find((c) => c.id === selected.value)!
  );
  const creditEpoch = ref(0);
  const requests = new Map<string, AbortController>();
  let nextId = Math.max(0, ...conversations.value.map((c) => c.id));
  const reads = new Map<string, AbortController>();
  let probe: AbortController | undefined;
  let disposed = false;

  function initialModel(c: ChatCatalog) {
    return c.playgroundModels.includes(c.defaultModel)
      ? c.defaultModel
      : (c.playgroundModels[0] ?? "");
  }
  function create(inherit = true) {
    const previous = inherit ? current.value : undefined;
    const conversation = {
      id: ++nextId,
      sessionId: crypto.randomUUID(),
      model: previous?.model ?? (catalog.value ? initialModel(catalog.value) : ""),
      ...(!previous?.keyRevoked && previous
        ? {
            keyId: previous.keyId,
            channel: previous.channel,
            protocol: previous.protocol,
            group: previous.group,
            agent: previous.agent,
            authorization: previous.authorization
          }
        : {}),
      draft: "",
      turns: []
    };
    conversations.value.unshift(conversation);
    selected.value = conversation.id;
    // Do not abandon an in-flight task to make room for another conversation.
    const list = conversations.value;
    for (let i = list.length - 1; i > 0 && list.length > 20; i--) {
      const old = list[i]!;
      if (old.turns.at(-1)?.status === "streaming") continue;
      for (const t of old.turns) reads.get(t.id)?.abort();
      list.splice(i, 1);
    }
  }
  if (!saved) create(false);
  let timer: ReturnType<typeof setTimeout> | undefined;
  function persist() {
    clearTimeout(timer);
    timer = undefined;
    if (!disposed && storage && conversations.value.length)
      memoryOnly.value = !storage.save(conversations.value, selected.value, video);
  }
  function changed() {
    if (storage && !timer && !disposed) timer = setTimeout(persist, 350);
  }
  // Only track draft/edit state. Streaming schedules a bounded save explicitly.
  const unwatch = storage
    ? watch(
        [
          selected,
          () => current.value?.draft,
          () => current.value?.model,
          () => current.value?.keyId,
          () => current.value?.protocol,
          () => current.value?.agent,
          video
        ],
        changed
      )
    : undefined;
  if (storage) window.addEventListener("pagehide", persist);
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
      c.channel !== to.channel ||
      (!!to.protocol && c.protocol !== to.protocol) ||
      (to.agent != null && !!c.agent !== to.agent) ||
      (!!to.group && c.group !== to.group) ||
      (!!to.authorization && c.authorization !== to.authorization)
    );
  }
  function switchTo(to: Destination, copyDraft = false) {
    const old = current.value;
    if (!switching(to)) {
      if (to.returnGuide) old.returnGuide = to.returnGuide;
      return;
    }
    if (old.turns.length || old.draft || old.keyRevoked || old.data) create(false);
    const c = current.value;
    c.model = to.model;
    c.keyId = to.keyId;
    c.channel = to.channel;
    c.group = to.group;
    c.protocol = to.protocol;
    c.agent = to.agent ?? old.agent;
    c.returnGuide = to.returnGuide;
    c.authorization = to.authorization;
    changed();
    c.keyRevoked = false;
    if (copyDraft) c.draft = old.draft;
  }
  function setData(rows: Rows) {
    const old = current.value;
    if (old.turns.at(-1)?.status === "streaming") return;
    if (old.turns.length || old.draft) create();
    current.value.data = rows;
  }
  function clearData() {
    const c = current.value;
    if (c.turns.at(-1)?.status === "streaming") return;
    delete c.data;
    for (const turn of c.turns) {
      histories.delete(turn);
      // Detach stopped SDK callbacks as well as removing arguments and results.
      turn.tools = turn.tools.map(({ id, name, ms }) => ({ id, name, ms }));
    }
    changed();
  }
  async function reconcile(turn: Turn, c: Conversation) {
    if (!source?.reconcile || !c.keyId || !c.channel || disposed) return;
    reads.get(turn.id)?.abort();
    const read = new AbortController();
    reads.set(turn.id, read);
    const signal = AbortSignal.any([read.signal, AbortSignal.timeout(6000)]);
    await Promise.all(
      turn.steps
        .filter((s) => s.messageId && (s.verified === undefined || !s.settlement))
        .map((step) =>
          source.reconcile!(
            step,
            c.keyId!,
            c.model,
            c.channel!,
            c.protocol ?? "anthropic_messages",
            signal
          ).catch(() => {
            if (!read.signal.aborted) step.lookup = "unavailable";
          })
        )
    );
    if (reads.get(turn.id) === read) {
      reads.delete(turn.id);
      if (turn.status === "complete" && turn.steps.some((s) => s.verified === false)) {
        turn.status = "incomplete";
        turn.reason = "平台回执未确认完整交付";
        histories.delete(turn);
      }
      changed();
    }
  }

  async function send() {
    const c = current.value;
    if (
      !source ||
      disposed ||
      availability.value !== "enabled" ||
      !catalog.value?.playgroundModels.includes(c.model) ||
      (catalog.value.consumptionEnabled && !c.keyId) ||
      !hasSecret(c.keyId) ||
      (c.agent && !c.data) ||
      c.keyRevoked ||
      !c.draft.trim() ||
      utf8Bytes(c.draft) > INPUT_LIMIT ||
      c.turns.at(-1)?.status === "streaming"
    )
      return;
    const messages = contextFor(c.turns, c.draft, histories);
    const step: Diagnostics = {};
    const turn = reactive<Turn>({
      id: crypto.randomUUID(),
      model: c.model,
      agent: !!c.agent,
      prompt: c.draft,
      reply: "",
      status: "streaming",
      trace: step,
      steps: [step],
      tools: []
    });
    c.turns.push(turn);
    c.draft = "";
    const controller = new AbortController();
    requests.set(turn.id, controller);
    changed();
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
          turn.firstDataMs ??= elapsed();
          turn.reply += text;
          changed();
        },
        c.sessionId,
        c.keyId,
        c.channel,
        {
          protocol: c.protocol ?? "anthropic_messages",
          authorization: c.authorization,
          maxOutputTokens:
            catalog.value.modelProfiles?.[c.model]?.specifications?.maxOutputTokens ??
            undefined,
          tools: turn.tools,
          steps: turn.steps,
          data: c.agent ? c.data : undefined,
          secret: c.keyId ? vault.value.get(c.keyId) : undefined,
          forget: () => {
            // Let the rejected step report its own error. Stop siblings sharing this credential.
            if (c.keyId && !controller.signal.aborted)
              provideSecret(c.keyId, undefined, turn);
          },
          history: (out) => {
            if (!controller.signal.aborted)
              histories.set(turn, [{ role: "user", content: turn.prompt }, ...out]);
          }
        }
      );
      if (!controller.signal.aborted) {
        turn.status = "complete";
        // Keep protocol messages only while the whole turn can enter a subsequent prompt.
        let kept = 0;
        for (let i = c.turns.length - 1; i >= 0; i--) {
          const prior = c.turns[i];
          if (prior.status === "complete" && ++kept > 8) {
            histories.delete(prior);
            break;
          }
        }
      }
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
      turn.elapsedMs = elapsed();
      if (!disposed && conversations.value.includes(c)) {
        persist();
        void reconcile(turn, c);
      }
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
    for (const read of reads.values()) read.abort();
    reads.clear();
    conversations.value = [];
    Object.assign(video, { prompt: "", model: "", keyId: "", task: "", pending: "" });
    create(false);
    persist();
  }
  function remove(id: number) {
    const index = conversations.value.findIndex((c) => c.id === id);
    if (index === -1) return;
    const c = conversations.value[index]!;
    for (const turn of c.turns) {
      stop(turn);
      reads.get(turn.id)?.abort();
    }
    changed();
    conversations.value.splice(index, 1);
    if (!conversations.value.length) create();
    else if (selected.value === id) selected.value = conversations.value[0]!.id;
  }
  function dispose() {
    if (storage) {
      window.removeEventListener("pagehide", persist);
      persist();
    }
    unwatch?.();
    clearTimeout(timer);
    vault.value.clear();
    for (const read of reads.values()) read.abort();
    reads.clear();
    disposed = true;
    probe?.abort();
    for (const controller of requests.values()) controller.abort();
    requests.clear();
    conversations.value = [];
    catalog.value = null;
  }
  return {
    conversations,
    personalBearer: !!source?.personalBearer,
    videoMode,
    checkSecrets,
    hasSecret,
    provideSecret,
    video,
    setData,
    clearData,
    memoryOnly,
    reconcile,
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
