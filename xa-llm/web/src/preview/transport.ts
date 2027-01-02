import type { Management } from "../shared/invitations";
import { enrollmentPreview } from "./enrollments";
import { can } from "@/access-policy";
import { fixedGrants, routeChanges, type GroupDraft } from "../consumption/groups";
import { llmIdentity } from "../identity";
import { previewAgents } from "../preview";
import { demoDirectory } from "@/demo-directory";
import { customerPreview, agentPreview, accountType } from "./customers";
import { WorkspaceApiError, type WorkspaceTransport } from "../shared/api";
import { directorySchema } from "../supply/definitions";
import type { Endpoints } from "../supply/definitions";
import { modelIds, mappings } from "../shared/protocols";
import type { Action } from "../supply/managed";
import { usagePreview } from "./usageHistory";
import { previewUsage } from "../usage/preview";
import type { Demo } from "./data";
import { previewPrice, previewReference, planLibrary, exportLibrary } from "./library";
import { libraryPath } from "../reference/library";
import schema from "../reference/model-library.schema.json";
import { consumptionRate, componentAmount, trim, type Price } from "../shared/pricing";
import { createGroupPolicy, memberAccess } from "./groupPolicy";
import { simulationSchema } from "./meter";
import type { Diagnostics } from "../chat/source";
import type { PersonalKey } from "../consumption/keys";

export const groupActions = {
  confirm: "/consumption/confirm",
  simulate: "/consumption/simulate",
  reserve: "/usage/videos/reservation-preview",
  restore: (id: string) => "/keys/" + id + "/restore"
};
function cloneJson<T>(value: T): T {
  return value === undefined ? value : JSON.parse(JSON.stringify(value));
}

// The Mock stores editable page state. Send the same native route map as a Runtime.
export function supplyWire(
  view: ReturnType<Demo["managed"]> | Demo["data"]["value"]["directory"]
) {
  const apiProviders = Object.fromEntries(
    Object.entries(view.apiProviders).map(([id, channel]) => {
      const {
        protocols,
        endpoint,
        addressMode,
        authentication,
        modelMapping,
        ...fields
      } = channel;
      const protocol =
        "protocol" in fields
          ? fields.protocol
          : endpoint?.endsWith("/responses")
            ? "openai_responses"
            : endpoint?.endsWith("/generations/tasks")
              ? "seedance"
              : "anthropic_messages";
      if ("protocol" in fields) delete fields.protocol;
      return [
        id,
        {
          ...fields,
          protocols: protocols ?? {
            [protocol ?? "anthropic_messages"]: {
              addressMode: addressMode ?? "fixed",
              endpoint,
              authentication,
              modelMapping
            }
          }
        }
      ];
    })
  );
  return cloneJson({ ...view, apiProviders });
}

function confirmationToken(payload: unknown): string {
  return "preview:" + JSON.stringify(payload);
}

export function createPreviewTransport(demo: Demo): WorkspaceTransport {
  const { customers } = demo;
  const enrollments = enrollmentPreview(demo);
  const policy = createGroupPolicy(demo);
  const simulated = new Set<string>();
  const invites = new Map<string, Management["invitation"]>();
  const execute: WorkspaceTransport = async (
    _base,
    signal,
    suffix,
    body,
    caller,
    keyId
  ) => {
    if (signal.aborted) throw new WorkspaceApiError("expired");
    const current = llmIdentity.current.value;
    const [pathname, queryString] = suffix.split("?", 2);
    const actor = caller ?? current;
    if (current && caller && current.userId !== caller.userId)
      throw new WorkspaceApiError("expired", 403);
    if (pathname === "/enrollments/availability" && !body) return { enabled: true };
    if (pathname.startsWith("/enrollments/"))
      return enrollments.apply(pathname, body, actor);
    if (!actor) throw new WorkspaceApiError("unauthorized", 401);
    const login = demoDirectory()
      .snapshot()
      .users.find((u) => u.userId === actor.userId);
    if (!login?.enabled) throw new WorkspaceApiError("unauthorized", 401);
    const subject = demoDirectory().resolveCaller(actor, "chat");
    const userId = subject.userId;
    const manager = can(subject, "projects.manage"),
      agent = can(subject, "chat.customers.view");
    if (pathname === "/invitations" || pathname.startsWith("/invitations/")) {
      if (!manager && !can(subject, "customers.create"))
        throw new WorkspaceApiError("access_denied", 403);
      const source = manager ? "direct" : userId;
      const options = demo.keyGroups
        .filter(
          (g) =>
            g.enabled &&
            (manager ? !g.chargeCredits : demo.offers.get(userId)?.[g.groupIdentity])
        )
        .map((g) => ({
          id: g.id,
          name: g.name,
          authorization: g.groupIdentity,
          models: [
            ...new Set(
              Object.values(demo.choicesFor("", g)).flatMap((c) =>
                Object.keys(c.models)
              )
            )
          ],
          playground: true,
          freePlayground: !g.chargeCredits,
          chargeCredits: !!g.chargeCredits
        }));
      let link = invites.get(source);
      if (body) {
        const revision = link?.revision ?? 0;
        if (body.revision !== revision)
          throw new WorkspaceApiError("invitation_changed", 409);
        const token = () =>
          crypto.randomUUID().replaceAll("-", "") + crypto.randomUUID().slice(0, 11);
        if (pathname === "/invitations") {
          const group = options.find(
            (o) => o.id === body.group && o.authorization === body.authorization
          );
          if (!group) throw new WorkspaceApiError("invitation_changed", 409);
          link = {
            revision: revision + 1,
            token: link?.token ?? token(),
            enabled: link?.enabled ?? true,
            group: group.id,
            giftPoints: manager ? "0" : String(body.giftPoints),
            budgetPoints: body.budgetPoints == null ? null : String(body.budgetPoints),
            maxEnrollments:
              body.maxEnrollments == null ? null : Number(body.maxEnrollments),
            enrolled: 0,
            grantedPoints: "0",
            status: "ready"
          };
        } else if (link) {
          link = {
            ...link,
            revision: revision + 1,
            ...(pathname.endsWith("rotate")
              ? { token: token() }
              : { enabled: !!body.enabled })
          };
        }
        if (link) {
          link.status = link.enabled ? "ready" : "paused";
          invites.set(source, link);
        }
      }
      return {
        direct: manager,
        availablePoints: manager ? null : "100",
        configured: true,
        reconciling: false,
        options,
        invitation: link
      };
    }
    const runtimeView = can(subject, "runtime.view");
    if (
      !manager &&
      (pathname === "/usage/storage" ||
        new URLSearchParams(queryString).get("scope") === "global")
    )
      throw new WorkspaceApiError("access_denied", 403);
    if (pathname.startsWith("/customers") && !body && (agent || manager))
      return customerPreview(
        demo,
        customers,
        manager ? "" : userId,
        pathname,
        new URLSearchParams(queryString)
      );
    if (agent) throw new WorkspaceApiError("usage_access_denied", 403);
    if (pathname === "/agents" || pathname.startsWith("/agents/")) {
      if (!manager) throw new WorkspaceApiError("usage_access_denied", 403);
      if (pathname.endsWith("/offers"))
        return enrollments.policy(pathname.split("/")[2], body);
      if (!body && pathname === "/agents/statistics" && queryString === "period=month")
        return Object.fromEntries(
          agentPreview(demo, customers, true).map((a) => [
            a.userId,
            "month" in a ? a.month : undefined
          ])
        );
      if (body || pathname !== "/agents" || queryString)
        throw new WorkspaceApiError("invalid_request", 400);
      return agentPreview(demo, customers);
    }

    if (!can(subject, "chat.use")) throw new WorkspaceApiError("access_denied", 403);
    if (
      (pathname.startsWith("/supply") || pathname.startsWith("/consumption/groups")) &&
      !manager &&
      !(
        (runtimeView || can(subject, "projects.observe")) &&
        pathname === "/supply/cooldowns/observe"
      )
    )
      throw new WorkspaceApiError("access_denied", 403);
    if (pathname.startsWith("/members") && !can(subject, "chat.members.create"))
      throw new WorkspaceApiError("access_denied", 403);
    // Consumption keys
    if (pathname === "/keys" || pathname.startsWith("/keys/")) {
      if (body?.assignments && body.authorization !== demo.authorization(userId))
        throw new WorkspaceApiError("revision_conflict", 409);
      return cloneJson(demo.consumer(userId, pathname, body));
    }

    if (demo.fixedGroups) {
      if (pathname === "/consumption" && !body)
        return cloneJson(await memberAccess(demo, userId));
      if (pathname === groupActions.confirm && body) {
        demo.groups.confirm(
          userId,
          String(body.groupIdentity),
          String(body.maker),
          Number(body.revision)
        );
        return { saved: true };
      }
      if (pathname === groupActions.simulate && body) {
        const request = simulationSchema.parse(body);
        const id = userId + "/" + request.requestId;
        if (simulated.has(id)) throw new WorkspaceApiError("revision_conflict", 409);
        if (simulated.size >= 1000) simulated.delete(simulated.values().next().value!);
        simulated.add(id);
        const trace: Diagnostics = {};
        try {
          await demo
            .source(userId, manager, runtimeView, manager, request)
            .stream(
              request.model,
              [],
              signal,
              trace,
              () => {},
              undefined,
              request.keyId,
              request.channel
            );
        } catch (e) {
          if (trace.status !== 504) throw e;
        }
        return { status: trace.status };
      }
    }
    // Personal consumption access
    if (pathname === "/consumption" && !body) {
      const group = demo.groups.groupFor(userId);
      const channels = demo.choicesFor(userId);
      const reference = await previewReference();
      const prices: Record<string, Price> = Object.create(null);
      for (const channel of Object.values(channels))
        for (const [model, maker] of Object.entries(channel.models)) {
          if (channel.modelsByProtocol?.seedance?.includes(model)) continue;
          prices[model] = previewPrice(reference, maker, model);
        }
      return cloneJson({
        groupName: group?.name ?? "",
        enabled: group?.enabled ?? false,
        channels,
        prices,
        defaults: { ...(group?.defaults ?? {}) },
        authorization: demo.authorization(userId)
      });
    }

    // Consumption groups policy & review/commit
    const eligibility = (id: string) => {
      const { users } = demoDirectory().snapshot();
      const u = users.find((v) => v.userId === id);
      if (!u) return "eligible";
      if (
        !(u.allProjects || u.projectIds.includes("chat")) ||
        !u.effectivePermissions?.includes("chat.use")
      )
        return "no_project";
      return u.enabled ? "eligible" : "disabled";
    };
    if (pathname === "/consumption/groups/options" && !body) {
      const all = queryString === "includeDisabled=true";
      const counts: Record<string, number> = Object.create(null);
      if (all)
        for (const u of demo.groupUsers) {
          for (const { id } of demo.groups.groupsFor(u.id))
            counts[id] = (counts[id] ?? 0) + 1;
        }
      return cloneJson({
        revision: demo.groups.version,
        definitionRevision: demo.data.value.directory.revision,
        recommended: demo.groups.recommended.value,
        groups: demo.keyGroups
          .filter((g) => all || g.enabled)
          .map(({ routes, multiplier, ...g }) =>
            routes
              ? {
                  ...g,
                  channels: fixedGrants(routes, multiplier!, demo.data.value.directory)
                }
              : g
          ),
        counts
      });
    }
    if (
      demo.fixedGroups &&
      (pathname === "/consumption/groups" || pathname === "/consumption/groups/review")
    )
      return cloneJson(
        await policy(userId, eligibility, pathname.endsWith("/review"), body)
      );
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
          agentId: customers.get(u.id) || undefined,
          customer: accountType(u.id, customers) !== "other",
          eligibility: eligibility(u.id),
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
        if (targetGroupId && eligibility(targetUserId) !== "eligible")
          throw new WorkspaceApiError("group_denied", 403);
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
      const canGrant = manager;
      return cloneJson(
        demo.keyGroups
          .filter(
            (g) =>
              g.enabled &&
              (canGrant ||
                demo.groups.groupsFor(userId).some((item) => item.id === g.id))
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
      if (agent && (!manager || !previewAgents().get(agent)?.enabled))
        throw new WorkspaceApiError("agent_unavailable", 409);
      if (
        groupId &&
        ((!manager && !demo.groups.groupsFor(userId).some((g) => g.id === groupId)) ||
          !demo.keyGroups.some((g) => g.id === groupId && g.enabled))
      )
        throw new WorkspaceApiError("group_denied", 403);
      const result = await demoDirectory().enroll(newUserId, displayName);
      customers.set(newUserId, agent);
      demo.groups.addMember(newUserId, displayName);
      if (groupId) {
        demo.groups.assign(newUserId, groupId, demo.groups.version, demo.data.value);
      }
      return cloneJson({
        ...result,
        ...(groupId ? { groupId } : {})
      });
    }

    const videoModel = "doubao-seedance-2-0-fast-260128";
    if (pathname === "/usage/videos/prices" && !body && manager) {
      return {
        version: "preview",
        definitionRevision: demo.data.value.directory.revision,
        channels: {
          video: {
            [videoModel]: {
              upstreamModel: videoModel,
              standard: { base: "37", reference: "22" },
              draft: false
            }
          }
        }
      };
    }
    const hold = demo.fixedGroups && pathname === groupActions.reserve;
    if ((pathname === "/usage/videos/quote" || hold) && body) {
      const key = (demo.consumer(userId, "/keys") as PersonalKey[]).find(
        (k) => k.keyId === keyId
      );
      const group = demo.groups.groupFor(userId, key?.groupIdentity);
      if (
        !group?.channels.video?.videoEnabled ||
        !demo
          .choicesFor(userId, group)
          .video?.modelsByProtocol?.seedance?.includes(videoModel) ||
        key?.assignments.ByteDance !== "video" ||
        key.enabled === false ||
        key.expired
      )
        throw new WorkspaceApiError("key_required", 403);
      if (
        body.model !== videoModel ||
        body.duration !== 4 ||
        body.ratio !== "16:9" ||
        body.resolution !== "480p" ||
        (body.content as { type: string }[])[0].type !== "text" ||
        (!demo.fixedGroups && group.chargeCredits)
      )
        throw new WorkspaceApiError("video_price_unavailable", 503);
      const reservedPoints = group.chargeCredits
        ? componentAmount(
            consumptionRate("37", group.channels.video.multiplier),
            40595
          )!
        : "0";
      const version = demo.fixedGroups ? demo.authorization(userId) : "preview";
      if (hold) {
        if (body.version !== version || reservedPoints === "0")
          throw new WorkspaceApiError("revision_conflict", 409);
        demo.meter.reserveVideo(userId, key, reservedPoints, signal);
      }
      return {
        version,
        upstreamModel: videoModel,
        currency: "CNY",
        resolution: "480p",
        ratio: "16:9",
        videoInput: false,
        draft: false,
        inputSecondsLimit: 0,
        outputSecondsLimit: 4,
        automaticDuration: false,
        pixels: 428544,
        minimumTokens: 0,
        estimatedTokens: 40595,
        unitPricePoints: "37",
        groupName: group.name,
        multiplier: group.channels.video.multiplier,
        groupIdentity: group.groupIdentity,
        mode:
          trim(group.channels.video.multiplier) === "0"
            ? "free"
            : group.chargeCredits
              ? "paid"
              : "observation_only",
        reservedPoints
      };
    }
    if (
      (pathname === "/usage/videos" ||
        pathname.match(/^\/usage\/videos\/cgt-[a-f0-9]{32}$/)) &&
      !body
    ) {
      const query = new URLSearchParams(queryString);
      const global = query.get("scope") === "global";
      const model = "doubao-seedance-2-0-fast-260128";
      const demoKeys = demo.consumer(userId, "/keys") as PersonalKey[];
      const candidates = demoKeys.filter(
        (k) =>
          demo.choicesFor(userId, demo.groups.groupFor(userId, k.groupIdentity))[
            k.assignments.ByteDance
          ]?.models[model] === "ByteDance"
      );
      const items = candidates
        .map((key, index) => ({
          id: "cgt-" + key.keyId.replaceAll("-", ""),
          keyId: key.keyId,
          model,
          channel: key.assignments.ByteDance,
          status: "succeeded",
          submittedAt: Date.now() - (90 + index) * 1000,
          createdAt: Math.floor(Date.now() / 1000) - 90 - index,
          updatedAt: Math.floor(Date.now() / 1000) - 30 - index,
          billing: "legacy",
          lateEvidence: false,
          deleted: false,
          completionTokens: 50638,
          totalTokens: 50638,
          details: {
            duration: 4,
            resolution: "480p",
            ratio: "16:9",
            generate_audio: false
          },
          ...(global
            ? { userId, host: demo.managed().hostKey, instance: "video-01" }
            : {})
        }))
        .filter((row) =>
          [
            ["model", model],
            ["status", row.status],
            ["billing", row.billing],
            ["key", row.keyId],
            ["host", row.host],
            ["instance", row.instance]
          ].every(([name, v]) => !query.has(name!) || query.get(name!) === v)
        );
      if (pathname !== "/usage/videos")
        return items.find((r) => pathname.endsWith("/" + r.id));
      return {
        canWaive: false,
        total: items.length,
        items: items.slice(
          ((Number(query.get("page")) || 1) - 1) * 25,
          (Number(query.get("page")) || 1) * 25
        )
      };
    }
    if (pathname.startsWith("/usage/videos/") && pathname.endsWith("/media") && !body)
      return {};
    if (pathname === "/credits" && !body) {
      const group = demo.groups.groupFor(userId);
      return {
        balance: demo.fixedGroups
          ? demo.meter.balance(userId)
          : {
              currency: "POINTS",
              availablePoints: "0",
              settledPoints: "0",
              pendingPoints: "0",
              reservedPoints: "0",
              reconciling: false
            },
        chargeCredits: demo.fixedGroups
          ? demo.groups.groupsFor(userId).some((g) => g.enabled && g.chargeCredits)
          : !!group?.chargeCredits,
        maxConcurrentCalls: group?.userConcurrency ?? 4,
        activeCalls: 0,
        settlementStatus: "ready"
      };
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
          manager,
          runtimeView,
          demo.data.value.models.map((m) => m.id),
          demo.records.value,
          customers,
          demo.fixedGroups
        )
      );
    }
    if (pathname === "/usage" && !body) {
      const params = new URLSearchParams(queryString ?? "");
      const isAdmin = manager;
      const canObserve = runtimeView;
      const models = demo.data.value.models.map((m) => m.id);
      return cloneJson(
        previewUsage(params, isAdmin, models, demo.records.value, userId, canObserve)
      );
    }

    // Supply managed view
    if (pathname === "/supply" && !body) {
      return cloneJson(demo.managed());
    }

    const library = "/supply" + libraryPath;
    if (pathname === library && !body)
      return cloneJson(exportLibrary(demo.data.value.directory));
    if (pathname === library + "/schema" && !body) return cloneJson(schema);
    if ((pathname === library + "/review" || pathname === library + "/apply") && body) {
      const { revision, profileRevision, document } = body;
      const { next, changes } = planLibrary(demo.data.value, body);
      const confirmation = confirmationToken({ revision, profileRevision, document });
      if (pathname.endsWith("/review"))
        return { revision, profileRevision, changes, confirmation };
      if (confirmation !== body.confirmation)
        throw new WorkspaceApiError("revision_conflict", 409);
      demo.data.value = next;
      return cloneJson(next.directory);
    }

    // Supply definitions
    if (pathname === "/supply/definitions" && !body) {
      return cloneJson(demo.data.value.directory);
    }

    if (pathname === "/supply/definitions/channels/review" && body) {
      const id = String(body.id);
      const prev = demo.data.value.directory.apiProviders[id];
      const known = mappings(prev);
      const pairs = mappings(body as Parameters<typeof mappings>[0]).filter(
        (row) => !known.some((m) => m.id === row.id && m.protocol === row.protocol)
      );
      const added = [...new Set(pairs.map((m) => m.id))];
      const addedByProtocol: Record<string, string[]> = {};
      for (const row of pairs) (addedByProtocol[row.protocol] ??= []).push(row.id);
      const groups = demo.keyGroups.filter((g) => {
        if (g.routes)
          return pairs.some(({ protocol, id: model }) => {
            const route =
              g.routes?.[
                demo.data.value.directory.actualModels[model]?.modelProvider ?? ""
              ];
            return (
              route?.channel === id &&
              (route.scope === "all" || route.models.includes(model)) &&
              (protocol !== "seedance" || route.videoEnabled)
            );
          });
        const grant = g.channels[id];
        return (
          grant &&
          pairs.some(
            (row) =>
              (row.protocol !== "seedance" || grant.videoEnabled) &&
              (grant.scope === "all" || grant.models.includes(row.id))
          )
        );
      });
      const members = demo.groupUsers.filter((u) =>
        groups.some((g) => demo.groups.groupFor(u.id, g.groupIdentity))
      );
      return {
        groups: groups.map((g) => g.name),
        added,
        addedByProtocol,
        members: members.length,
        keys: members.reduce(
          (n, u) =>
            n +
            demo.groups
              .groupsFor(u.id)
              .filter((g) => groups.includes(g))
              .reduce(
                (s, g) => s + demo.groups.keysFor(u.id, g.groupIdentity).length,
                0
              ),
          0
        ),
        confirmation: "",
        upgradeHosts: [],
        reviewHosts: []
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
        if (Object.values(d.apiProviders).some((c) => modelIds(c).includes(id)))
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
      return cloneJson(demo.define(kind, id, values, rev));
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
      if (
        !def ||
        body.revision !== demo.managed().revision ||
        body.definitionRevision !== def.definitionRevision
      )
        throw new WorkspaceApiError("revision_conflict");
      if (Object.hasOwn(demo.managed().apiProviders, local))
        throw new WorkspaceApiError("duplicate");
      return cloneJson(
        demo.useDefinition(
          host,
          local,
          defId,
          (body.endpoints as Endpoints) ?? endpoint,
          {}
        )
      );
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
      if (
        !def ||
        !prior ||
        body.revision !== demo.managed().revision ||
        body.definitionRevision !== def.definitionRevision ||
        (channelOp[2] === "adopt" &&
          prior.definitionRevision !== body.currentDefinitionRevision)
      )
        throw new WorkspaceApiError("revision_conflict");
      return cloneJson(
        demo.useDefinition(
          host,
          local,
          defId,
          (body.endpoints as Endpoints) ?? endpoint,
          updates
        )
      );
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
      const isManager = manager;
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
  return async (...args) => {
    const result = await execute(...args);
    if (
      result &&
      typeof result === "object" &&
      "apiProviders" in result &&
      ("actualModels" in result || ("providers" in result && "available" in result))
    )
      return supplyWire(result as Parameters<typeof supplyWire>[0]);
    return result;
  };
}
