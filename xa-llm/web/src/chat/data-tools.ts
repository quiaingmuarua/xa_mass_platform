import { tool } from "ai";
import { z } from "zod";

const scalar = z.union([z.string(), z.number(), z.boolean(), z.null()]);
const field = z.string().min(1).max(100);
const filter = z.strictObject({ field, equals: scalar }).nullable();
const bytes = (value: string) => new TextEncoder().encode(value).length;
export const exampleData = JSON.stringify(
  [
    { id: "A01", region: "上海", amount: 1280 },
    { id: "A02", region: "北京", amount: 960 },
    { id: "A03", region: "上海", amount: 350 }
  ],
  null,
  2
);

export function parseData(raw: string) {
  if (bytes(raw) > 256 * 1024) throw new Error("本页数据不能超过 256 KiB");
  try {
    return z.array(z.record(field, scalar)).min(1).max(1000).parse(JSON.parse(raw));
  } catch {
    throw new Error(
      "请提供 1–1,000 行 JSON 对象数组，字段只支持文本、数字、布尔值和空值"
    );
  }
}
export type Rows = ReturnType<typeof parseData>;
export function dataTools(rows: Rows) {
  const fields = new Map<string, string>();
  for (const row of rows)
    for (const [name, item] of Object.entries(row))
      if (item != null || !fields.has(name))
        fields.set(name, item === null ? "null" : typeof item);
  function check(key: string) {
    if (!fields.has(key)) throw new Error("字段不存在");
  }
  function select(where: z.infer<typeof filter>) {
    if (!where) return rows;
    check(where.field);
    return rows.filter(
      (r) => Object.hasOwn(r, where.field) && r[where.field] === where.equals
    );
  }
  function output<T>(data: T, signal?: AbortSignal) {
    signal?.throwIfAborted();
    if (bytes(JSON.stringify(data)) > 16384) throw new Error("工具输出超过 16 KiB");
    return data;
  }
  const value = (row: Rows[number], key: string) =>
    Object.hasOwn(row, key) ? row[key] : null;
  return {
    describe_data: tool({
      description: "获取本页数据字段、类型和行数，不包含记录正文。",
      inputSchema: z.strictObject({}),
      execute: async (_, { abortSignal }) =>
        output(
          {
            count: rows.length,
            fields: [...fields].map(([name, type]) => ({ name, type }))
          },
          abortSignal
        )
    }),
    query_rows: tool({
      description:
        "按字段精确筛选和排序，返回最多 20 行。where、sort 均可为 null。offset 从 0 开始。",
      inputSchema: z.strictObject({
        where: filter,
        sort: field.nullable(),
        descending: z.boolean(),
        offset: z.number().int().min(0).max(999),
        limit: z.number().int().min(1).max(20)
      }),
      execute: async ({ where, sort, descending, offset, limit }, { abortSignal }) => {
        const matches = select(where).slice();
        if (sort) {
          check(sort);
          matches.sort((a, b) => {
            const x = value(a, sort),
              y = value(b, sort);
            return (
              (descending ? -1 : 1) *
              (typeof x === "number" && typeof y === "number"
                ? x - y
                : String(x).localeCompare(String(y)))
            );
          });
        }
        return output(
          { total: matches.length, rows: matches.slice(offset, offset + limit) },
          abortSignal
        );
      }
    }),
    aggregate_rows: tool({
      description: "筛选后按字段分组，计算数值列的统计值。where 和 groupBy 可为 null。",
      inputSchema: z.strictObject({
        where: filter,
        groupBy: field.nullable(),
        field,
        operation: z.enum(["count", "sum", "avg", "min", "max"])
      }),
      execute: async ({ where, groupBy, field, operation }, { abortSignal }) => {
        check(field);
        if (groupBy) check(groupBy);
        const groups = new Map<z.infer<typeof scalar>, number[]>();
        for (const row of select(where)) {
          const key = groupBy ? value(row, groupBy) : null;
          const amount = operation === "count" ? 1 : value(row, field);
          if (typeof amount !== "number") throw new Error("统计字段须为数字");
          if (!groups.has(key)) groups.set(key, []);
          groups.get(key)!.push(amount);
        }
        return output(
          [...groups].map(([group, ns]) => {
            const sum = ns.reduce((n, v) => n + v, 0);
            const result =
              operation === "min"
                ? Math.min(...ns)
                : operation === "max"
                  ? Math.max(...ns)
                  : operation === "avg"
                    ? sum / ns.length
                    : sum;
            if (!Number.isFinite(result)) throw new Error("统计结果超出范围");
            return { group, value: result };
          }),
          abortSignal
        );
      }
    })
  };
}
