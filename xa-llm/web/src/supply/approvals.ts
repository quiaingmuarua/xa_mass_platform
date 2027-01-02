import { z } from "zod";
import { routeFields, provider, validId } from "./summary";

const id = z.string().refine(validId);
const revision = z.number().int().nonnegative();

const identity = { definitionId: id, definitionRevision: z.number().int().positive() };
const evidence = z.strictObject({
  ...routeFields,
  addressMode: z.enum(["fixed", "host"]),
  endpointDigest: z.string().regex(/^[a-f0-9]{64}$/)
});
const binding = z.union([
  evidence.extend({
    ...identity,
    fingerprint: z.string().regex(/^v[12]:[a-f0-9]{64}$/)
  }),
  z.strictObject({
    ...identity,
    protocols: z.strictObject({
      anthropic_messages: evidence,
      openai_responses: evidence.extend({ authentication: z.literal("bearer") })
    }),
    fingerprint: z.string().regex(/^v3:[a-f0-9]{64}$/)
  })
]);

export const channelReview = z
  .strictObject({
    schemaVersion: z.literal(1),
    hostKey: z.string().min(1).max(128),
    authenticationMode: z.literal("provider"),
    apiProviders: z.record(id, binding),
    providers: z.record(id, provider)
  })
  .refine((r) =>
    Object.values(r.providers).every(
      (p) =>
        !!p.apiProvider &&
        Object.hasOwn(r.apiProviders, p.apiProvider) &&
        p.models.every((m) => {
          const target = r.apiProviders[p.apiProvider!];
          if (!("protocols" in target)) return Object.hasOwn(target.modelMapping, m);
          return (
            !!p.modelsByProtocol &&
            Object.entries(p.modelsByProtocol).every(
              ([name, ids]) =>
                (name === "anthropic_messages" || name === "openai_responses") &&
                ids.every((id) =>
                  Object.hasOwn(target.protocols[name].modelMapping, id)
                )
            ) &&
            Object.values(p.modelsByProtocol).some((ids) => ids.includes(m))
          );
        })
    )
  );

export const approvals = z.strictObject({
  revision,
  approvals: z.array(
    z.strictObject({
      providerUserId: z.string(),
      hostKey: z.string(),
      apiProvider: id,
      definitionId: id,
      review: binding.nullish()
    })
  )
});

export type ChannelReview = z.infer<typeof channelReview>;
export type ApprovalsSnapshot = z.infer<typeof approvals>;
