import { z } from "zod";
import { loginInstance, playgroundStorage } from "@/access-session";
import type { Conversation } from "./session";
import { failures, type FailureStage } from "./report";

const protocol = z.enum(["anthropic_messages", "openai_responses"]);
// Whitelist the display projection. Never serialize SDK messages, provider
// metadata, tool arguments/results, input datasets or live credentials.
const step = z.object({
  sent: z.boolean().optional(),
  failure: z.enum(Object.keys(failures) as FailureStage[]).optional(),
  omittedArguments: z.boolean().optional(),
  ordinaryInput: z.number().optional(),
  unpriced: z.boolean().optional(),
  messageId: z.string().max(128).optional(),
  inputTokens: z.number().optional(),
  outputTokens: z.number().optional(),
  firstDataMs: z.number().optional(),
  elapsedMs: z.number().optional(),
  cacheRead: z.number().optional(),
  cacheWrite: z.number().optional(),
  settlement: z.string().optional(),
  debited: z.string().optional(),
  verified: z.boolean().optional(),
  status: z.number().optional()
});
const turn = z.object({
  id: z.uuid(),
  agent: z.boolean().optional(),
  prompt: z.string(),
  model: z.string(),
  reply: z.string(),
  status: z
    .enum(["streaming", "complete", "stopped", "incomplete"])
    .transform((v) => (v === "streaming" ? ("incomplete" as const) : v)),
  elapsedMs: z.number().optional(),
  firstDataMs: z.number().optional(),
  trace: step,
  steps: z.array(step).max(6),
  tools: z
    .array(z.object({ name: z.string(), id: z.string(), ms: z.number().optional() }))
    .max(12)
});
const saved = z.object({
  owner: z.string(),
  instance: z.string(),
  selected: z.number(),
  conversations: z
    .array(
      z.object({
        id: z.number(),
        model: z.string(),
        sessionId: z.uuid(),
        keyId: z.string().optional(),
        channel: z.string().optional(),
        keyRevoked: z.boolean().optional(),
        protocol: protocol.optional(),
        agent: z.boolean().optional(),
        group: z.string().optional(),
        authorization: z.string().optional(),
        draft: z.string(),
        turns: z.array(turn)
      })
    )
    .nonempty(),
  video: z.object({
    group: z.string().optional(),
    prompt: z.string(),
    model: z.string(),
    keyId: z.string(),
    resolution: z.string(),
    ratio: z.string(),
    duration: z.number(),
    task: z.string(),
    pending: z.string()
  })
});

export function tabHistory(owner: string) {
  const instance = loginInstance();
  let unavailable = !instance;
  function load() {
    try {
      const data = sessionStorage.getItem(playgroundStorage);
      if (!data) return;
      const state = saved.parse(JSON.parse(data));
      if (
        instance &&
        state.instance === instance &&
        state.owner === owner &&
        state.conversations.some((c) => c.id === state.selected)
      )
        return state;
      sessionStorage.removeItem(playgroundStorage);
    } catch {
      unavailable = true;
    }
  }
  function save(
    conversations: Conversation[],
    selected: number,
    video: z.infer<typeof saved>["video"]
  ) {
    if (!instance || instance !== loginInstance()) return false;
    try {
      const active = new Set(
        conversations
          .filter((c) => c.turns.at(-1)?.status === "streaming")
          .map((c) => c.id)
      );
      active.add(selected);
      const state = saved.parse({ owner, instance, conversations, selected, video });
      while (true) {
        const data = JSON.stringify(state);
        if (
          state.conversations.length <= 20 &&
          new TextEncoder().encode(data).length <= 2 * 1024 * 1024
        ) {
          try {
            sessionStorage.setItem(playgroundStorage, data);
            return true;
          } catch (error) {
            if (!(error instanceof DOMException && error.name === "QuotaExceededError"))
              throw error;
          }
        }
        let index = state.conversations.length - 1;
        while (index >= 0 && active.has(state.conversations[index].id)) index--;
        if (index < 0) break;
        state.conversations.splice(index, 1);
      }
    } catch {
      /* Keep current state in memory if the browser cannot persist it. */
    }
    try {
      sessionStorage.removeItem(playgroundStorage);
    } catch {
      /* disabled */
    }
    return false;
  }
  const initial = load();
  return { initial, save, unavailable };
}
