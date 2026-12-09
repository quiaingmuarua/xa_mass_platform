import { computed, reactive, ref, type InjectionKey } from "vue";
import { utf8Bytes, type ChatSource, type Message } from "./source";

type TurnStatus = "streaming" | "complete" | "stopped" | "incomplete";
export interface Turn {
  id: string;
  prompt: string;
  reply: string;
  status: TurnStatus;
}
interface Conversation {
  id: number;
  draft: string;
  turns: Turn[];
}
const INPUT_LIMIT = 4 * 1024;
const CONTEXT_LIMIT = 32 * 1024;
export function contextFor(turns: Turn[], prompt: string): Message[] {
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
  const selected = ref(0);
  const current = computed(
    () => conversations.value.find((c) => c.id === selected.value)!
  );
  const requests = new Map<Turn, AbortController>();
  let nextId = 0;
  let probe: AbortController | undefined;
  let disposed = false;

  function create() {
    const conversation = { id: ++nextId, draft: "", turns: [] };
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
      const enabled = await source.available(probe.signal);
      if (!disposed) availability.value = enabled ? "enabled" : "disabled";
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
      !c.draft.trim() ||
      utf8Bytes(c.draft) > INPUT_LIMIT ||
      c.turns.at(-1)?.status === "streaming"
    )
      return;
    const messages = contextFor(c.turns, c.draft);
    const turn = reactive<Turn>({
      id: crypto.randomUUID(),
      prompt: c.draft,
      reply: "",
      status: "streaming"
    });
    c.turns.push(turn);
    c.draft = "";
    const controller = new AbortController();
    requests.set(turn, controller);
    try {
      await source.stream(turn.id, messages, controller.signal, (text) => {
        if (!controller.signal.aborted) turn.reply += text;
      });
      if (!controller.signal.aborted) turn.status = "complete";
    } catch {
      if (!controller.signal.aborted) {
        turn.status = "incomplete";
        void source.cancel(turn.id).catch(() => {});
      }
    } finally {
      requests.delete(turn);
    }
  }

  function stop(turn: Turn) {
    const controller = requests.get(turn);
    if (!controller || controller.signal.aborted) return;
    turn.status = "stopped";
    controller.abort();
    void source?.cancel(turn.id).catch(() => {});
  }

  function dispose() {
    disposed = true;
    probe?.abort();
    for (const turn of requests.keys()) stop(turn);
    requests.clear();
    conversations.value = [];
  }

  return {
    conversations,
    selected,
    current,
    availability,
    create,
    send,
    stop,
    load,
    dispose
  };
}
export const chatSessionKey: InjectionKey<ReturnType<typeof createChatSession>> =
  Symbol("login-chat");
export { INPUT_LIMIT };
