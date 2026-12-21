import type { Demo } from "../preview/data";
import { directorySchema, type Directory } from "./definitions";
import { supplyRequest } from "./managed";
import { validModel } from "./summary";

export function desktopNames(directory: Directory) {
  const byModel = new Map<string, string[]>();
  for (const entry of Object.values(directory.desktopMappings ?? {}))
    for (const [name, id] of Object.entries(entry.models)) {
      const names = byModel.get(id) ?? [];
      names.push(name);
      byModel.set(id, names);
    }
  return byModel;
}

export function desktopChange(
  directory: Directory,
  maker: string,
  models: Record<string, string>,
  enabled: boolean,
  channel?: string
) {
  const old = directory.desktopMappings?.[maker];
  const before = new Map(Object.entries(old?.models ?? {}));
  const after = new Map(Object.entries(models));
  const affected = new Set<string>();
  const delta: string[] = [];
  const toggled = !!old?.enabled !== enabled;
  if (toggled) delta.push((enabled ? "启用 " : "停用 ") + maker + " 的共享入口");
  for (const [name, id] of before) {
    if (toggled || after.get(name) !== id) affected.add(id);
    if (after.get(name) !== id)
      delta.push(name + "  " + id + " → " + (after.get(name) || "移除"));
  }
  for (const [name, id] of after) {
    if (toggled || before.get(name) !== id) affected.add(id);
    if (!before.has(name)) delta.push("新增 " + name + " → " + id);
  }
  const others = affected.size
    ? Object.entries(directory.apiProviders)
        .filter(
          ([id, c]) =>
            id !== channel &&
            Object.keys(c.modelMapping).some((key) => affected.has(key))
        )
        .map(([id, c]) => (c.displayName === id ? id : c.displayName + " (" + id + ")"))
    : [];
  const confirmChange =
    (!!old?.enabled && !enabled) ||
    Array.from(before).some(([name, id]) => after.get(name) !== id);
  return { maker, enabled, models, delta, others, confirmChange };
}

// Only explicitly edited targets in the channel participate. Preserve the
// original discovery order, including interleaved names for other channels.
export function channelDesktop(
  directory: Directory,
  channel: string,
  ids: string[],
  edits: ReadonlyMap<string, string>,
  activate: ReadonlySet<string>
) {
  const changes: ReturnType<typeof desktopChange>[] = [];
  const inactive: string[] = [];
  const groups = new Map<string, Set<string>>();
  for (const id of ids) {
    const maker = directory.actualModels[id]?.modelProvider;
    if (!maker) continue;
    const group = groups.get(maker) ?? new Set<string>();
    group.add(id);
    groups.set(maker, group);
  }
  for (const [maker, group] of groups) {
    const old = directory.desktopMappings?.[maker];
    const replacements = new Map<string, string[]>();
    for (const id of group) {
      const value = edits.get(id);
      if (value === undefined) continue;
      const names = value.trim() ? value.split(/[,，]/).map((name) => name.trim()) : [];
      if (!names.every(validModel))
        return {
          changes,
          inactive,
          issue: id + " 的客户端请求名无效，请用逗号分隔多个名称。"
        };
      replacements.set(id, names);
    }
    const pairs: [string, string][] = [];
    for (const [name, id] of Object.entries(old?.models ?? {})) {
      const next = replacements.has(id) ? replacements.get(id)!.shift() : name;
      if (next) pairs.push([next, id]);
    }
    for (const [id, names] of replacements)
      for (const name of names) pairs.push([name, id]);
    const models = Object.fromEntries(pairs);
    if (Object.keys(models).length !== pairs.length)
      return {
        changes,
        inactive,
        issue: maker + " 的客户端请求名重复，请核对该厂商已有的映射。"
      };
    if (pairs.length > 100)
      return { changes, inactive, issue: maker + " 最多可配置 100 个客户端请求名。" };
    if (!pairs.length && old?.enabled)
      return {
        changes,
        inactive,
        issue: "如需移除 " + maker + " 的最后一个名称，请先停用该厂商的共享入口。"
      };
    const canEnable = !old?.enabled && pairs.some(([, id]) => group.has(id));
    if (canEnable) inactive.push(maker);
    if (!replacements.size && !(canEnable && activate.has(maker))) continue;
    const change = desktopChange(
      directory,
      maker,
      models,
      !!old?.enabled || (canEnable && activate.has(maker)),
      channel
    );
    if (change.delta.length) changes.push(change);
  }
  return { changes, inactive, issue: "" };
}

export async function saveDesktop(
  base: string,
  signal: AbortSignal,
  demo: Demo | null,
  directory: Directory,
  change: ReturnType<typeof desktopChange>
) {
  const { maker, enabled, models, confirmChange } = change;
  if (!demo)
    return directorySchema.parse(
      await supplyRequest(base, signal, "/definitions/desktop/" + maker, {
        revision: directory.revision,
        enabled,
        models,
        confirmChange
      })
    );
  const desktopMappings = { ...directory.desktopMappings };
  if (Object.keys(models).length) desktopMappings[maker] = { enabled, models };
  else delete desktopMappings[maker];
  const next = directorySchema.parse({
    ...directory,
    desktopMappings,
    schemaVersion: 2,
    revision: directory.revision + 1
  });
  demo.desktop(next);
  return next;
}
