<script setup lang="ts">
import { reactive, computed, inject, onBeforeUnmount, onMounted, ref } from "vue";
import { onBeforeRouteLeave, useRouter } from "vue-router";
import { ElDrawer } from "element-plus";
import { protection, protectionChange, statuses, amount, date } from "./protection";
import { Plus, Refresh } from "@element-plus/icons-vue";
import { chatSessionKey } from "../chat/session";
import { pagePaths } from "../pages";
import CopyValue from "../shared/CopyValue.vue";
import PriceTable from "../shared/PriceTable.vue";
import { multiplierLabel } from "../shared/pricing";
import "../shared/consumer-panel.css";
import { z } from "zod";
import { WorkspaceApiError } from "../shared/api";
import { useJourney } from "../shared/journey";
import { label as identityLabel } from "../supply/onboarding";
import {
  clients,
  destinationFor,
  guideLocation,
  assigned,
  canExtend,
  protocolFor,
  matchingChannels,
  coversRequest,
  supports,
  protocolLabel,
  requestedModels,
  type ConnectionIntent
} from "./access";
import {
  groupModelsList,
  groupOffers,
  pendingMaker,
  quoteFor,
  type ConsumptionGroup,
  initialChoices,
  playgroundChannel,
  issued as legacyIssued,
  personal as legacyKey,
  groupIssued,
  groupKey,
  useKeys,
  type PersonalKey
} from "./keys";

const session = inject(chatSessionKey)!;
const emit = defineEmits<{ consumed: [] }>();
const props = defineProps<{
  resumeIssue?: boolean;
  intent?: ConnectionIntent;
  base: string;
}>();
const {
  keys,
  publishKeys,
  select,
  choices,
  prices,
  error,
  busy,
  run,
  request,
  load,
  groupGap,
  defaults,
  authorization,
  fixed,
  groups,
  scope,
  chosen,
  visible: enabledGroups,
  forKey,
  byIdentity,
  revision,
  membership: liveGroup
} = useKeys(props.base);
const personal = fixed ? groupKey : legacyKey;
const issued = fixed ? groupIssued : legacyIssued;
const router = useRouter();
const journey = useJourney();
const welcome = !props.intent && router.currentRoute.value.query.welcome === "1";
const initial = session.catalog.value?.playgroundModels[0];
const goal: ConnectionIntent | undefined =
  props.intent ??
  (welcome
    ? reactive<ConnectionIntent>(
        initial
          ? { destination: "playground", model: initial }
          : {
              destination: "guide",
              client: "claude",
              model: session.catalog.value?.models[0]
            }
      )
    : undefined);

const targetMaker = computed(() =>
  goal?.model
    ? session.catalog.value?.modelProviders?.[goal.model]
    : goal?.destination === "guide"
      ? goal.maker || undefined
      : undefined
);
const filter = ref("");
const listed = computed(() =>
  keys.value.filter((k) => !filter.value || k.groupIdentity === filter.value)
);
const keyGroups = computed(
  () =>
    new Map([
      ...groups.value.map((g) => [g.groupIdentity, g.name] as const),
      ...keys.value.map((k) => [k.groupIdentity!, k.groupName!] as const)
    ])
);
const candidates = computed(() =>
  enabledGroups.value.filter(
    (g) =>
      (!goal?.group || g.groupIdentity === goal.group) &&
      (!goal ||
        requiredModels.value.some(
          (m) =>
            groupOffers(g, m.id, requestedProtocol.value, goal.channel) &&
            !pendingMaker(g, m.id)
        ))
  )
);
function makersOf(g: ConsumptionGroup) {
  return [
    ...new Set(Object.values(g.channels).flatMap((c) => Object.values(c.models)))
  ].join(" · ");
}
function restoreKey(key: PersonalKey) {
  if (!fixed) return;
  const group = byIdentity(key.groupIdentity);
  if (
    !group?.enabled ||
    !window.confirm(
      "恢复「" +
        key.name +
        "」在「" +
        group.name +
        "」的使用资格？暂停状态和有效期保持不变。\n" +
        groupModelsList(group)
          .map(
            (m) =>
              m + " · " + quoteFor(group, m).channel + " · " + quoteFor(group, m).label
          )
          .join("\n")
    )
  )
    return;
  void run(async () => {
    await request(fixed.restore(key.keyId), {
      revision: key.revision,
      authorization: authorization.value
    });
    await load();
  });
}
function approve(g: ConsumptionGroup, maker: string) {
  if (!fixed) return;
  void run(async () => {
    await request(fixed.confirm, {
      groupIdentity: g.groupIdentity,
      maker,
      revision: revision.value
    });
    await load();
  });
}
const needsReview = ref(false);
const requestedProtocol = computed(() =>
  protocolFor(
    goal,
    !!goal?.model && !!session.catalog.value?.videoModels?.includes(goal.model)
  )
);
const purpose = computed(() =>
  goal?.model && session.catalog.value?.videoModels?.includes(goal.model)
    ? "Seedance 视频 API"
    : goal?.destination === "guide"
      ? clients[goal.client]
      : "Playground"
);
const focus = computed(() => goal?.model || targetMaker.value || "全部厂商");
const requiredModels = computed(() =>
  goal && session.catalog.value ? requestedModels(session.catalog.value, goal) : []
);
function resume(key?: PersonalKey, verify = false) {
  if (!goal) return;
  if (goal.destination === "guide" && !verify) {
    clear();
    void router.replace(
      guideLocation({
        ...goal,
        keyId: key?.keyId ?? goal.keyId,
        group: key?.groupIdentity ?? goal.group
      })
    );
    return;
  }
  if (!key || !goal.model) {
    clear();
    void router.replace("/llm/");
    return;
  }
  const dest = accessTarget(key, goal.model, requestedProtocol.value);
  if (!dest) return;
  if (goal.destination === "guide")
    dest.returnGuide = {
      ...goal,
      keyId: dest.keyId,
      channel: dest.channel,
      group: dest.group
    };
  enter(key, dest);
}
function accessTarget(
  key: PersonalKey,
  model: string,
  protocol?: ReturnType<typeof protocolFor>
) {
  const match =
    session.catalog.value &&
    select(session.catalog.value, {
      model,
      keyId: key.keyId,
      protocol,
      group: goal?.group ?? key.groupIdentity,
      channel: goal?.channel
    }).selected;
  if (!match) {
    error.value = "当前 Key 与目标型号或授权不符，请保存密钥后刷新核对。";
    return;
  }
  return destinationFor(model, match, authorization.value, protocol);
}
function enter(key: PersonalKey, dest: NonNullable<ReturnType<typeof accessTarget>>) {
  if (!dest.video) takeSecret(key);
  clear();
  journey.play(dest);
}
function takeSecret(key: PersonalKey) {
  if (secret.value && delivered.value?.keyId === key.keyId)
    session.provideSecret(key.keyId, secret.value);
}
function closeGoal() {
  if (goal && !delivered.value && !busy.value && !continuing) resume();
}
const delivered = ref<PersonalKey>();
const visible = ref(false);
function clear() {
  secret.value = "";
  visible.value = false;
  delivered.value = undefined;
}
const limits = ref(protection());
const name = ref(""),
  secret = ref(""),
  editing = ref(false),
  prior = ref<PersonalKey>();
const routesByMaker = computed(() => {
  const index = new Map<string, Map<string, string[]>>();
  for (const [id, channel] of Object.entries(choices.value)) {
    for (const [model, maker] of Object.entries(channel.models)) {
      if (!index.has(maker)) index.set(maker, new Map());
      const routes = index.get(maker)!;
      if (!routes.has(id)) routes.set(id, []);
      routes.get(id)!.push(model);
    }
  }
  return index;
});
const makerName = (maker: string) =>
  identityLabel(session.catalog.value?.providerDisplayNames?.[maker], maker);
const channelName = (id: string, maker?: string) =>
  identityLabel(choices.value[id]?.displayName, id) +
  (choices.value[id] ? " · " + protocolLabel(choices.value[id], undefined, maker) : "");
const groupTitle = computed(() =>
  liveGroup.value
    ? liveGroup.value.name + (liveGroup.value.enabled ? "" : " · 已停用")
    : "未分配"
);
const selected = ref<Record<string, string>>({});
let reviewedVersion = "";
const targetChannels = computed(() =>
  goal?.model && targetMaker.value
    ? matchingChannels(
        choices.value,
        goal.model,
        targetMaker.value,
        requestedProtocol.value,
        goal.channel
      )
    : []
);
const coversGoal = (a: Record<string, string>) =>
  coversRequest(
    requiredModels.value,
    choices.value,
    a,
    requestedProtocol.value,
    goal?.channel
  );
const compatible = computed(() =>
  goal?.model
    ? keys.value.filter(
        (k) => (!goal.keyId || goal.keyId === k.keyId) && coversGoal(assigned(k))
      )
    : []
);
const extensions = computed(() =>
  goal?.model &&
  targetMaker.value &&
  targetChannels.value.length &&
  !compatible.value.length
    ? keys.value.filter(
        (k) =>
          (!goal.keyId || goal.keyId === k.keyId) &&
          canExtend(k, targetMaker.value!, choices.value)
      )
    : []
);
const conflict = computed(
  () =>
    !!goal?.model &&
    !!targetMaker.value &&
    !compatible.value.length &&
    keys.value.some(
      (k) =>
        (!goal.keyId || goal.keyId === k.keyId) &&
        Object.hasOwn(k.assignments, targetMaker.value!)
    )
);
const expanding = computed(() => !fixed && !!goal && !!prior.value);
let continuing = false;
function selectTarget(key?: PersonalKey) {
  const maker = targetMaker.value;
  edit(key);
  if (!maker || !goal?.model) return;
  const ids = targetChannels.value;
  const preferred = defaults.value[maker];
  selected.value = {
    ...key?.assignments,
    [maker]: ids.length === 1 ? ids[0] : ids.includes(preferred) ? preferred : ""
  };
}
function proposedName() {
  const names = new Set(keys.value.map((k) => k.name));
  let name = "个人开发";
  for (let i = 2; names.has(name); i++) name = "个人开发 " + i;
  return name;
}
const options = computed(() =>
  [...routesByMaker.value].sort((a, b) => b[1].size - a[1].size)
);
const conflicts = computed(() =>
  options.value.filter(
    ([m, r]) =>
      r.size > 1 && (!goal?.model || m !== targetMaker.value) && !expanding.value
  )
);
const singles = computed(() =>
  options.value.filter(
    ([m, r]) => r.size === 1 && (!goal?.model || m !== targetMaker.value)
  )
);
function include(maker: string, on: boolean) {
  if (!on) delete selected.value[maker];
  else selected.value[maker] = initialChoices(choices.value, defaults.value)[maker];
}
const missing = computed(() =>
  Object.keys(selected.value).filter(
    (m) => !routesByMaker.value.get(m)?.has(selected.value[m])
  )
);
const groupCount = computed(
  () => new Set(Object.values(choices.value).flatMap((c) => Object.keys(c.models))).size
);
function sameRoutes(a: Record<string, string>, b: Record<string, string>) {
  return (
    Object.keys(a).length === Object.keys(b).length &&
    Object.entries(a).every(([maker, channel]) => b[maker] === channel)
  );
}
const changed = computed(
  () => !!prior.value && !sameRoutes(prior.value.assignments, selected.value)
);
const lost = computed(() =>
  prior.value
    ? covered(prior.value.assignments).filter(
        (m) => !covered(selected.value).includes(m)
      )
    : []
);
const destinations = computed(() => [
  ...new Set(Object.values(selected.value).filter(Boolean))
]);
const valid = computed(
  () =>
    !!name.value.trim() &&
    !needsReview.value &&
    (keys.value.length < 32 || !!prior.value) &&
    (fixed
      ? !!prior.value || candidates.value.some((g) => g.groupIdentity === scope.value)
      : (!!prior.value && !goal && !changed.value) ||
        (!missing.value.length &&
          reviewRows.value.length > 0 &&
          reviewRows.value.length <= 100 &&
          (!goal || coversGoal(selected.value))))
);
const models = (maker: string, id: string) =>
  routesByMaker.value.get(maker)?.get(id) ?? [];
const reviewLimit = 4;
const quoteModels = ref<Record<string, string>>({});
const openPrices = ref<Record<string, boolean>>({});
function quoteId(maker: string, ids: string[]) {
  const id = quoteModels.value[maker];
  return ids.includes(id)
    ? id
    : (ids.find((model) => prices.value[model]?.rates) ?? ids[0]);
}
const showModelIds = ref(false);
const reviewRows = computed(() =>
  Object.entries(selected.value)
    .filter(([, id]) => !!id)
    .map(([maker, channel]) => {
      const ids = models(maker, channel);
      const text = ids.filter(
        (id) => !supports(choices.value[channel], id, "seedance")
      );
      return { maker, channel, ids, text };
    })
);
const displayNames = computed(() => session.catalog.value?.modelDisplayNames ?? {});
const hasModelNames = computed(() =>
  reviewRows.value.some((row) =>
    row.ids.some(
      (id) => Object.hasOwn(displayNames.value, id) && displayNames.value[id] !== id
    )
  )
);
function modelLabel(id: string) {
  return showModelIds.value || !Object.hasOwn(displayNames.value, id)
    ? id
    : displayNames.value[id] || id;
}
function covered(assignments: Record<string, string>) {
  return Object.entries(assignments).flatMap(([m, id]) => models(m, id));
}
function offered(key: PersonalKey) {
  const channels = forKey(key);
  return Object.entries(assigned(key)).flatMap(([maker, id]) =>
    Object.entries(channels[id]?.models ?? {})
      .filter(([, m]) => m === maker)
      .map(([model]) => model)
  );
}
function videoModel(key: PersonalKey) {
  return offered(key).find((m) => session.catalog.value?.videoModels?.includes(m));
}
function chatModels(key: PersonalKey) {
  const channels = forKey(key);
  return offered(key).filter(
    (m) =>
      session.catalog.value?.playgroundModels.includes(m) &&
      !!playgroundChannel(key, channels, m)
  );
}
function resumeChat(key: PersonalKey) {
  return (
    router.options.history.state.fromPlayground === true &&
    session.current.value?.keyId === key.keyId
  );
}
function configuration(key: PersonalKey) {
  const text = offered(key).filter(
    (m) => !session.catalog.value?.videoModels?.includes(m)
  );
  const responseOnly =
    text.length > 0 &&
    !text.some((m) =>
      supports(
        forKey(key)[key.assignments[session.catalog.value?.modelProviders?.[m] ?? ""]],
        m
      )
    );
  const model = text.length === 1 ? text[0] : text.length ? undefined : videoModel(key);
  return {
    path: "/llm/guide",
    query: {
      keyId: key.keyId,
      group: key.groupIdentity,
      model,
      client: responseOnly ? "codex" : undefined
    }
  };
}
function configure(key: PersonalKey) {
  const to = configuration(key);
  clear();
  void router.push(to);
}
function play(key: PersonalKey) {
  // Return to the original selection. Playground rechecks it, including revoked grants.
  if (resumeChat(key)) {
    takeSecret(key);
    clear();
    void router.push(pagePaths.chat);
    return;
  }
  const [model, other] = chatModels(key);
  if (other) {
    takeSecret(key);
    clear();
    void router.push({ path: pagePaths.models, query: { keyId: key.keyId } });
    return;
  }
  const dest = model && accessTarget(key, model);
  if (dest) enter(key, dest);
}
function mayLeave() {
  return !secret.value || window.confirm("已保存个人 Key？离开后无法再次查看明文。");
}
onBeforeRouteLeave(() => mayLeave());
onBeforeUnmount(clear);
function edit(key?: PersonalKey) {
  needsReview.value = false;
  reviewedVersion = authorization.value;
  if (fixed)
    scope.value =
      key?.groupIdentity ??
      (filter.value && candidates.value.some((g) => g.groupIdentity === filter.value)
        ? filter.value
        : candidates.value.length === 1
          ? candidates.value[0].groupIdentity
          : "");
  selected.value = key
    ? { ...key.assignments }
    : initialChoices(choices.value, defaults.value);
  showModelIds.value = false;
  limits.value = protection(key);
  prior.value = key;
  name.value = key?.name ?? proposedName();
  editing.value = true;
  error.value = "";
}
async function reloadKeys() {
  if (fixed) return load();
  publishKeys(z.array(personal).parse(await request("/keys")));
}

// POST returns configuration. Only GET also carries the spend, eligibility
// and server-clock observations. Keep those on ordinary confirmed edits.
function publish(saved: PersonalKey, original?: PersonalKey, rerouted = false) {
  if (!original) {
    publishKeys([saved, ...keys.value]);
    return;
  }
  publishKeys(
    keys.value.map((k) =>
      k.keyId !== original.keyId
        ? k
        : {
            ...saved,
            spend: k.spend,
            expired: k.expired,
            effectiveAssignments: rerouted ? {} : k.effectiveAssignments
          }
    )
  );
}
const removedKeyId = ref("");
function removeKey(key: PersonalKey) {
  session.provideSecret(key.keyId);
  publishKeys(keys.value.filter((k) => k.keyId !== key.keyId));
  removedKeyId.value = key.keyId;
  editing.value = false;
  clear();
  for (const c of session.conversations.value)
    if (c.keyId === key.keyId) {
      c.keyId = undefined;
      c.keyRevoked = true;
    }
}

async function writeKey<T>(
  key: PersonalKey | undefined,
  action: "configure" | "reset" | "enabled" | "revoke" | "create",
  body: Record<string, unknown>,
  parse: (value: unknown) => T
) {
  const path = key ? "/keys/" + key.keyId + "/" + action : "/keys";
  try {
    return parse(await request(path, key ? { ...body, revision: key.revision } : body));
  } catch (e) {
    if (
      key &&
      e instanceof WorkspaceApiError &&
      e.status === 403 &&
      e.code === "key_required"
    ) {
      removeKey(key);
      return;
    }
    const conflict =
      e instanceof WorkspaceApiError &&
      (e.code === "revision_conflict" || e.status === 409);
    if (!conflict && e instanceof WorkspaceApiError && e.status && e.status < 500)
      throw e;
    if (action === "create" || action === "configure") needsReview.value = true;
    const refreshed = await reloadKeys().then(
      () => true,
      () => false
    );
    error.value =
      (conflict
        ? "配置已变化，请关闭后重新核对。"
        : action === "reset"
          ? "重置结果未确认。请核对修订和最近重置时间。若未保存新密钥，请核对后再次主动重置。"
          : "保存结果未确认，请核对后再操作。请勿重复签发。") +
      (refreshed ? "已重新读取个人 Key。" : "暂时无法读取最新状态，请刷新。");
    return undefined;
  }
}

function save() {
  if (!valid.value || busy.value) return;
  const pendingName = name.value.trim();
  const assignments = { ...selected.value };
  const key = prior.value;
  if (!fixed && changed.value && key && !expanding.value) {
    const summary = [
      ...new Set([...Object.keys(assignments), ...Object.keys(key.assignments)])
    ].flatMap((m) => {
      const c = assignments[m];
      return key.assignments[m] !== c
        ? [
            makerName(m) +
              " · " +
              (key.assignments[m] ? channelName(key.assignments[m]) : "未选择") +
              " → " +
              (c ? channelName(c) : "移除")
          ]
        : [];
    });
    if (
      summary.length &&
      !window.confirm("确认修改请求去向？请为新的渠道另开会话。\n" + summary.join("\n"))
    )
      return;
  }
  void run(async () => {
    const routing = !key || (!fixed && changed.value);
    if (routing) {
      const current = targetMaker.value;
      await Promise.all([load(), goal && session.load(true, true)]);
      if (
        reviewedVersion !== authorization.value ||
        pendingName !== name.value.trim() ||
        !sameRoutes(assignments, selected.value) ||
        session.availability.value !== "enabled" ||
        !valid.value ||
        current !== targetMaker.value ||
        (!key && keys.value.length >= 32)
      ) {
        needsReview.value = true;
        error.value = "模型或渠道资格已变化，或已达 Key 上限。请关闭后重新核对。";
        return;
      }
    }
    if (key && expanding.value) {
      const maker = targetMaker.value!;
      const fresh = keys.value.find((k) => k.keyId === key.keyId);
      const id = assignments[maker];
      if (
        !fresh ||
        fresh.revision !== key.revision ||
        !canExtend(fresh, maker, choices.value) ||
        !sameRoutes(fresh.assignments, key.assignments) ||
        !targetChannels.value.includes(id) ||
        !sameRoutes({ ...fresh.assignments, [maker]: id }, assignments)
      ) {
        needsReview.value = true;
        error.value = "原 Key 或可用范围已变化，请关闭后重新核对。";
        return;
      }
      const saved = await writeKey(
        fresh,
        "configure",
        { assignments, authorization: reviewedVersion },
        personal.parse
      );
      if (!saved) return;
      needsReview.value = true;
      publish(saved, key, true);
      await load();
      const after = keys.value.find((k) => k.keyId === key.keyId);
      if (
        !after ||
        after.revision !== saved.revision ||
        !sameRoutes(after.assignments, assignments) ||
        !coversGoal(assigned(after))
      ) {
        error.value = "已提交修改，当前有效范围尚未确认。请刷新核对，不要重复提交。";
        return;
      }
      continuing = true;
      editing.value = false;
      resume(after);
      return;
    }
    let limitsPatch;
    try {
      limitsPatch = protectionChange(limits.value);
    } catch (e) {
      error.value = (e as Error).message;
      return;
    }
    const fields: Record<string, unknown> = { name: pendingName, ...limitsPatch };
    if (key) {
      for (const field of Object.keys(fields)) {
        if ((key[field as keyof PersonalKey] ?? null) === fields[field])
          delete fields[field];
      }
      if (!routing && !Object.keys(fields).length) {
        editing.value = false;
        return;
      }
    }
    if (routing)
      Object.assign(
        fields,
        fixed
          ? { groupIdentity: scope.value, authorization: reviewedVersion }
          : { assignments, authorization: reviewedVersion }
      );
    if (key) {
      const saved = await writeKey(key, "configure", fields, personal.parse);
      if (!saved) return;
      publish(saved, key, routing);
    } else {
      const fresh = await writeKey(undefined, "create", fields, issued.parse);
      if (!fresh) return;
      delivered.value = fresh.key;
      visible.value = false;
      secret.value = fresh.token;
      publish(fresh.key);
    }
    editing.value = false;
    if (fixed || routing || "expiresAt" in fields) {
      try {
        if (fixed) await load();
        else await reloadKeys();
      } catch {
        error.value = "已保存。最新消费或使用资格暂时无法读取，请刷新核对。";
      }
    }
  });
}
function lifecycle(key: PersonalKey, reset = false) {
  if (
    reset &&
    !window.confirm(
      "重置「" +
        key.name +
        "」的密钥？\n原密钥将立即失效，请更新客户端。渠道、消费、并发占用、限制、有效期和暂停状态均保留。"
    )
  )
    return;
  void run(async () => {
    if (reset) {
      const result = await writeKey(key, "reset", {}, issued.parse);
      if (!result) return;
      session.provideSecret(key.keyId);
      session.checkSecrets(
        keys.value.map((k) => (k.keyId === key.keyId ? result.key : k))
      );
      secret.value = result.token;
      visible.value = false;
      delivered.value = result.key;
      publish(result.key, key);
      if (fixed) await load();
    } else {
      const saved = await writeKey(
        key,
        "enabled",
        { enabled: key.enabled === false },
        personal.parse
      );
      if (saved) {
        if (!saved.enabled) session.provideSecret(key.keyId);
        publish(saved, key);
      }
      if (fixed) await load();
    }
  });
}
function refresh() {
  void run(load);
}
onMounted(() => {
  const returning = props.resumeIssue;
  if (returning) emit("consumed");
  if (fixed) {
    void run(async () => {
      await load();
      if (welcome) void router.replace({ path: "/llm/keys" });
      if (
        (goal && (!welcome || !keys.value.length)) ||
        (returning && !keys.value.length)
      ) {
        if (groupGap.value) return;
        if (!candidates.value.length) {
          error.value = "没有适用于此目标的消费组，请核对授权和待确认的渠道。";
          return;
        }
        if (keys.value.length >= 32) {
          error.value = "已达 32 把 Key 上限，请复用已有 Key 或先撤销不再使用的 Key。";
          return;
        }
        edit();
      }
    });
    return;
  }
  if (goal) {
    void run(async () => {
      await load();
      let firstChannel = "";
      if (welcome) {
        void router.replace({ path: "/llm/keys" });
        if (keys.value.length) return;
        const models =
          goal.destination === "playground"
            ? session.catalog.value?.playgroundModels
            : session.catalog.value?.models;
        // Prefer a free trial route if both priced and free channels are offered.
        const routes = (models ?? []).flatMap((model) =>
          Object.entries(choices.value)
            .filter(([, choice]) => supports(choice, model, requestedProtocol.value))
            .map(([id, choice]) => {
              const rates = prices.value[model]?.rates;
              const free =
                /^0([.]0+)?$/.test(choice.multiplier) ||
                (!!rates &&
                  [rates.input, rates.output, rates.cacheRead, rates.cacheWrite].every(
                    (v) => !!v && /^0([.]0+)?$/.test(v)
                  ));
              return { model, id, free };
            })
        );
        const route = routes.find((r) => r.free) ?? routes[0];
        if (route) {
          goal.model = route.model;
          firstChannel = route.id;
        }
      }
      if (groupGap.value) return;
      const maker = targetMaker.value;
      if (goal.model && !targetChannels.value.length) {
        error.value = "当前接入范围暂无可用渠道，请返回核对授权和用途。";
        return;
      }
      if (returning && goal.model) {
        const ready = compatible.value;
        if (ready.length === 1) {
          resume(ready[0]);
          return;
        }
        if (ready.length > 1) {
          if (goal.destination === "playground")
            journey.play({
              model: goal.model,
              group: goal.group,
              channel: goal.channel,
              protocol:
                requestedProtocol.value === "openai_responses"
                  ? "openai_responses"
                  : "anthropic_messages",
              video: requestedProtocol.value === "seedance"
            });
          else resume();
          return;
        }
      }
      if (keys.value.length >= 32 && !extensions.value.length) {
        error.value = "已达 32 把 Key 上限。请先检查已有 Key。";
        return;
      }
      selectTarget(extensions.value[0]);
      if (maker && firstChannel && targetChannels.value.includes(firstChannel))
        selected.value[maker] = firstChannel;
    });
    return;
  }
  void run(async () => {
    await load();
    if (
      returning &&
      !groupGap.value &&
      !keys.value.length &&
      Object.keys(choices.value).length
    )
      edit();
  });
});
function revoke(key: PersonalKey) {
  const impact = Object.entries(key.assignments)
    .map(([maker, id]) => maker + " → " + id)
    .join("\n");
  if (
    !confirm(
      "永久撤销「" +
        key.name +
        "」？\n" +
        key.keyId +
        "\n" +
        impact +
        "\n使用它的客户端将失去访问资格。其他 Key 和已完成调用保留。此操作无法恢复。"
    )
  )
    return;
  void run(async () => {
    if (await writeKey(key, "revoke", {}, () => true)) {
      removeKey(key);
      if (fixed) await load();
    }
  });
}
</script>
<template>
  <section class="consumer">
    <header>
      <div>
        <h2>{{ fixed ? "个人 API Key" : "我的消费 Key" }}</h2>
        <p v-if="fixed">
          每把 Key 固定使用一个消费组。更换消费组时，请选择或创建另一把 Key。
        </p>
        <p v-else-if="!error && !busy">
          所属分组 · {{ groupTitle }} · {{ groupCount }} 个授权型号。各 Key
          共享平台钱包，可独立设置渠道和限制。
        </p>
      </div>
      <select
        v-if="fixed && !goal && !secret && keyGroups.size > 1"
        v-model="filter"
        aria-label="筛选消费组"
        class="group-filter"
      >
        <option value="">全部消费组</option>
        <option v-for="[id, title] in keyGroups" :key="id" :value="id">
          {{ title }}
        </option>
      </select>
      <button :disabled="busy" aria-label="刷新" @click="refresh">
        <Refresh />
      </button>
      <button
        v-if="!goal && !groupGap && !secret"
        class="primary"
        :disabled="
          busy ||
          !!secret ||
          (!fixed && !Object.keys(choices).length) ||
          keys.length >= 32
        "
        @click="edit()"
      >
        <Plus />{{ fixed ? "创建 API Key" : "创建 Key" }}
      </button>
    </header>
    <template v-if="fixed && !secret">
      <template v-for="g in groups" :key="g.groupIdentity">
        <section v-for="p in g.enabled ? g.pending : []" :key="p.maker" class="notice">
          <h3>{{ g.name }} · {{ p.maker }} 待确认新去向</h3>
          <p>
            {{ p.from }} → {{ p.to }} · 涉及本人 {{ p.affected }} 把
            Key。确认前仅暂停本组该厂商，确认后请另开会话。
          </p>
          <p v-for="m in p.models" :key="m">{{ m }} · {{ quoteFor(g, m).label }}</p>
          <button class="primary" :disabled="busy" @click="approve(g, p.maker)">
            确认新去向
          </button>
        </section>
      </template>
    </template>
    <p v-if="error && !editing" class="llm-warning" role="alert">{{ error }}</p>
    <p v-if="removedKeyId && !editing && !secret" role="status">
      此 Key 已不可用。<router-link
        :to="{ path: '/llm/usage', query: { key: removedKeyId } }"
        >查看历史消费</router-link
      >
    </p>
    <button v-if="goal && !secret && !editing" :disabled="busy" @click="resume()">
      返回 {{ goal.model || purpose }}
    </button>
    <section v-if="secret" class="one-time" role="status">
      <strong>请立即保存，明文只显示一次</strong>
      <p v-if="fixed">
        {{ delivered?.name }} · {{ delivered?.groupName }} · 模拟凭据仅在本页演示使用。
      </p>
      <p v-else>仅用于模型调用和模型发现。妥善保管，遗失后请立即重置密钥。</p>
      <div class="delivery">
        <code>{{ visible ? secret : "xllm_••••••••••••••••••••••••••" }}</code>
        <button @click="visible = !visible">
          {{ visible ? "隐藏" : "显示" }}
        </button>
        <CopyValue :value="secret" label="个人 Key" caption /><button
          v-if="!goal"
          @click="clear"
        >
          我已保存
        </button>
      </div>
      <footer v-if="goal && delivered">
        <strong
          >{{ purpose }} · {{ focus
          }}<template v-if="targetMaker">
            → {{ channelName(delivered.assignments[targetMaker]) }}</template
          ></strong
        >
        <button class="primary" :disabled="busy" @click="resume(delivered)">
          我已保存，{{
            goal.destination === "playground"
              ? requestedProtocol === "seedance"
                ? "生成视频"
                : "开始对话"
              : "继续配置客户端"
          }}
        </button>
        <button
          v-if="
            goal.destination === 'guide' &&
            goal.model &&
            requestedProtocol !== 'seedance' &&
            session.catalog.value?.playgroundModels.includes(goal.model)
          "
          :disabled="busy"
          @click="resume(delivered, true)"
        >
          带入 Playground 验证
        </button>
      </footer>
      <footer v-else-if="delivered">
        <button class="primary" @click="configure(delivered)">
          我已保存，配置客户端
        </button>
        <button v-if="chatModels(delivered).length" @click="play(delivered)">
          我已保存，{{
            chatModels(delivered).length > 1
              ? "选择模型进入 Playground"
              : "使用此 Key 进入 Playground"
          }}
        </button>
      </footer>
    </section>
    <section v-if="!busy && !error && groupGap" class="llm-panel enroll">
      <h3>{{ groupGap }}</h3>
      <template v-if="journey.joinFor">
        <p>选择已有分组或创建新组。核对本人可用的型号和渠道后，返回这里创建 Key。</p>
        <div class="detail-actions">
          <button class="solid-action" @click="journey.joinFor(goal)">
            选择分组并继续创建 Key
          </button>
          <button class="llm-button" @click="journey.joinFor(goal, true)">
            创建新的用户组
          </button>
        </div>
      </template>
      <p v-else>请联系平台管理员分配可用的用户组。获得资格后点击刷新。</p>
    </section>
    <p v-else-if="keys.length >= 32" role="status">
      已达 32 把 Key 上限，暂停和过期的 Key 也占用名额。请先撤销不再使用的 Key。
    </p>
    <p
      v-else-if="!fixed && !busy && !error && !Object.keys(choices).length"
      class="notice"
    >
      当前分组没有可用模型。请联系管理员核对用户组与渠道映射。
    </p>
    <p v-if="filter && !listed.length && !secret && !goal">
      当前没有属于此消费组的 API Key。
    </p>
    <article v-for="key in goal || secret ? [] : listed" :key="key.keyId">
      <header>
        <div>
          <h3>
            {{ key.name }}
            <span class="key-state">{{
              statuses(
                key,
                fixed
                  ? !!Object.keys(key.assignments).length
                  : !!covered(key.effectiveAssignments ?? key.assignments).length
              )
            }}</span>
          </h3>
          <p v-if="fixed" class="key-group">
            {{ key.groupName
            }}<template v-if="key.groupState === 'active'">
              · {{ offered(key).length }} 个可用模型 · 组内并发
              {{ byIdentity(key.groupIdentity)?.active }} /
              {{ byIdentity(key.groupIdentity)?.userConcurrency }}</template
            >
          </p>
        </div>
        <button
          v-if="key.groupState === 'restore'"
          :disabled="busy"
          class="primary"
          @click="restoreKey(key)"
        >
          确认恢复此 Key
        </button>
        <router-link :to="{ path: '/llm/usage', query: { key: key.keyId } }"
          >查看消费明细</router-link
        >
        <router-link
          v-if="videoModel(key)"
          :to="{ path: '/llm/usage', query: { kind: 'video', key: key.keyId } }"
          >视频任务</router-link
        >
        <button :disabled="busy" @click="edit(key)">编辑</button>
        <button :disabled="busy" @click="lifecycle(key)">
          {{ key.enabled === false ? "恢复使用" : "暂停使用" }}
        </button>
      </header>
      <dl class="figures">
        <div>
          <dt>今日扣款 · 积分</dt>
          <dd>
            {{ amount(key.spend?.dailyPoints) }}
            <span
              >/
              {{ key.dailyLimitPoints ? amount(key.dailyLimitPoints) : "不限" }}</span
            >
          </dd>
        </div>
        <div>
          <dt>累计扣款 · 积分</dt>
          <dd>
            {{ amount(key.spend?.totalPoints) }}
            <span
              >/
              {{ key.totalLimitPoints ? amount(key.totalLimitPoints) : "不限" }}</span
            >
          </dd>
        </div>
        <div>
          <dt>当前并发</dt>
          <dd>
            {{ key.spend?.activeCalls ?? "—" }}
            <span>/ {{ key.maxConcurrency ?? "不限" }}</span>
          </dd>
        </div>
        <div>
          <dt>有效期至</dt>
          <dd>{{ key.expiresAt ? date(key.expiresAt) : "永久" }}</dd>
        </div>
      </dl>
      <p v-if="key.spend?.reservedPoints && key.spend.reservedPoints !== '0'">
        在途视频预留 {{ amount(key.spend.reservedPoints) }} 积分 · 占用限额，未计入已用
      </p>
      <p v-for="maker in key.unavailable" :key="maker" class="llm-warning">
        {{ makerName(maker) }} 原渠道授权已移除，请编辑 Key 重新选择。
      </p>
      <div v-if="fixed" class="destinations">
        <span v-for="(_, maker) in key.assignments" :key="maker">{{
          makerName(maker)
        }}</span>
        <router-link
          v-if="offered(key).length"
          :to="{ path: '/llm/', query: { keyId: key.keyId } }"
          >查看模型和价格</router-link
        >
      </div>
      <div v-else class="destinations">
        <span v-for="(id, maker) in key.assignments" :key="maker">
          {{ makerName(maker) }} · {{ channelName(id, maker) }}
          <template v-if="choices[id]">
            · {{ models(maker, id).length }} 个模型{{
              Number(choices[id].multiplier) === 0 ? " · 免费" : ""
            }}</template
          >
        </span>
      </div>
      <details class="identity">
        <summary>
          {{ Object.keys(key.assignments).length }} 个厂商 ·
          {{ new Set(Object.values(key.assignments)).size }} 个渠道 · 管理标识
          {{ key.keyId.slice(0, 8) }}
        </summary>
        <p v-if="videoModel(key)">
          Seedance 视频预留计入后续付费准入。完成后按实际用量结算。
        </p>
        <code>{{ key.keyId }}</code
        ><CopyValue :value="key.keyId" label=" ID" caption />
        <small
          >签发于 {{ date(key.createdAt) }} · 修订 {{ key.revision }} · 最近重置
          {{ date(key.secretResetAt) }}</small
        >
        <small
          >本次运行最近使用 {{ date(key.spend?.lastUsedAt) }} · 统计起点
          {{ date(key.spend?.trackingSince) }} · 报告时区
          {{ key.spend?.reportingZone ?? "—" }}</small
        >
        <div v-for="(id, maker) in key.assignments" :key="maker" class="relation">
          <template v-if="fixed"
            ><strong>{{ makerName(maker) }}</strong
            ><span>→ {{ forKey(key)[id]?.displayName }}</span
            ><span>{{
              Object.entries(forKey(key)[id]?.models ?? {})
                .filter(([, v]) => v === maker)
                .map(([m]) => m)
                .join(" · ")
            }}</span></template
          >
          <template v-else>
            <strong>{{ makerName(maker) }}</strong
            ><span>→ {{ channelName(id) }}</span
            ><span>{{ models(maker, id).join(" · ") || "当前不可用" }}</span>
          </template>
        </div>
      </details>
      <footer>
        <button v-if="resumeChat(key)" @click="play(key)">返回 Playground</button>
        <button v-else-if="chatModels(key).length" @click="play(key)">
          {{
            chatModels(key).length > 1 ? "选择模型进入 Playground" : "进入 Playground"
          }}
        </button>
        <router-link
          v-if="
            key.enabled !== false && !key.expired && (!fixed || offered(key).length)
          "
          :to="configuration(key)"
          class="key-setup"
          >配置客户端</router-link
        >
        <button :disabled="busy" @click="lifecycle(key, true)">重置密钥</button>
        <button class="revoke" :disabled="busy" @click="revoke(key)">永久撤销</button>
      </footer>
    </article>
    <p v-if="!keys.length && !busy && !error && !groupGap && !goal">
      <template v-if="fixed"
        >选择消费组后即可签发，或者<router-link to="/llm/">先选模型</router-link
        >。</template
      ><template v-else
        >尚未创建个人 Key。<router-link to="/llm/">从模型选择</router-link
        >，或使用「创建 Key」为多个客户端分配渠道。</template
      >
    </p>
    <aside v-if="!fixed">
      <p>
        扣款含待结算消费。统计起点前的明细不计入额度。每日按报告时区切换，达到上限仅阻止新的付费请求，已开始的调用可能使消费超出上限。
      </p>
      <p>
        调用接口请使用签发时保存的个人
        Key（xllm_…）。工作台登录密钥（xak_…）只用于登录。遗失凭据时，请重置密钥并更新客户端。
      </p>
      <details>
        <summary>渠道变更与使用限制</summary>
        渠道忙时不会切换到其他渠道。用户组增加厂商后，可编辑 Key
        补选。渠道改变时请新建客户端会话。每人最多 32 把有效 Key。停用平台账号会阻止个人
        Key 新调用。 保留外部登录并清除平台密钥不影响个人 Key。
      </details>
    </aside>
    <ElDrawer
      v-model="editing"
      size="min(580px,100%)"
      :title="
        expanding ? '扩展个人 API Key' : prior ? '编辑个人 API Key' : '创建个人 API Key'
      "
      :close-on-click-modal="false"
      :show-close="!busy"
      :close-on-press-escape="!busy"
      @close="closeGoal"
    >
      <form
        id="key-assignment"
        class="consumer"
        @keydown.enter="
          ($event.target as HTMLElement).tagName === 'INPUT' && $event.preventDefault()
        "
        @submit.prevent="save"
      >
        <small v-if="!fixed && !goal"
          >当前组 · {{ liveGroup?.name || "未分组" }}。同一账号的所有 Key
          共享积分余额和用户组并发额度。</small
        >
        <div v-if="goal" class="target-summary">
          <strong>{{ focus }} · {{ purpose }}</strong>
          <small v-if="!fixed"
            >当前组 ·
            {{ groupTitle }}。将同时授权所选渠道内该厂商的其他可用型号。</small
          >
        </div>
        <template v-if="goal?.model && extensions.length">
          <label
            >使用哪把个人 Key
            <select
              aria-label="复用或新建个人 Key"
              :disabled="busy"
              :value="prior?.keyId ?? ''"
              @change="
                selectTarget(
                  extensions.find(
                    (k) => k.keyId === ($event.target as HTMLSelectElement).value
                  )
                )
              "
            >
              <option v-for="k in extensions" :key="k.keyId" :value="k.keyId">
                扩展 {{ k.name }} · {{ k.keyId.slice(0, 8) }}
              </option>
              <option value="" :disabled="keys.length >= 32">
                {{ keys.length >= 32 ? "已达 32 把上限" : "创建独立 Key" }}
              </option>
            </select>
          </label>
          <p v-if="expanding">
            保留原有渠道和消费限制，密钥不变。所有使用这把 Key
            的客户端都会获得新增范围。
          </p>
        </template>
        <p v-if="!fixed && conflict && !expanding" class="llm-warning">
          同厂商已有其他渠道，创建独立 Key 可保留原去向。若需更换，请在个人 Key
          页面编辑原 Key，并核对对其他客户端的影响。
        </p>
        <label v-if="!expanding"
          >名称<input
            v-model="name"
            :disabled="busy"
            required
            maxlength="64"
            placeholder="例如 My Coding Key"
        /></label>
        <section v-if="fixed" class="group-picker">
          <strong v-if="prior">所属消费组 · {{ prior.groupName }}</strong>
          <label v-else
            >消费组<select v-model="scope" aria-label="消费组" :disabled="busy">
              <option value="" disabled>请选择消费组</option>
              <option
                v-for="g in candidates"
                :key="g.groupIdentity"
                :value="g.groupIdentity"
              >
                {{ g.name }} · {{ groupModelsList(g).length }} 个模型
              </option>
            </select></label
          >
          <template v-if="chosen">
            <div>
              <b>{{ makersOf(chosen) }}</b>
              <p>
                每用户并发 {{ chosen.userConcurrency }} ·
                {{ chosen.chargeCredits ? "钱包扣款" : "仅统计" }} ·
                {{ multiplierLabel(chosen.multiplier) }}
              </p>
            </div>
            <p v-if="goal?.model">
              {{ goal.model }} · {{ quoteFor(chosen, goal.model).label }}
            </p>
            <details>
              <summary>查看模型和价格</summary>
              <p v-for="m in groupModelsList(chosen)" :key="m">
                <b>{{ m }}</b
                ><br />{{ quoteFor(chosen, m).channel }} ·
                {{ quoteFor(chosen, m).label }}
              </p>
            </details>
          </template>
          <small>创建后无法更换所属消费组，组内授权和价格随管理员配置更新。</small>
        </section>
        <details
          v-if="!expanding"
          class="guard"
          :open="
            !!(
              prior?.expiresAt ||
              prior?.dailyLimitPoints ||
              prior?.totalLimitPoints ||
              prior?.maxConcurrency
            )
          "
        >
          <summary>消费保护（可选）</summary>
          <fieldset :disabled="busy" class="protection">
            <label
              >有效期<select v-model="limits.expiry">
                <option v-if="prior?.expiresAt" value="keep">
                  保留至 {{ date(prior.expiresAt) }}
                </option>
                <option value="never">永久有效</option>
                <option
                  v-for="days in [1, 7, 30, 90]"
                  :key="days"
                  :value="String(days)"
                >
                  {{ days }} 天
                </option>
                <option value="custom">自定义截止时间</option>
              </select></label
            >
            <label v-if="limits.expiry === 'custom'"
              >截止时间（本机时区）<input
                v-model="limits.custom"
                required
                type="datetime-local"
            /></label>
            <label
              >最大并发<input
                v-model.trim="limits.concurrency"
                inputmode="numeric"
                placeholder="不限 · 1～1024"
            /></label>
            <label
              >每日消费上限（积分）<input
                v-model.trim="limits.daily"
                inputmode="decimal"
                placeholder="不限"
              /><small v-if="prior"
                >今日已扣 {{ amount(prior.spend?.dailyPoints) }}</small
              ></label
            >
            <label
              >累计消费上限（积分）<input
                v-model.trim="limits.total"
                inputmode="decimal"
                placeholder="不限"
              /><small v-if="prior"
                >累计已扣 {{ amount(prior.spend?.totalPoints) }}</small
              ></label
            >
          </fieldset>
          <p>
            留空表示不限，金额填 0
            仅阻止付费调用。按钱包实际扣款计算，已开始的调用仍会结算，最终消费可能超过上限。
          </p>
        </details>
        <template v-if="!fixed"
          ><div v-if="!goal" class="review">
            <strong>所属分组 · {{ groupTitle }}</strong>
            <p>
              用户组授权 {{ groupCount }} 个型号。每个厂商选择一个渠道。{{
                !destinations.length ? "当前没有可用模型。" : ""
              }}
            </p>
          </div>
          <section v-if="goal?.model && targetMaker" class="review">
            <strong
              >{{ expanding ? "新增" : "本次选择" }} ·
              {{ makerName(targetMaker) }}</strong
            >
            <label
              v-for="id in targetChannels"
              :key="id"
              class="key-choice"
              :class="{ chosen: selected[targetMaker] === id }"
            >
              <input
                v-if="targetChannels.length > 1"
                v-model="selected[targetMaker]"
                type="radio"
                :disabled="busy"
                :value="id"
                :name="targetMaker"
              />
              <span
                >{{ channelName(id, targetMaker) }} ·
                {{ multiplierLabel(choices[id].multiplier)
                }}<small>{{
                  models(targetMaker, id).map(modelLabel).join("、")
                }}</small></span
              >
            </label>
          </section>
          <div v-for="[maker, routes] in conflicts" :key="maker" class="key-conflict">
            <label
              ><input
                type="checkbox"
                :checked="Object.hasOwn(selected, maker)"
                @change="include(maker, ($event.target as HTMLInputElement).checked)"
              /><strong>{{ makerName(maker) }}</strong> ·
              {{ routes.size }} 个可选渠道</label
            >
            <template v-if="Object.hasOwn(selected, maker)">
              <label
                v-for="[id, ids] in routes"
                :key="id"
                class="key-choice"
                :class="{ chosen: selected[maker] === id }"
              >
                <input
                  v-model="selected[maker]"
                  type="radio"
                  :name="maker"
                  :value="id"
                />
                <span
                  ><b
                    >{{ channelName(id) }} ·
                    {{ multiplierLabel(choices[id].multiplier) }}</b
                  >
                  <small v-if="defaults[maker] === id"> · 默认</small>
                  <small>{{ ids.map(modelLabel).join("、") }}</small>
                </span>
              </label>
            </template>
          </div>
          <details
            v-if="!expanding && singles.length"
            class="single-routes"
            :open="!!prior"
          >
            <summary>调整厂商范围 · {{ singles.length }} 个厂商只有一个渠道</summary>
            <label v-for="[maker, routes] in singles" :key="maker" class="key-choice">
              <input
                type="checkbox"
                :checked="Object.hasOwn(selected, maker)"
                @change="include(maker, ($event.target as HTMLInputElement).checked)"
              />
              <span
                >{{ makerName(maker) }} · {{ channelName([...routes.keys()][0]) }} ·
                {{ multiplierLabel(choices[[...routes.keys()][0]].multiplier) }}</span
              >
            </label>
          </details>
          <p v-if="missing.length" class="llm-warning">
            请为 {{ missing.map(makerName).join("、") }} 选择渠道，或取消勾选。
          </p>
          <p v-else-if="!reviewRows.length" class="llm-warning">请至少保留一个厂商。</p>
          <p v-else-if="reviewRows.length > 100" class="llm-warning">
            每把 Key 最多选择 100 个厂商。
          </p>
          <p v-if="lost.length" class="llm-warning">
            修改后此 Key 无法使用 {{ lost.map(modelLabel).join("、") }}
          </p>
          <details
            v-if="editing"
            v-show="reviewRows.length"
            class="route-review"
            :open="!expanding"
          >
            <summary>
              <strong>{{ expanding ? "扩展后的完整范围" : "模型及渠道" }}</strong>
              <span
                >{{ reviewRows.length }} 个厂商 · {{ destinations.length }} 个渠道 ·
                {{ covered(selected).length }} 个模型</span
              >
            </summary>
            <div
              v-for="row in reviewRows"
              :key="row.maker + '/' + row.channel"
              class="route-row"
            >
              <div class="route-head">
                <strong>{{ makerName(row.maker) }}</strong>
                <span
                  >{{ channelName(row.channel, row.maker) }}
                  <template v-if="choices[row.channel]"
                    >· {{ multiplierLabel(choices[row.channel].multiplier) }}</template
                  ></span
                >
              </div>
              <small v-if="!row.ids.length" class="llm-warning">当前不可用</small>
              <template v-else>
                <small>
                  <template
                    v-for="(id, index) in row.ids.slice(0, reviewLimit)"
                    :key="id"
                  >
                    {{ index ? " · " : ""
                    }}<span :title="id">{{ modelLabel(id) }}</span>
                  </template>
                </small>
                <details v-if="row.ids.length > reviewLimit" class="more-models">
                  <summary>其余 {{ row.ids.length - reviewLimit }} 个模型</summary>
                  <small>{{
                    row.ids.slice(reviewLimit).map(modelLabel).join(" · ")
                  }}</small>
                </details>
                <small v-if="row.text.length < row.ids.length"
                  >视频按实际生成 Token
                  计价。保存后在视频接入指南中核对规格与预留。</small
                >
                <details
                  v-if="row.text.length"
                  class="key-prices"
                  @toggle="
                    openPrices[row.maker] = ($event.target as HTMLDetailsElement).open
                  "
                >
                  <summary>查看适用价格</summary>
                  <template v-if="openPrices[row.maker]">
                    <select
                      :aria-label="makerName(row.maker) + ' 的模型报价'"
                      :value="quoteId(row.maker, row.text)"
                      @change="
                        quoteModels[row.maker] = (
                          $event.target as HTMLSelectElement
                        ).value
                      "
                    >
                      <option v-for="id in row.text" :key="id" :value="id">
                        {{ modelLabel(id) }}
                      </option>
                    </select>
                    <PriceTable
                      :rates="prices[quoteId(row.maker, row.text)]?.rates"
                      :revision="prices[quoteId(row.maker, row.text)]?.revision"
                      :multiplier="choices[row.channel].multiplier"
                    />
                  </template>
                </details>
              </template>
            </div>
            <label v-if="hasModelNames" class="id-toggle">
              <input v-model="showModelIds" type="checkbox" />显示模型 ID
            </label>
          </details>
          <small v-if="!goal && destinations.length" class="key-note">
            渠道变更后，请在外部客户端中另开会话。
          </small>
        </template>
      </form>
      <template #footer
        ><p v-if="error" role="alert" class="llm-warning">{{ error }}</p>
        <p v-else-if="!fixed && goal && !coversGoal(selected)" role="status">
          {{
            targetChannels.length > 1
              ? "请先选择本次使用的渠道"
              : "请联系管理员核对目标模型的分组授权"
          }}
        </p>
        <div class="consumer key-actions">
          <button type="button" :disabled="busy" @click="editing = false">取消</button
          ><button
            class="primary"
            type="submit"
            form="key-assignment"
            :disabled="busy || !valid"
          >
            {{ expanding ? "确认扩展并继续" : prior ? "确认修改" : "签发并显示一次" }}
          </button>
        </div></template
      ></ElDrawer
    >
  </section>
</template>
<style scoped>
.consumer .group-filter {
  width: auto;
  max-width: 100%;
}
.group-picker {
  display: grid;
  gap: 12px;
  padding: 16px;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 12px;
}
.group-picker summary {
  cursor: pointer;
}
.key-group {
  font-size: 13px;
}
.group-picker b {
  font-size: 13px;
}
.target-summary {
  display: grid;
  gap: 6px;
  overflow-wrap: anywhere;
}
.destinations {
  display: flex;
  flex-wrap: wrap;
  gap: 5px 12px;
  font-size: 13px;
  overflow-wrap: anywhere;
  color: var(--rv-text-secondary);
  margin: 10px 0;
}

.guard,
.figures {
  margin-block: 14px;
}
.guard summary {
  cursor: pointer;
  font-weight: 600;
}
.figures,
.protection {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 158px), 1fr));
  gap: 12px;
  padding: 12px 0;
  border: 0;
  min-width: 0;
}
.figures {
  border-block: 1px solid var(--rv-border);
  font-variant-numeric: tabular-nums;
}
.figures dt {
  color: var(--rv-text-secondary);
  font-size: 13px;
}
.figures dd {
  margin: 6px 0 0;
  font-weight: 600;
}
.figures span {
  color: var(--rv-text-secondary);
  font-weight: 400;
}
.key-state {
  font-weight: 500;
  font-size: 13px;
  color: var(--rv-primary);
  margin-inline-start: 8px;
}

.identity {
  margin-top: 10px;
  color: var(--rv-text-secondary);
  font-size: 13px;
}
.identity summary,
aside summary {
  cursor: pointer;
}
.identity small {
  display: block;
}
.consumer .key-setup {
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
  padding: 9px 14px;
  border-radius: 8px;
  font-weight: 600;
}
aside details {
  margin-top: 8px;
}
.key-prices {
  min-width: 0;
  margin-top: 8px;
}
.key-prices summary {
  color: var(--rv-primary);
  cursor: pointer;
  font-size: 13px;
}
.key-prices select {
  max-width: 100%;
  margin: 8px 0;
  padding: 6px;
  border: 1px solid var(--rv-border);
  border-radius: 6px;
  color: var(--rv-text);
  background: var(--rv-surface);
}
.key-conflict {
  display: grid;
  gap: 8px;
}
.consumer .key-conflict label,
.consumer .key-choice {
  display: flex;
  align-items: center;
  gap: 10px;
}
.consumer .key-choice {
  padding: 10px 12px;
  border-radius: 8px;
  cursor: pointer;
  border: 1px solid var(--el-border-color);
}
.consumer .key-choice.chosen {
  background: var(--el-color-primary-light-9);
  border-color: var(--el-color-primary);
}
.consumer .key-choice small:last-child {
  display: block;
  overflow-wrap: anywhere;
  margin-top: 5px;
}
.consumer .key-choice input,
.consumer .key-conflict input {
  width: 16px;
  min-width: 16px;
  height: 16px;
  accent-color: var(--el-color-primary);
}
.enroll {
  display: grid;
  gap: 12px;
  padding: 24px;
}
.enroll p,
.enroll h3 {
  margin: 0;
}
.enroll p {
  color: var(--rv-text-secondary);
}
.enroll .detail-actions {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}
.consumer.key-actions {
  display: flex;
  gap: 10px;
  justify-content: flex-end;
}
.consumer button.revoke {
  margin-left: auto;
  color: var(--el-color-danger);
  border: none;
}
.relation {
  display: grid;
  grid-template-columns: 1fr 1.4fr 2fr;
  gap: 12px;
}
@media (max-width: 580px) {
  .relation {
    grid-template-columns: 1fr;
  }
}
.model-count,
.route-review > summary span {
  font-size: 13px;
  color: var(--rv-text-secondary);
  white-space: nowrap;
}
.route-review {
  padding: 12px 16px;
  border-radius: 10px;
  background: var(--rv-bg);
}
.route-review > summary span {
  display: inline-block;
  margin-left: 10px;
}
.route-row {
  border-top: 1px solid var(--rv-border);
  margin-top: 10px;
  padding-top: 10px;
}
.route-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 4px 12px;
}
.route-head span,
.route-row small,
.consumer .id-toggle {
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.route-row small {
  display: block;
  margin-top: 3px;
}
.more-models summary {
  font-size: 13px;
  color: var(--rv-primary);
  margin-top: 5px;
}
.consumer .id-toggle {
  display: flex;
  align-items: center;
  width: fit-content;
  margin-top: 12px;
  gap: 6px;
  cursor: pointer;
}
.id-toggle input {
  accent-color: var(--rv-primary);
  margin: 0;
}
@media (max-width: 480px) {
  .route-review > summary span {
    display: block;
    margin: 4px 0 0;
    white-space: normal;
  }
}
.key-note {
  margin-top: -8px;
}
.review {
  background: var(--rv-bg);
  padding: 16px;
  border-radius: 12px;
}
.delivery {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin: 10px 0;
}
.delivery code {
  width: 100%;
}
</style>
