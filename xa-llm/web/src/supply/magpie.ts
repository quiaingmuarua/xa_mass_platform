import { z } from "zod";
import { validId, validModel } from "./summary";
import { address, messagesAddress } from "./draft";
import { inspect, type Registration, type Pair } from "./onboarding";
import {
  definitionWriter,
  prepareAccountChannel,
  sameMapping,
  type Directory
} from "./definitions";
import { online, supplyRequest, SupplyFailure, type Management } from "./managed";
import type { Model } from "../shared/observations";
import type { Demo } from "../preview/data";

const catalogSchema = z.strictObject({
  endpoint: z.string(),
  providers: z
    .array(
      z.strictObject({
        id: z.string().refine(validId),
        models: z
          .array(
            z.strictObject({
              id: z.string().refine(validModel),
              displayName: z.string().max(128)
            })
          )
          .min(1)
      })
    )
    .min(1),
  excluded: z.number().int().nonnegative()
});
export type Catalog = z.infer<typeof catalogSchema>;
export function gatewayOrigin(input: string, local = false) {
  if (local) {
    const url = address(input);
    return url?.pathname === "/" && messagesAddress(input, false, true)
      ? url.origin
      : "";
  }
  if (!/^https:\/\/[A-Za-z0-9.-]+(?::443)?\/?$/.test(input) || !URL.canParse(input))
    return "";
  const url = new URL(input);
  return url.hostname.includes(".") && /\.[a-z][a-z0-9-]*$/.test(url.hostname)
    ? url.origin
    : "";
}
export async function discover(
  base: string,
  signal: AbortSignal,
  gatewayUrl: string,
  apiKey: string,
  local = false
) {
  const catalog = catalogSchema.parse(
    await supplyRequest(base, signal, "/magpie/discover", {
      gatewayUrl,
      apiKey,
      ...(local ? { addressMode: "host" } : {})
    })
  );
  if (
    catalog.endpoint !== gatewayUrl + "/v1/messages" ||
    catalog.providers.some((p) => p.models.some((m) => !m.id.startsWith(p.id + "/")))
  )
    throw new SupplyFailure("magpie_invalid");
  return catalog;
}
const providerNames = new Map(
  Object.entries({
    copilot: "GitHub Copilot",
    gemini: "Gemini CLI",
    codex: "ChatGPT",
    claude: "Claude",
    google: "Google API",
    antigravity: "Antigravity"
  })
);
export const titleOf = (provider: string) => providerNames.get(provider) ?? provider;
export type Selection = {
  definition?: string;
  provider: string;
  pairs: Pair[];
  maxParallel: number;
};
export type SupplyTarget = { tab: "instances" | "channels"; id: string };
type Entry = {
  choices: string[];
  definition: string;
  local: string;
  existing?: SupplyTarget;
  registered: boolean;
  linked: boolean;
  mapping: Record<string, string>;
  choice: Selection;
};
export function review(
  selected: Selection[],
  endpoint: string,
  directory: Directory,
  host: Management,
  models: Model[],
  personal: boolean,
  addressMode: "fixed" | "host" = "fixed"
) {
  const issues = new Set<string>();
  const definitionsAtHost = new Set(
    Object.values(host.apiProviders)
      .filter(
        (route) =>
          route.addressMode === "host" && new URL(route.endpoint).href === endpoint
      )
      .map((route) => route.definitionId)
  );
  const makers = new Map<string, string>();
  const registrations = new Map<string, Registration>();
  const identities = new Map<string, string>();
  const entries: Entry[] = [];
  if (!selected.length || selected.length > 10) issues.add("每次请选择 1–10 个渠道");
  let seats = 0;
  for (const choice of selected) {
    const { provider, pairs, maxParallel } = choice;
    const label = titleOf(provider);
    const identified = pairs.filter((pair) => pair.actual && pair.maker);
    const changes = inspect(identified, directory, models, false, personal);
    if (identified.length !== pairs.length)
      issues.add(
        label +
          " · 请先核对剩余 " +
          (pairs.length - identified.length) +
          " 个型号的本地身份和厂商"
      );
    else changes.problems.forEach((msg) => issues.add(label + " · " + msg));
    for (const p of pairs) {
      if (!p.actual || !p.maker) continue;
      if (
        !p.upstream.startsWith(provider + "/") ||
        !validId(p.maker) ||
        !validModel(p.actual) ||
        [p.actual, p.maker].some((v) => Object.hasOwn(Object.prototype, v))
      )
        issues.add(label + " · 请确认实际模型 ID 和模型厂商");
      const known =
        directory.actualModels[p.actual]?.modelProvider || identities.get(p.actual);
      if (known && known !== p.maker) issues.add(p.actual + " 的厂商归属冲突");
      identities.set(p.actual, p.maker);
    }
    for (const [id, name] of changes.makers) makers.set(id, name);
    for (const [id, model] of changes.models) {
      if (
        registrations.has(id) &&
        registrations.get(id)?.displayName !== model.displayName
      )
        issues.add(id + " 的显示名称不一致，请统一同一型号的名称");
      registrations.set(id, model);
    }
    const prefix = provider + "/";
    const mapping = changes.mapping;
    const related = Object.entries(directory.apiProviders).filter(
      ([id, c]) =>
        c.addressMode === addressMode &&
        (addressMode === "host"
          ? host.requireQualifiedChannels || definitionsAtHost.has(id)
          : c.endpoint && new URL(c.endpoint).href === endpoint) &&
        Object.values(c.modelMapping).some((v) => v.startsWith(prefix))
    );
    const matches = related.filter(
      ([, c]) =>
        c.authentication === "bearer" &&
        Object.values(c.modelMapping).every((v) => v.startsWith(prefix)) &&
        pairs.every((p) => !p.actual || c.modelMapping[p.actual] === p.upstream)
    );
    const strict = host.requireQualifiedChannels;
    const candidates = matches.map(([id]) => id);
    if (
      strict
        ? choice.definition !== ":new" &&
          (choice.definition
            ? !candidates.includes(choice.definition)
            : !!matches.length)
        : related.length > 1 || (related.length && matches.length !== 1)
    )
      issues.add(label + " · 请明确选择核对过的 Magpie 渠道，或另建独立渠道");
    const definition = strict
      ? choice.definition && candidates.includes(choice.definition)
        ? choice.definition
        : ""
      : (matches[0]?.[0] ?? "");
    const def = matches.find(([id]) => id === definition)?.[1];
    const routes = Object.entries(host.apiProviders).filter(([, c]) =>
      strict
        ? !!def &&
          c.definitionId === definition &&
          c.definitionRevision === def.definitionRevision &&
          new URL(c.endpoint).href === endpoint
        : (definition && c.definitionId === definition) ||
          (new URL(c.endpoint).href === endpoint &&
            Object.values(c.modelMapping).some((v) => v.startsWith(prefix)))
    );
    const local = routes[0]?.[0] ?? "";
    const route = routes[0]?.[1];
    if (
      route &&
      (!def ||
        routes.length !== 1 ||
        route.definitionId !== definition ||
        (route.addressMode ?? "fixed") !== addressMode ||
        route.definitionRevision !== def.definitionRevision ||
        new URL(route.endpoint).href !== endpoint ||
        route.authentication !== "bearer" ||
        !sameMapping(route.modelMapping, def.modelMapping))
    )
      issues.add(label + " · 已有本机配置，请先核对渠道引用及版本");
    const accounts = Object.entries(host.providers).filter(
      ([, p]) => p.apiProvider === local
    );
    let existing: SupplyTarget | undefined;
    if (accounts.length) {
      // Compare saved subsets only on this exact Host route. Never pick a credential for the user.
      const uncovered = new Set(pairs.map((p) => p.actual).filter(Boolean));
      for (const [, account] of accounts) {
        for (const model of account.models) uncovered.delete(model);
        if (!uncovered.size) break;
      }
      if (uncovered.size)
        issues.add(label + " · 已有账号未覆盖所选型号，请在该渠道下添加账号");
      existing =
        accounts.length === 1
          ? { tab: "instances", id: accounts[0][0] }
          : { tab: "channels", id: local };
    } else {
      if (!Number.isInteger(maxParallel) || maxParallel < 1 || maxParallel > 15000)
        issues.add(label + " · 并发副本必须为 1–15,000 的整数");
      seats += maxParallel;
    }
    entries.push({
      choices: candidates,
      definition,
      local,
      existing,
      registered: !!def,
      linked: !!route,
      mapping,
      choice
    });
  }
  if (
    seats + Object.values(host.providers).reduce((n, p) => n + p.maxParallel, 0) >
    15000
  )
    issues.add("受管 Host 的副本总数不能超过 15,000");
  return {
    addressMode,
    endpoint,
    entries,
    issues: [...issues],
    makers,
    registrations,
    seats,
    actualCount: identities.size
  };
}

export async function saveMagpie(
  plan: ReturnType<typeof review>,
  endpoint: string,
  secret: string,
  context: {
    base: string;
    signal: AbortSignal;
    demo: Demo | null;
    directory: Directory;
    host: Management;
    progress: (label: string) => void;
    changed: (d: Directory) => void;
    updated: (h: Management) => void;
    complete: (provider: string, target: SupplyTarget, existing: boolean) => void;
  }
) {
  const { base, signal, demo, progress } = context;
  let { directory, host } = context;
  if (plan.issues.length || !secret || plan.endpoint !== endpoint)
    throw new SupplyFailure("invalid_supply");
  const write = definitionWriter(base, signal, demo);
  const create = demo ? null : online(base, signal);
  async function record(
    kind: Parameters<typeof write>[0],
    id: string,
    data: Record<string, unknown>,
    add = true
  ) {
    signal.throwIfAborted();
    directory = await write(kind, id, data, directory.revision, add);
    context.changed(directory);
    progress(
      (kind === "model-providers"
        ? "厂商 "
        : kind === "actual-models"
          ? "型号 "
          : "渠道 ") + String(data.displayName || id)
    );
  }
  for (const [id, displayName] of plan.makers)
    await record("model-providers", id, { displayName });
  for (const m of plan.registrations.values()) {
    const staged = demo && !demo.data.value.models.some((item) => item.id === m.id);
    await record(
      "actual-models",
      m.id,
      {
        modelProvider: m.maker,
        ...(m.displayName ? { displayName: m.displayName } : {})
      },
      !m.update
    );
    if (staged) demo.setEnabled(m.id, false);
  }
  for (const entry of plan.entries) {
    signal.throwIfAborted();
    const { choice, mapping, existing } = entry;
    const name = titleOf(choice.provider);
    if (existing) {
      context.complete(choice.provider, existing, true);
      continue;
    }
    const definition = entry.definition || crypto.randomUUID(),
      local = entry.local || crypto.randomUUID();
    if (!entry.registered)
      await record("api-providers", definition, {
        displayName: "Magpie · " + name,
        addressMode: plan.addressMode,
        ...(plan.addressMode === "fixed" ? { endpoint } : {}),
        authentication: "bearer",
        modelMapping: mapping
      });
    const def = directory.apiProviders[definition];
    if (
      !def ||
      def.addressMode !== plan.addressMode ||
      (plan.addressMode === "fixed" &&
        (!def.endpoint || new URL(def.endpoint).href !== endpoint)) ||
      def.authentication !== "bearer" ||
      !choice.pairs.every((p) => def.modelMapping[p.actual] === p.upstream)
    )
      throw new SupplyFailure("revision_conflict");
    if (!entry.linked) {
      signal.throwIfAborted();
      host = await prepareAccountChannel(
        base,
        signal,
        demo,
        host,
        local,
        definition,
        def,
        undefined,
        endpoint
      );
      context.updated(host);
      progress(name + " · Host 已引用");
    }
    const target = host.apiProviders[local];
    if (
      !target ||
      (target.addressMode ?? "fixed") !== plan.addressMode ||
      new URL(target.endpoint).href !== endpoint ||
      target.definitionId !== definition ||
      target.authentication !== "bearer" ||
      target.definitionRevision !== def.definitionRevision ||
      !sameMapping(target.modelMapping, def.modelMapping)
    )
      throw new SupplyFailure("revision_conflict");
    signal.throwIfAborted();
    const id = crypto.randomUUID();
    const body = {
      revision: host.revision,
      id,
      apiProvider: local,
      models: Object.keys(mapping),
      maxParallel: choice.maxParallel
    };
    const edit = { action: "create" as const };
    const next = demo
      ? demo.modify(edit, body)
      : await create?.(edit, { ...body, apiKey: secret });
    if (
      !next ||
      !("providers" in next) ||
      next.hostKey !== host.hostKey ||
      next.providers[id]?.apiProvider !== local ||
      next.providers[id].enabled ||
      !next.providers[id].credentialConfigured ||
      next.providers[id].maxParallel !== choice.maxParallel ||
      next.providers[id].models.length !== body.models.length ||
      !body.models.every((model) => next.providers[id].models.includes(model))
    )
      throw new SupplyFailure("unknown");
    host = next;
    context.updated(host);
    context.complete(choice.provider, { tab: "instances", id }, false);
  }
}
