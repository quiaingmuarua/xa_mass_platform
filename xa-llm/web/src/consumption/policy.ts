import { z } from "zod";
import {
  workspaceRequest,
  WorkspaceApiError,
  type WorkspaceTransport
} from "../shared/api";
import { directorySchema } from "../supply/definitions";
import { validId, validModel } from "../supply/summary";
import type { GroupDraft } from "./groups";
import { multiplierSchema } from "../shared/pricing";

const revision = z.number().int().nonnegative();
const id = z.string().refine(validId);
const model = z.string().refine(validModel);
const optionalId = z.union([id, z.literal("")]);
const path = "/consumption/groups";
const groups = z.strictObject({
  revision,
  definitionRevision: revision,
  recommended: optionalId,
  groups: z.array(
    z.strictObject({
      id,
      groupIdentity: z.string().uuid(),
      name: z.string(),
      description: z.string(),
      enabled: z.boolean(),
      chargeCredits: z.boolean().optional(),
      userConcurrency: z.number().int().min(1).max(1024).optional(),
      revision,
      channels: z.record(
        id,
        z.strictObject({
          scope: z.enum(["all", "selected"]),
          multiplier: multiplierSchema,
          models: z.array(model)
        })
      ),
      defaults: z.record(id, id)
    })
  ),
  members: z.array(
    z.strictObject({
      id: z.string(),
      name: z.string(),
      groupId: optionalId,
      agentId: z.string().nullish(),
      customer: z.boolean().optional(),
      eligibility: z.enum(["eligible", "no_project", "disabled"]).default("eligible"),
      keys: revision
    })
  )
});
export const groupOptions = groups
  .omit({ members: true })
  .extend({ counts: z.record(id, revision) });
const review = z.strictObject({
  confirmation: z.string().min(1),
  changes: z.array(z.strictObject({ model, from: optionalId, to: optionalId })),
  bound: revision,
  boundKeys: revision,
  users: z.array(z.string()),
  keys: revision,
  multipliers: z.array(
    z.strictObject({
      channel: id,
      from: z.union([multiplierSchema, z.literal("")]),
      to: multiplierSchema
    })
  ),
  priceKeys: revision,
  reconfigureKeys: revision,
  recommended: optionalId,
  available: revision
});
export function parsePolicy(value: unknown) {
  return groups.parse(value);
}
export type LivePolicy = Awaited<ReturnType<typeof loadPolicy>>;
export async function loadPolicy(
  base: string,
  signal: AbortSignal,
  transport: WorkspaceTransport = workspaceRequest,
  members = true
) {
  const [policy, directory] = await Promise.all([
    members
      ? transport(base, signal, path)
          .then(parsePolicy)
          .then((p) => ({ ...p, counts: {} as Record<string, number> }))
      : transport(base, signal, path + "/options?includeDisabled=true").then(
          (value) => ({
            ...groupOptions.parse(value),
            members: [] as ReturnType<typeof parsePolicy>["members"]
          })
        ),
    transport(base, signal, "/supply/definitions").then((v) => directorySchema.parse(v))
  ]);
  if (policy.definitionRevision !== directory.revision)
    throw new WorkspaceApiError("revision_conflict");
  const { revision, definitionRevision } = policy;
  async function inspect(
    change:
      | { group: GroupDraft }
      | { userId: string; groupId: string }
      | { deleteGroupId: string }
  ) {
    const body = { revision, definitionRevision, ...change };
    const result = review.parse(await transport(base, signal, path + "/review", body));
    return {
      ...result,
      async commit() {
        const saved = review.parse(
          await transport(base, signal, path, {
            ...body,
            confirmation: result.confirmation
          })
        );
        if (saved.confirmation !== result.confirmation)
          throw new WorkspaceApiError("revision_conflict");
      }
    };
  }
  return { ...policy, directory, inspect };
}
export function policyError(e: unknown) {
  return e instanceof WorkspaceApiError
    ? e.message
    : "变更结果未确认。请重新读取并核对，不要重复提交。";
}
