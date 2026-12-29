import type { TaskCaller } from "@/task-caller";
import { previewAgents } from "../preview";
import { demoDirectory } from "@/demo-directory";
import { WorkspaceApiError } from "../shared/api";
import type { Demo } from "./data";

type Grant = { id: string; name: string; models: number; revision: string };
type Pending = {
  userId: string;
  displayName: string;
  existing: boolean;
  secret: string;
  expiresAt: number;
  agentId?: string;
  offer?: Grant;
  activated?: boolean;
  busy?: boolean;
};
function invalid(status = 409): never {
  throw new WorkspaceApiError(status === 404 ? "18024" : "18025", status);
}
const random = () => crypto.randomUUID().replaceAll("-", "");
export function enrollmentPreview(demo: Demo) {
  const pending = new Map<string, Pending>();
  function checkExisting(id: string) {
    if (demo.customers.has(id)) throw new WorkspaceApiError("18028", 409);
    if (demo.groups.groupFor(id) || demo.groups.keyCount(id))
      throw new WorkspaceApiError("18030", 409);
    if (demo.records.value.some((c) => c.userId === id))
      throw new WorkspaceApiError("18029", 409);
  }
  const revisionFor = (g: Demo["keyGroups"][number]) =>
    JSON.stringify([g.groupIdentity, g.revision, demo.choicesFor("", g)]);
  function policy(
    agent: string,
    edit?: Record<string, unknown>
  ): { revision: string; groups: { id: string; name: string; selected: boolean }[] } {
    if (!previewAgents().get(agent)?.canEnroll || !previewAgents().get(agent)?.enabled)
      invalid(403);
    const grants = demo.offers.get(agent) ?? {};
    const groups = demo.keyGroups.filter((g) => g.enabled);
    const version = () =>
      JSON.stringify([agent, grants, groups.map(revisionFor).sort()]);
    if (edit) {
      if (
        edit.revision !== version() ||
        !Array.isArray(edit.groups) ||
        new Set(edit.groups).size !== edit.groups.length
      )
        invalid();
      const selected: Record<string, string> = {};
      for (const id of edit.groups) {
        const g = groups.find((g) => g.id === id);
        if (!g) invalid();
        selected[g.groupIdentity] = grants[g.groupIdentity] ?? random();
      }
      demo.offers.set(agent, selected);
      return policy(agent);
    }
    return {
      revision: version(),
      groups: groups.map((g) => ({
        id: g.id,
        name: g.name,
        selected: !!grants[g.groupIdentity]
      }))
    };
  }
  function offers(agent: string): Grant[] {
    const grants = policy(agent).groups;
    const ids = demo.offers.get(agent) ?? {};
    return [
      { id: "", name: "暂不分组", revision: agent + "-none", models: 0 },
      ...demo.keyGroups
        .filter((g) => grants.some((v) => v.id === g.id && v.selected))
        .map((g) => ({
          id: g.id,
          name: g.name,
          models: new Set(
            Object.values(demo.choicesFor("", g)).flatMap((c) => Object.keys(c.models))
          ).size,
          revision: ids[g.groupIdentity] + "-" + revisionFor(g)
        }))
    ];
  }
  async function apply(
    path: string,
    body: Record<string, unknown> = {},
    actor?: TaskCaller
  ) {
    const action = path.split("/").at(-1);
    if (actor) {
      const account = demoDirectory()
        .snapshot()
        .users.find((u) => u.userId === actor.userId);
      if (!account?.enabled) invalid(401);
      demoDirectory().resolveCaller(actor);
    }
    if (action === "offers" || action === "confirm") {
      if (!actor) invalid(403);
      demoDirectory().resolveCaller(actor, "chat", "customers.create");
      if (action === "offers") return offers(actor.userId);
    }
    for (const [code, p] of pending)
      if (p.expiresAt <= Date.now()) pending.delete(code);
    if (action === "request") {
      if (
        typeof body.userId !== "string" ||
        !/^[1-9a-z][a-z0-9]{3,8}$/.test(body.userId) ||
        typeof body.displayName !== "string" ||
        !body.displayName.trim() ||
        body.displayName.length > 80 ||
        Object.keys(body).some((k) => !["userId", "displayName"].includes(k))
      )
        invalid(400);
      if (actor) {
        if (actor.userId !== body.userId) invalid(403);
        demoDirectory().checkJoin(actor.userId);
        checkExisting(actor.userId);
      }
      const code = random().slice(0, 12),
        secret = random() + random().slice(0, 11),
        expiresAt = Date.now() + 900000;
      pending.set(code, {
        secret,
        userId: String(body.userId),
        displayName: String(body.displayName),
        expiresAt,
        existing: !!actor
      });
      return { code, secret, expiresAt };
    }
    const p = pending.get(String(body.code));
    if (!p) invalid(404);
    if (action === "confirm" && actor) {
      if (Object.keys(body).some((k) => !["code", "offer", "revision"].includes(k)))
        invalid(400);
      if (p.agentId || p.userId === actor.userId) invalid();
      const offer = offers(actor.userId).find(
        (o) => o.id === body.offer && o.revision === body.revision
      );
      if (!offer) invalid();
      if (p.existing) {
        try {
          demoDirectory().checkJoin(p.userId);
          checkExisting(p.userId);
        } catch {
          invalid();
        }
      }
      p.agentId = actor.userId;
      p.offer = offer;
      return;
    }
    if (Object.keys(body).some((k) => !["code", "secret", "revision"].includes(k)))
      invalid(400);
    if (
      p.secret !== body.secret ||
      p.existing !== !!actor ||
      (actor && actor.userId !== p.userId)
    )
      invalid(404);
    if (
      !p.activated &&
      p.agentId &&
      !offers(p.agentId).some((o) => o.revision === p.offer?.revision)
    )
      invalid();
    if (action === "status")
      return {
        state: p.activated ? "activated" : p.agentId ? "approved" : "pending",
        agentId: p.agentId,
        offer: p.offer
      };
    if (actor && action === "claim" && !p.activated) checkExisting(actor.userId);
    if (
      action !== "claim" ||
      !p.offer ||
      !p.agentId ||
      p.activated ||
      p.busy ||
      p.offer.revision !== body.revision ||
      demo.customers.has(p.userId) ||
      !!demo.groups.groupFor(p.userId) ||
      demo.groups.keyCount(p.userId) > 0
    )
      invalid();
    p.busy = true;
    try {
      if (actor) demoDirectory().join(p.userId);
      const key = actor
        ? undefined
        : await demoDirectory().enroll(p.userId, p.displayName);
      demo.groups.addMember(p.userId, p.displayName);
      demo.groups.assign(p.userId, p.offer.id, demo.groups.version, demo.data.value);
      demo.customers.set(p.userId, p.agentId);
      p.activated = true;
      return { userId: p.userId, accessKey: key?.accessKey };
    } finally {
      p.busy = false;
    }
  }
  return { policy, apply };
}
