import { routeChanges, type GroupDraft } from "../consumption/groups";
import { llmIdentity } from "../identity";
import { previewAgents, previewCreate } from "../preview";
import { customerPreview, agentPreview, accountType } from "./customers";
import { WorkspaceApiError, type WorkspaceTransport } from "../shared/api";
import { directorySchema } from "../supply/definitions";
import type { Action } from "../supply/managed";
import { usagePreview } from "./usageHistory";
import { previewUsage } from "../usage/preview";
import type { Demo } from "./data";
import { indexSnapshot } from "../reference/catalog";
import { suggested, suggestions } from "../reference/pricing";
import type { Price } from "../shared/pricing";

function cloneJson<T>(value: T): T {
  return value === undefined ? value : JSON.parse(JSON.stringify(value));
}

function confirmationToken(payload: unknown): string {
  return "preview:" + JSON.stringify(payload);
}

export function createPreviewTransport(demo: Demo): WorkspaceTransport {
  let reference: ReturnType<typeof indexSnapshot> | undefined;
  const customers = new Map([["alice", "east"]]);
  return async (_base, signal, suffix, body, caller) => {
    if (signal.aborted) throw new WorkspaceApiError("expired");
    const current = llmIdentity.current.value;
    const userId = caller?.userId ?? current?.userId ?? "";
    const role = caller?.role ?? current?.role ?? "admin";
    const [pathname, queryString] = suffix.split("?", 2);
    if (
      pathname.startsWith("/customers") &&
      !body &&
      (role === "llm-agent" || role === "admin")
    )
      return customerPreview(
        demo,
        customers,
        role === "admin" ? "" : userId,
        pathname,
        new URLSearchParams(queryString)
      );
    if (role === "llm-agent") throw new WorkspaceApiError("usage_access_denied", 403);
    if (pathname === "/agents" || pathname.startsWith("/agents/")) {
      if (role !== "admin") throw new WorkspaceApiError("usage_access_denied", 403);
      return agentPreview(
        demo,
        customers,
        pathname,
        body,
        queryString === "period=month"
      );
    }

    // Consumption keys
    if (pathname === "/keys" || pathname.startsWith("/keys/")) {
      return cloneJson(demo.consumer(userId, pathname, body));
    }

    // Personal consumption access
    if (pathname === "/consumption" && !body) {
      const group = demo.groups.groupFor(userId);
      const channels = demo.choicesFor(userId);
      reference ??= indexSnapshot(
        JSON.parse((await import("../reference/models.catalog?raw")).default)
      );
      const prices: Record<string, Price> = Object.create(null);
      for (const channel of Object.values(channels))
        for (const [model, maker] of Object.entries(channel.models)) {
          const rates = suggested(suggestions(reference, maker, model));
          prices[model] = {
            revision: rates ? Number(reference.date.replaceAll("-", "")) : 0,
            rates
          };
        }
      return cloneJson({
        groupName: group?.name ?? "",
        enabled: group?.enabled ?? false,
        channels,
        prices,
        defaults: { ...(group?.defaults ?? {}) },
        authorization: `preview:${group?.groupIdentity}:${group?.revision}:${demo.data.value.directory.revision}`
      });
    }

    // Consumption groups policy & review/commit
    if (pathname === "/consumption/groups" && !body) {
      return cloneJson({
        revision: demo.groups.version,
        definitionRevision: demo.data.value.directory.revision,
        recommended: demo.groups.recommended.value,
        groups: demo.keyGroups,
        members: demo.groupUsers.map((u) => ({
          id: u.id,
          name: u.name,
          groupId: demo.groups.groupFor(u.id)?.id ?? "",
          agentId: customers.get(u.id),
          customer: accountType(u.id, customers) !== "other",
          keys: demo.groups.keyCount(u.id)
        }))
      });
    }

    if (
      (pathname === "/consumption/groups/review" ||
        pathname === "/consumption/groups") &&
      body
    ) {
      const expectedRev = Number(body.revision);
      const expectedDefRev = Number(body.definitionRevision);
      if (
        expectedRev !== demo.groups.version ||
        expectedDefRev !== demo.data.value.directory.revision
      ) {
        throw new WorkspaceApiError("revision_conflict");
      }
      const isCommit = pathname === "/consumption/groups";

      if (typeof body.deleteGroupId === "string") {
        const id = body.deleteGroupId;
        const prior = demo.keyGroups.find((g) => g.id === id);
        if (!prior) throw new WorkspaceApiError("group_unavailable");
        if (demo.groupUsers.some((u) => demo.groups.groupFor(u.id)?.id === id))
          throw new WorkspaceApiError("group_not_empty");
        const confirmation = confirmationToken({
          deleteGroupId: id,
          expectedRev,
          expectedDefRev
        });
        const recommended =
          demo.groups.recommended.value === id ? "" : demo.groups.recommended.value;
        if (isCommit) {
          if (body.confirmation !== confirmation)
            throw new WorkspaceApiError("revision_conflict");
          demo.groups.directory.value = demo.keyGroups.filter((g) => g.id !== id);
          demo.groups.recommended.value = recommended;
          demo.groups.keyChanged();
        }
        return {
          confirmation,
          recommended,
          bound: 0,
          boundKeys: 0,
          multipliers: [],
          priceKeys: 0,
          reconfigureKeys: 0,
          users: [],
          keys: 0,
          changes: routeChanges(prior, undefined, demo.data.value.directory),
          available: 0
        };
      }

      if (body.group && typeof body.group === "object") {
        const draft = body.group as GroupDraft;
        const reviewed = demo.groups.reviewGroup(draft);
        const proposed = {
          id: draft.id,
          name: draft.name.trim(),
          description: draft.description.trim(),
          enabled: draft.enabled,
          revision: draft.revision + 1,
          channels: draft.channels,
          defaults: draft.defaults
        };
        const available = new Set(
          Object.values(demo.choicesFor("", proposed)).flatMap((c) =>
            Object.keys(c.models)
          )
        ).size;
        const confirmation = confirmationToken({
          kind: "group",
          revision: expectedRev,
          definitionRevision: expectedDefRev,
          id: draft.id,
          defaultId: reviewed.defaultId,
          draft,
          changes: reviewed.changes
        });
        if (isCommit) {
          if (body.confirmation !== confirmation)
            throw new WorkspaceApiError("revision_conflict");
          reviewed.commit();
        }
        return cloneJson({
          confirmation,
          changes: reviewed.changes,
          ...reviewed.impact,
          recommended: reviewed.defaultId,
          available
        });
      }

      if (typeof body.userId === "string") {
        const targetUserId = body.userId;
        const targetGroupId = String(body.groupId ?? "");
        const prior = demo.groups.groupFor(targetUserId);
        const next = demo.keyGroups.find((g) => g.id === targetGroupId);
        const changes = routeChanges(prior, next, demo.data.value.directory);
        const available = new Set(
          Object.values(demo.choicesFor(targetUserId, next ?? null)).flatMap((c) =>
            Object.keys(c.models)
          )
        ).size;
        const keyCount = demo.groups.keyCount(targetUserId);
        const pricing = demo.groups.pricing(prior, next, [targetUserId]);
        const confirmation = confirmationToken({
          kind: "member",
          revision: expectedRev,
          definitionRevision: expectedDefRev,
          userId: targetUserId,
          groupId: targetGroupId,
          changes
        });
        if (isCommit) {
          if (body.confirmation !== confirmation)
            throw new WorkspaceApiError("revision_conflict");
          demo.groups.assign(
            targetUserId,
            targetGroupId,
            demo.groups.version,
            demo.data.value
          );
        }
        return cloneJson({
          confirmation,
          changes,
          bound: 1,
          boundKeys: keyCount,
          ...pricing,
          users: [targetUserId],
          keys: keyCount,
          recommended: demo.groups.recommended.value,
          available
        });
      }

      throw new WorkspaceApiError("invalid_request");
    }

    // Member enrollment
    if (pathname === "/members/groups" && !body) {
      const canGrant = role === "admin";
      return cloneJson(
        demo.keyGroups
          .filter(
            (g) => g.enabled && (canGrant || g.id === demo.groups.groupFor(userId)?.id)
          )
          .map((g) => ({
            id: g.id,
            name: g.name,
            models: new Set(
              Object.values(demo.choicesFor("", g)).flatMap((c) =>
                Object.keys(c.models)
              )
            ).size,
            channels: Object.keys(g.channels).length,
            recommended: g.id === demo.groups.recommended.value,
            authorization: "preview"
          }))
      );
    }

    if (pathname === "/members" && body) {
      const newUserId = String(body.userId ?? "");
      const displayName = String(body.displayName ?? "");
      const groupId = body.groupId ? String(body.groupId) : "";
      const agent = String(body.agentId ?? "");
      if (agent && (role !== "admin" || !previewAgents.get(agent)?.enabled))
        throw new WorkspaceApiError("agent_unavailable", 409);
      const result = await previewCreate(newUserId, displayName);
      if (agent) customers.set(newUserId, agent);
      demo.groups.addMember(newUserId, displayName);
      if (groupId) {
        demo.groups.assign(newUserId, groupId, demo.groups.version, demo.data.value);
      }
      return cloneJson({
        ...result,
        ...(groupId ? { groupId } : {})
      });
    }

    // Usage
    if (pathname === "/supply/model-reference" && !body)
      return JSON.parse((await import("../reference/models.catalog?raw")).default);
    if (
      ["/usage/storage", "/usage/history", "/usage/statistics"].includes(pathname) &&
      !body
    ) {
      return cloneJson(
        usagePreview(
          pathname,
          new URLSearchParams(queryString),
          userId,
          role === "admin",
          role === "admin" || role === "viewer",
          demo.data.value.models.map((m) => m.id),
          demo.records.value,
          customers
        )
      );
    }
    if (pathname === "/usage" && !body) {
      const params = new URLSearchParams(queryString ?? "");
      const isAdmin = role === "admin";
      const canObserve = isAdmin || role === "viewer";
      const models = demo.data.value.models.map((m) => m.id);
      return cloneJson(
        previewUsage(params, isAdmin, models, demo.records.value, userId, canObserve)
      );
    }

    // Supply managed view
    if (pathname === "/supply" && !body) {
      return cloneJson(demo.managed());
    }

    // Supply definitions
    if (pathname === "/supply/definitions" && !body) {
      return cloneJson(demo.data.value.directory);
    }

    if (pathname === "/supply/definitions/channels/review" && body) {
      return {
        groups: [],
        added: [],
        members: 0,
        keys: 0,
        confirmation: ""
      };
    }

    if (
      (pathname === "/supply/definitions/model-providers" ||
        pathname === "/supply/definitions/models" ||
        pathname === "/supply/definitions/channels") &&
      body
    ) {
      const kind = pathname.endsWith("/model-providers")
        ? "modelProviders"
        : pathname.endsWith("/models")
          ? "actualModels"
          : "apiProviders";
      const id = String(body.id ?? "");
      const rev = Number(body.revision);
      if (kind === "actualModels" && body.operation === "delete") {
        const data = demo.data.value;
        const d = data.directory;
        if (rev !== d.revision || !Object.hasOwn(d.actualModels, id))
          throw new WorkspaceApiError("revision_conflict");
        if (
          Object.values(d.apiProviders).some((c) => Object.hasOwn(c.modelMapping, id))
        )
          throw new WorkspaceApiError("model_in_channel");
        if (
          Object.values(d.desktopMappings ?? {}).some((m) =>
            Object.values(m.models).includes(id)
          )
        )
          throw new WorkspaceApiError("model_in_desktop");
        const actualModels = { ...d.actualModels };
        delete actualModels[id];
        const defaultModel = data.defaultModel === id ? "" : data.defaultModel;
        const directory = { ...d, actualModels, defaultModel, revision: rev + 1 };
        demo.data.value = {
          ...data,
          directory,
          defaultModel,
          models: data.models.filter((m) => m.id !== id)
        };
        return cloneJson(directory);
      }
      const values = { ...body };
      delete values.operation;
      delete values.id;
      delete values.revision;
      delete values.confirmation;
      return cloneJson(demo.define(kind, id, values, rev, !!values.codingOnly));
    }

    if (pathname.startsWith("/supply/definitions/desktop/") && body) {
      const maker = decodeURIComponent(
        pathname.slice("/supply/definitions/desktop/".length)
      );
      const directory = demo.data.value.directory;
      const rev = Number(body.revision);
      if (rev !== directory.revision) throw new WorkspaceApiError("revision_conflict");
      const models = (body.models ?? {}) as Record<string, string>;
      const desktopMappings = { ...directory.desktopMappings };
      if (Object.keys(models).length) {
        desktopMappings[maker] = { enabled: !!body.enabled, models };
      } else {
        delete desktopMappings[maker];
      }
      const next = directorySchema.parse({
        ...directory,
        desktopMappings,
        schemaVersion: 2,
        revision: directory.revision + 1
      });
      demo.desktop(next);
      return cloneJson(next);
    }

    // Supply approvals
    if (pathname === "/supply/approvals" || pathname === "/supply/approvals/remove") {
      return cloneJson(demo.consumer(userId, pathname, body));
    }

    // Supply channels & references
    if (pathname === "/supply/channels" && body) {
      return cloneJson(demo.modify({ action: "channel" }, body));
    }

    if (pathname === "/supply/channels/reference" && body) {
      const host = demo.managed().hostKey;
      const local = String(body.id ?? "");
      const defId = String(body.definitionId ?? "");
      const def = demo.data.value.directory.apiProviders[defId];
      const endpoint = String(body.endpoint ?? def?.endpoint ?? "");
      return cloneJson(demo.useDefinition(host, local, defId, endpoint, {}));
    }

    const removeChannel = pathname.match(/^\/supply\/channels\/([^/]+)\/remove$/);
    if (removeChannel && body)
      return cloneJson(
        demo.modify(
          { action: "remove-channel", id: decodeURIComponent(removeChannel[1]) },
          body
        )
      );
    const channelOp = pathname.match(/^\/supply\/channels\/([^/]+)\/(link|adopt)$/);
    if (channelOp && body) {
      const host = demo.managed().hostKey;
      const local = decodeURIComponent(channelOp[1]);
      const defId = String(body.definitionId ?? "");
      const def = demo.data.value.directory.apiProviders[defId];
      const prior = demo.data.value.channels.find(
        (c) => c.host === host && c.id === local
      );
      const endpoint = String(body.endpoint ?? def?.endpoint ?? prior?.endpoint ?? "");
      const updates = (body.modelsByProvider ?? {}) as Record<string, string[]>;
      return cloneJson(demo.useDefinition(host, local, defId, endpoint, updates));
    }

    // Supply instances
    if (pathname === "/supply/instances" && body) {
      return cloneJson(demo.modify({ action: "create" }, body));
    }

    const instanceOp = pathname.match(
      /^\/supply\/instances\/([^/]+)\/(configure|enable|disable|retire|verify)$/
    );
    if (instanceOp && body) {
      const id = decodeURIComponent(instanceOp[1]);
      const action = instanceOp[2] as Action;
      const quotaOnly =
        action === "configure" &&
        !!body.quota &&
        !body.maxParallel &&
        !body.models &&
        !Object.hasOwn(body, "usageType");
      return cloneJson(demo.modify({ action, id, quotaOnly }, body));
    }

    // Magpie discovery
    if (pathname === "/supply/magpie/discover" && body) {
      return cloneJson(demo.discoverMagpie(String(body.gatewayUrl ?? "")));
    }

    // Cooldowns observe & apply
    if (
      (pathname === "/supply/cooldowns/observe" || pathname === "/supply/cooldowns") &&
      body
    ) {
      const host = String(body.hostKey ?? "");
      const id = String(body.providerId ?? "");
      const row = demo.data.value.instances.find((p) => p.host === host && p.id === id);
      const n = row && !row.disabled ? row.count : 0;
      if (pathname === "/supply/cooldowns") {
        const until = body.cooldownUntil as number | null | undefined;
        if (until !== undefined && row && n) {
          row.cooldownUntil = until ?? undefined;
          if (row.quota) row.quota.automatic = 0;
        }
        return {
          matched: n,
          applied: n,
          unchanged: 0,
          failed: 0,
          unconfirmed: 0,
          complete: true
        };
      }
      const active =
        row?.cooldownUntil && row.cooldownUntil > Date.now() ? row.cooldownUntil : null;
      const isManager = role === "admin";
      const summary = isManager ? demo.quotaDemo(host, id) : undefined;
      const automatic = row?.quota?.automatic ?? 0;
      const deadline =
        active ??
        (automatic && row?.quota ? Date.now() + row.quota.until - row.quota.now : null);
      return cloneJson({
        matched: n,
        protection: summary,
        cooling: active ? n : automatic,
        earliest: deadline,
        latest: deadline,
        observedAt: Date.now(),
        complete: true,
        selection: "demo"
      });
    }

    throw new Error(`Unhandled preview API route: ${body ? "POST" : "GET"} ${suffix}`);
  };
}
