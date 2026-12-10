import { computed, reactive, ref, type InjectionKey } from "vue";
import { TaskApiError } from "@/task-caller";
import {
  ChatStreamError,
  utf8Bytes,
  type ChatCatalog,
  type ChatReceipt,
  type ChatSource,
  type ChatTrace,
  type Message
} from "./source";

export const turnStatusText = {
  streaming: "生成中",
  complete: "已完成",
  stopped: "已停止",
  incomplete: "回复不完整"
};
type TurnStatus = keyof typeof turnStatusText;

interface TurnTrace {
  startedAt: number;
  messageCount: number;
  inputBytes: number;
  http?: { atMs: number; status: number; messageId: string | null };
  server: ChatTrace[];
  firstDataMs?: number;
  lastSeq: number;
  receivedBytes: number;
  elapsedMs?: number;
  receipt?: ChatReceipt;
  stop?: {
    atMs: number;
    confirmation: "waiting" | "pending" | "acknowledged" | "unconfirmed";
  };
}
export interface Turn {
  id: string;
  model: string;
  prompt: string;
  reply: string;
  status: TurnStatus;
  trace: TurnTrace;
  reason?: string;
}
interface Conversation {
  id: number;
  model: string;
  draft: string;
  turns: Turn[];
  inspectedTurnId?: string;
}
const INPUT_LIMIT = 4 * 1024;
const CONTEXT_LIMIT = 32 * 1024;
const STOP_OBSERVATION_MS = 6000;
interface ActiveTurn {
  controller: AbortController;
  started: number;
  stopTimer?: ReturnType<typeof setTimeout>;
}
export function contextFor(
  turns: Pick<Turn, "status" | "prompt" | "reply">[],
  prompt: string
): Message[] {
  let size = utf8Bytes(prompt);
  if (!prompt.trim() || size > INPUT_LIMIT)
    throw new Error("输入须为 4 KiB 以内的文本");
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
  const selected = ref(0);
  const current = computed(
    () => conversations.value.find((c) => c.id === selected.value)!
  );
  const inspected = computed(() => {
    const conversation = current.value;
    return conversation?.turns.find((turn) => turn.id === conversation.inspectedTurnId);
  });
  const requests = new Map<Turn, ActiveTurn>();
  let nextId = 0;
  let probe: AbortController | undefined;
  let disposed = false;

  function create() {
    const conversation = {
      id: ++nextId,
      model: catalog.value?.defaultModel ?? "",
      draft: "",
      turns: []
    };
    conversations.value.unshift(conversation);
    selected.value = conversation.id;
  }
  create();
  async function load(retry = false) {
    if (!source || disposed || probe || (!retry && availability.value !== "loading"))
      return;
    probe = new AbortController();
    const timeout = setTimeout(() => probe?.abort(), 5000);
    availability.value = "loading";
    try {
      const config = await source.catalog(probe.signal);
      if (!disposed) {
        catalog.value = config;
        if (config) {
          for (const conversation of conversations.value) {
            if (!config.models.includes(conversation.model))
              conversation.model = config.defaultModel;
          }
        }
        availability.value = config ? "enabled" : "disabled";
      }
    } catch {
      if (!disposed) availability.value = "unavailable";
    } finally {
      clearTimeout(timeout);
      probe = undefined;
    }
  }

  async function send() {
    const c = current.value;
    if (
      !source ||
      disposed ||
      availability.value !== "enabled" ||
      !catalog.value?.models.includes(c.model) ||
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
      trace: {
        startedAt: Date.now(),
        messageCount: messages.length,
        inputBytes: messages.reduce(
          (sum, message) => sum + utf8Bytes(message.content),
          0
        ),
        lastSeq: 0,
        receivedBytes: 0,
        server: []
      }
    });
    c.turns.push(turn);
    c.inspectedTurnId = turn.id;
    c.draft = "";
    const controller = new AbortController();
    const started = performance.now();
    const active: ActiveTurn = { controller, started };
    requests.set(turn, active);
    try {
      const receipt = await source.stream(
        turn.id,
        turn.model,
        messages,
        controller.signal,
        (event) => {
          if (controller.signal.aborted) return;
          const atMs = elapsed(started);
          const trace = turn.trace;
          switch (event.type) {
            case "http":
              trace.http = { atMs, status: event.status, messageId: event.messageId };
              if (event.status === 200 && event.messageId) requestStop(turn);
              break;
            case "trace":
              if (!trace.server.some((frame) => frame.stage === event.frame.stage))
                trace.server.push(event.frame);
              break;
            case "data":
              trace.firstDataMs ??= atMs;
              trace.lastSeq = event.seq;
              trace.receivedBytes += utf8Bytes(event.text);
              turn.reply += event.text;
              break;
          }
        }
      );
      if (!controller.signal.aborted) {
        turn.trace.receipt = receipt;
        turn.trace.elapsedMs = elapsed(started);
        turn.status = "complete";
      }
    } catch (failure) {
      if (!controller.signal.aborted) {
        turn.reason =
          failure instanceof ChatStreamError
            ? failure.reason
            : failure instanceof TaskApiError
              ? `HTTP ${failure.status}`
              : "request_failed";
        turn.trace.elapsedMs = elapsed(started);
        turn.status = turn.reason === "cancelled" ? "stopped" : "incomplete";
        if (
          turn.status === "incomplete" &&
          (!turn.trace.stop || turn.trace.stop.confirmation === "waiting")
        )
          void source.cancel(turn.id).catch(() => {});
      }
    } finally {
      clearTimeout(active.stopTimer);
      if (turn.trace.stop?.confirmation === "waiting")
        turn.trace.stop.confirmation = "unconfirmed";
      requests.delete(turn);
    }
  }

  function stop(turn: Turn) {
    const request = requests.get(turn);
    if (!request || request.controller.signal.aborted || turn.trace.stop) return;
    turn.trace.stop = { atMs: elapsed(request.started), confirmation: "waiting" };
    request.stopTimer = setTimeout(() => {
      if (turn.trace.stop?.confirmation === "waiting")
        void source?.cancel(turn.id).catch(() => {});
      turn.reason = "stop_unconfirmed";
      turn.status = "incomplete";
      turn.trace.elapsedMs = elapsed(request.started);
      request.controller.abort();
    }, STOP_OBSERVATION_MS);
    if (turn.trace.http?.status === 200 && turn.trace.http.messageId) requestStop(turn);
  }

  function requestStop(turn: Turn) {
    const stop = turn.trace.stop;
    if (stop?.confirmation !== "waiting") return;
    stop.confirmation = "pending";
    void source?.cancel(turn.id).then(
      () => {
        if (!disposed) stop.confirmation = "acknowledged";
      },
      () => {
        if (!disposed) stop.confirmation = "unconfirmed";
      }
    );
  }

  function inspect(turn: Turn) {
    current.value.inspectedTurnId = turn.id;
  }

  function dispose() {
    disposed = true;
    probe?.abort();
    for (const [turn, request] of requests) {
      clearTimeout(request.stopTimer);
      request.controller.abort();
      const confirmation = turn.trace.stop?.confirmation;
      if (confirmation !== "pending" && confirmation !== "acknowledged")
        void source?.cancel(turn.id).catch(() => {});
    }
    requests.clear();
    conversations.value = [];
  }

  return {
    conversations,
    catalog,
    selected,
    current,
    inspected,
    availability,
    create,
    send,
    stop,
    inspect,
    load,
    dispose
  };
}

function elapsed(started: number) {
  return Math.round(performance.now() - started);
}
export const chatSessionKey: InjectionKey<ReturnType<typeof createChatSession>> =
  Symbol("login-chat");
export { INPUT_LIMIT };
