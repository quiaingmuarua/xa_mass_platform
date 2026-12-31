import { z } from "zod";

const points = z.string().regex(/^-?\d+(?:\.\d{1,16})?$/);
const terms = {
  models: z.array(z.string()),
  playground: z.boolean(),
  chargeCredits: z.boolean()
};
export const management = z.object({
  direct: z.boolean(),
  availablePoints: points.nullish(),
  reconciling: z.boolean(),
  configured: z.boolean(),
  options: z.array(
    z.object({
      ...terms,
      id: z.string(),
      name: z.string(),
      authorization: z.string(),
      freePlayground: z.boolean()
    })
  ),
  invitation: z
    .object({
      revision: z.number().int(),
      token: z.string().regex(/^[\w-]{43}$/),
      enabled: z.boolean(),
      group: z.string().nullish(),
      giftPoints: points,
      budgetPoints: points.nullish(),
      maxEnrollments: z.number().int().nullish(),
      enrolled: z.number().int(),
      grantedPoints: points,
      status: z.string()
    })
    .nullish()
});
export const review = z.object({
  invitation: z.object({
    ...terms,
    group: z.string(),
    direct: z.boolean(),
    sponsor: z.string(),
    giftPoints: points,
    revision: z.number().int(),
    status: z.string()
  }),
  existing: z.boolean(),
  userId: z.string().nullish(),
  displayName: z.string().nullish()
});
export const receipt = z.object({
  requestId: z.string().uuid(),
  userId: z.string(),
  giftPoints: points
});
export const activated = z.object({ receipt, signedIn: z.boolean() });
export const reasons: Record<string, string> = {
  paused: "邀请已暂停",
  offer_changed: "授权已变化，请重新选择方案",
  full: "开户名额已用完",
  funds: "钱包可用余额不足，请补充余额或修改赠送",
  budget: "剩余赠送预算不足，请调整预算",
  gift_unavailable: "当前无法完成注册赠送，请联系邀请人。"
};
export type Management = z.infer<typeof management>;
export type Review = z.infer<typeof review>;
export type Receipt = z.infer<typeof receipt>;
