import { z } from "zod";
import { channel, provider, validId } from "./summary";

const id = z.string().refine(validId);
const revision = z.number().int().nonnegative();

const binding = channel.extend({
  definitionId: id,
  definitionRevision: z.number().int().positive(),
  addressMode: z.enum(["fixed", "host"]),
  endpointDigest: z.string().regex(/^[a-f0-9]{64}$/),
  fingerprint: z.string().regex(/^v[12]:[a-f0-9]{64}$/)
});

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
        p.models.every((m) =>
          Object.hasOwn(r.apiProviders[p.apiProvider!].modelMapping, m)
        )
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
