import { z } from "zod";
export const textDimensions = [
  {
    protocol: "anthropic_messages",
    property: "chat.messages.models",
    dimension: "messagesModel",
    name: "Messages"
  },
  {
    protocol: "openai_responses",
    property: "chat.responses.models",
    dimension: "responsesModel",
    name: "Responses"
  }
] as const;

export const validModel = (s: string) =>
  s.length <= 128 &&
  s
    .split("/")
    .every((part) => part !== "." && part !== ".." && /^[a-zA-Z0-9_.-]+$/.test(part));
const model = z.string().refine(validModel);
export const catalogProtocols = z.partialRecord(
  z.enum(["anthropic_messages", "openai_responses", "seedance"]),
  z
    .array(model)
    .min(1)
    .refine((a) => new Set(a).size === a.length)
);
export const grantedModels = catalogProtocols.refine(
  (p) => Object.keys(p).length > 0 && Object.values(p).every((a) => a.length <= 100)
);
export const protocolModels = grantedModels.refine(
  (p) => !p.seedance || Object.keys(p).length === 1
);
export const nativeNames = z.enum([
  "anthropic_messages",
  "openai_responses",
  "seedance"
]);
export type Protocol = z.infer<typeof nativeNames>;
export type ModelScope = z.infer<typeof protocolModels>;
export type Routes<R> = Partial<Record<Protocol, R>>;
export type Mapping = { modelMapping: Record<string, string> };
export type Channel = Mapping & {
  protocol?: string;
  protocols?: Partial<Record<z.infer<typeof nativeNames>, Mapping>>;
};

// Single-route declarations are still readable. Never infer additional pairs from
// the union of a Provider's models, or use a template's first target for an account.
export function routeEntries<R extends Mapping>(
  c: R & { protocol?: string; protocols?: Routes<R> }
): [Protocol, R][] {
  return c.protocols
    ? nativeNames.options.flatMap((p): [Protocol, R][] => {
        const r = c.protocols?.[p];
        return r ? [[p, r]] : [];
      })
    : [[nativeNames.parse(c.protocol ?? "anthropic_messages"), c]];
}

export function mappings(c?: Channel, scope?: ModelScope | null) {
  if (!c) return [];
  return routeEntries(c).flatMap(([protocol, route]) =>
    Object.entries(route.modelMapping)
      .filter(([id]) => !scope || scope[protocol]?.includes(id))
      .map(([id, upstream]) => ({ protocol, id, upstream }))
  );
}
export function modelIds(c?: Channel) {
  return [...new Set(mappings(c).map((r) => r.id))];
}
export const nativeName = (name: string) =>
  name === "anthropic_messages"
    ? "Messages"
    : name === "openai_responses"
      ? "Responses"
      : "Seedance";
