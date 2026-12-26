import { z } from "zod";
import { isAccessKey } from "@/access-session";
import { userId } from "@/current-user";

export const count = z.number().int().nonnegative().safe();
export const freshness = z.strictObject({
  status: z.enum(["ready", "delayed", "exact"]),
  updatedAt: count
});
export const consumptionAmount = z
  .string()
  .regex(/^\d+(\.\d{1,16})?$/)
  .nullish();
export const agentStatus = z.strictObject({
  userId,
  displayName: z.string().min(1),
  enabled: z.boolean()
});
export const agentDirectory = z.array(
  agentStatus.extend({
    customers: count,
    month: z
      .strictObject({
        completed: count,
        freshness,
        activeCustomers: count,
        consumptionUsd: consumptionAmount,
        valued: count,
        gap: z.boolean()
      })
      .nullish()
  })
);
export const issuedLogin = z.strictObject({
  userId,
  accessKey: z.string().refine(isAccessKey)
});
export type Agent = z.infer<typeof agentDirectory>[number];
export function agentName(agent: Pick<Agent, "displayName" | "userId">) {
  return agent.displayName === agent.userId
    ? agent.userId
    : agent.displayName + " · " + agent.userId;
}
