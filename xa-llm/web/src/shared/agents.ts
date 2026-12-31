import { z } from "zod";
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
const agentStatus = z.strictObject({
  userId,
  displayName: z.string().min(1),
  enabled: z.boolean()
});
export const agentDirectory = z.array(
  agentStatus.extend({
    customers: count,
    canEnroll: z.boolean()
  })
);
export const agentMonth = z.strictObject({
  completed: count,
  freshness,
  activeCustomers: count,
  consumptionPoints: consumptionAmount,
  valued: count,
  gap: z.boolean()
});
export const agentMonths = z.record(userId, agentMonth);
export type Agent = z.infer<typeof agentDirectory>[number] & {
  month?: z.infer<typeof agentMonth>;
};
export function agentName(agent: Pick<Agent, "displayName" | "userId">) {
  return agent.displayName === agent.userId
    ? agent.userId
    : agent.displayName + " · " + agent.userId;
}
