import { WorkspaceApiError } from "../shared/api";
import { indexSnapshot, type Reference } from "../reference/catalog";
import { profileSchema, fitsKind } from "../shared/modelProfile";
import {
  parseDocument,
  documentSchema,
  type Review,
  type ModelDocument
} from "../reference/library";
import { directorySchema, type Directory } from "../supply/definitions";
import type { Declarations } from "./data";
import fixture from "./models.json";
import { suggested, suggestions } from "../reference/pricing";
import type { Price } from "../shared/pricing";

export function previewPrice(
  reference: Reference,
  maker: string,
  model: string
): Price {
  const rates = suggested(suggestions(reference, maker, model));
  return {
    currency: "USD",
    revision: rates ? Number(reference.date.replaceAll("-", "")) : 0,
    rates
  };
}

let reference: Reference | undefined;
export async function previewReference() {
  return (reference ??= indexSnapshot(
    JSON.parse((await import("../reference/models.catalog?raw")).default)
  ));
}

const samples = documentSchema.parse(fixture);
export function seedProfiles(directory: Directory) {
  if (directory.profileRevision !== undefined) return;
  directory.profileRevision = 0;
  for (const { id, modelProvider, kind, displayName, profile } of samples.models) {
    const row = directory.actualModels[id];
    if (row?.modelProvider !== modelProvider || (row.kind ?? "chat") !== kind) continue;
    row.displayName ??= displayName;
    if (profile) row.profile ??= profile;
  }
}

export function exportLibrary(d: Directory) {
  const document: ModelDocument = {
    schemaVersion: 1,
    modelProviders: Object.keys(d.modelProviders)
      .sort()
      .map((id) => ({ id, displayName: d.modelProviders[id].displayName })),
    models: Object.keys(d.actualModels)
      .sort()
      .flatMap((id) => {
        const { modelProvider, displayName, kind, profile } = d.actualModels[id];
        return modelProvider
          ? [
              {
                id,
                modelProvider,
                displayName: displayName || id,
                kind: kind ?? "chat",
                profile
              }
            ]
          : [];
      })
  };
  return { revision: d.revision, profileRevision: d.profileRevision ?? 0, document };
}

type Fields = Record<string, unknown>;
function record(value: unknown): value is Fields {
  return !!value && typeof value === "object" && !Array.isArray(value);
}
function merge(before: Fields, patch: Fields, prefix: string, fields: string[]) {
  const result = { ...before };
  for (const [key, value] of Object.entries(patch)) {
    const prior = before[key];
    if (record(value) || (record(prior) && value === null)) {
      const next = merge(
        record(prior) ? prior : {},
        record(value)
          ? value
          : Object.fromEntries(Object.keys(prior as Fields).map((k) => [k, null])),
        prefix + key + ".",
        fields
      );
      if (Object.keys(next).length) result[key] = next;
      else delete result[key];
    } else if (JSON.stringify(value ?? null) !== JSON.stringify(prior ?? null)) {
      if (value == null) delete result[key];
      else result[key] = value;
      fields.push(prefix + key);
    }
  }
  return result;
}

export function planLibrary(state: Declarations, request: Fields) {
  const d = state.directory;
  const revision = d.revision,
    profileRevision = d.profileRevision ?? 0;
  if (request.revision !== revision || request.profileRevision !== profileRevision)
    throw new WorkspaceApiError("revision_conflict", 409);
  let doc: ModelDocument;
  try {
    doc = parseDocument(JSON.stringify(request.document));
  } catch {
    throw new WorkspaceApiError("invalid_model_library", 400);
  }
  const modelProviders = { ...d.modelProviders },
    actualModels = { ...d.actualModels };
  const listed = new Map(state.models.map((m) => [m.id, m]));
  const aliases = new Set(state.models.flatMap((m) => m.aliases));
  const changes: Review["changes"] = [];
  function note(
    type: "model" | "provider",
    id: string,
    create: boolean,
    fields: string[]
  ) {
    changes.push({
      type,
      id,
      operation: create ? "create" : fields.length ? "update" : "unchanged",
      fields: fields.sort()
    });
  }
  for (const { id, displayName } of doc.modelProviders ?? []) {
    const current = Object.hasOwn(modelProviders, id) ? modelProviders[id] : undefined;
    note(
      "provider",
      id,
      !current,
      current?.displayName === displayName ? [] : ["displayName"]
    );
    modelProviders[id] = { displayName };
  }
  for (const { id, modelProvider, kind, displayName, profile } of doc.models) {
    if (aliases.has(id)) throw new WorkspaceApiError("alias_conflict", 409);
    if (!Object.hasOwn(modelProviders, modelProvider))
      throw new WorkspaceApiError("unknown_model_provider", 409);
    const m = listed.get(id);
    const old = Object.hasOwn(actualModels, id) ? actualModels[id] : undefined;
    const owner = old?.modelProvider || m?.maker;
    if (owner && owner !== modelProvider)
      throw new WorkspaceApiError("model_provider_locked", 409);
    if (old?.modelProvider && (old.kind ?? "chat") !== kind)
      throw new WorkspaceApiError("model_kind_locked", 409);
    if (!old?.modelProvider && !displayName)
      throw new WorkspaceApiError("invalid_model_library", 400);
    const fields: string[] = [];
    if (!old?.modelProvider) fields.push("id", "modelProvider", "kind");
    if (displayName && displayName !== (old?.displayName ?? (old ? id : undefined)))
      fields.push("displayName");
    const facts = merge(
      old?.profile ?? {},
      profile === null
        ? Object.fromEntries(Object.keys(old?.profile ?? {}).map((k) => [k, null]))
        : (profile ?? {}),
      "profile.",
      fields
    );
    const merged = Object.keys(facts).length ? profileSchema.parse(facts) : undefined;
    if (!fitsKind(merged, kind === "video"))
      throw new WorkspaceApiError("invalid_model_library", 400);
    note("model", id, !old?.modelProvider, fields);
    if (!fields.length) continue;
    actualModels[id] = {
      ...old,
      modelProvider,
      kind,
      displayName: displayName ?? old?.displayName,
      profile: merged,
      aliases: old?.aliases ?? m?.aliases ?? []
    };
    listed.set(id, {
      id,
      maker: modelProvider,
      aliases: m?.aliases ?? []
    });
  }
  const changed = changes.some((c) => c.operation !== "unchanged");
  const directory = changed
    ? directorySchema.parse({
        ...d,
        actualModels,
        modelProviders,
        revision: revision + Number(changes.some((c) => c.operation === "create")),
        profileRevision: profileRevision + 1
      })
    : d;
  return {
    changes,
    next: changed ? { ...state, models: [...listed.values()], directory } : state
  };
}
