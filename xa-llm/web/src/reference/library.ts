import { z } from "zod";
import { validId, validModel } from "../supply/summary";

import { modelText as text, profileSchema, fitsKind } from "../shared/modelProfile";
const makerId = text(64).refine(validId);
export const documentSchema = z.strictObject({
  schemaVersion: z.literal(1),
  modelProviders: z
    .array(z.strictObject({ id: makerId, displayName: text(128) }))
    .optional(),
  models: z.array(
    z
      .strictObject({
        id: text(128).refine(validModel),
        modelProvider: makerId,
        kind: z.enum(["chat", "video"]),
        displayName: text(128).optional(),
        profile: profileSchema.nullish()
      })
      .refine((m) => fitsKind(m.profile, m.kind === "video"))
  )
});
export type ModelDocument = z.infer<typeof documentSchema>;
const version = {
  revision: z.int().nonnegative(),
  profileRevision: z.int().nonnegative()
};
export const snapshotSchema = z.strictObject({ ...version, document: documentSchema });
export const reviewSchema = z.strictObject({
  ...version,
  changes: z.array(
    z.strictObject({
      type: z.enum(["provider", "model"]),
      id: z.string(),
      operation: z.enum(["create", "update", "unchanged"]),
      fields: z.array(z.string())
    })
  ),
  confirmation: z.string().min(1)
});
export type Review = z.infer<typeof reviewSchema>;
export const libraryPath = "/definitions/model-library";

// JSON.parse silently discards duplicate object keys. Check them before re-encoding for HTTP.
export function uniqueJson(raw: string): unknown {
  if (new TextEncoder().encode(raw).length > 131072)
    throw new Error("每批最多 128 KiB，请拆分后导入。");
  let value: unknown;
  try {
    value = JSON.parse(raw);
  } catch {
    throw new Error("JSON 格式有误，请检查引号和逗号。");
  }
  const stack: Set<string>[] = [];
  for (const [token] of raw.matchAll(/"(?:[^"\\]|\\.)*"\s*:?|[{}]/g)) {
    if (token === "{") stack.push(new Set());
    else if (token === "}") stack.pop();
    else if (token.endsWith(":")) {
      const k = JSON.parse(token.slice(0, -1));
      const keys = stack[stack.length - 1];
      if (keys.has(k)) throw new Error("JSON 中存在重复字段，请逐项核对。");
      keys.add(k);
    }
  }
  return value;
}
export function parseDocument(raw: string): ModelDocument {
  const checked = documentSchema.safeParse(uniqueJson(raw));
  if (!checked.success) {
    const issue = checked.error.issues[0];
    throw new Error(
      (issue.path.join(".") || "文档") +
        " 不符合模型资料 v1 格式，请核对字段、类型和取值。"
    );
  }
  const { models, modelProviders = [] } = checked.data;
  for (const rows of [models, modelProviders]) {
    if (rows.length > 100) throw new Error("每批最多 100 个厂商和 100 个模型。");
    if (new Set(rows.map((row) => row.id)).size !== rows.length)
      throw new Error("同批厂商或模型 ID 重复。");
  }
  return checked.data;
}
