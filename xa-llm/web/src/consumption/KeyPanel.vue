<script setup lang="ts">
import {
  clients,
  coversRequest,
  requestedModels,
  type ConnectionIntent
} from "./access";
import { useJourney } from "../shared/journey";
import { onBeforeRouteLeave, useRouter } from "vue-router";
import { label as identityLabel } from "../supply/onboarding";
import { requestedAssignments, type KeySeed } from "./keys";
import { computed, ref, onMounted, inject, onBeforeUnmount } from "vue";
import { ElDrawer } from "element-plus";
import { Plus, Refresh } from "@element-plus/icons-vue";
import { useKeys, issued, personal, approvals, grants, type PersonalKey } from "./keys";
import { directorySchema } from "../supply/definitions";
import CopyValue from "../resources/CopyValue.vue";
import { llmIdentity } from "../identity";
import { validId } from "../supply/summary";
import { type z } from "zod";
import { chatSessionKey } from "../chat/session";
import { demoKey } from "../preview/key";
const demo = inject(demoKey, null);
const session = inject(chatSessionKey)!;
const emit = defineEmits<{ consumed: [] }>();
const props = defineProps<{
  seed?: KeySeed;
  intent?: ConnectionIntent;
  base: string;
  mode: "keys" | "consumer-grants" | "remote-approvals";
}>();
const { keys, choices, error, busy, run, request, load } = useKeys(props.base);
const isKeys = props.mode === "keys",
  isGrants = props.mode === "consumer-grants";
const router = useRouter();
const journey = useJourney();
const goal = props.mode === "keys" ? props.intent : undefined;
const targetMaker = computed(() =>
  goal?.model
    ? session.catalog.value?.modelProviders?.[goal.model]
    : goal?.destination === "guide"
      ? goal.maker || undefined
      : undefined
);
const purpose = computed(() =>
  goal?.destination === "guide" ? clients[goal.client] : "Playground"
);
const focus = computed(() => goal?.model || targetMaker.value || "全部厂商");
const requiredModels = computed(() =>
  goal && session.catalog.value ? requestedModels(session.catalog.value, goal) : []
);
function permitted(maker: string, id: string) {
  if (!goal || maker !== targetMaker.value) return true;
  return coversRequest(requiredModels.value, choices.value, { [maker]: id });
}
function resume(key?: PersonalKey) {
  if (!goal) return;
  clear();
  const keyId = key?.keyId ?? goal.keyId;
  if (goal.destination === "guide") {
    void router.replace({
      path: "/llm/guide",
      query: {
        model: goal.model,
        maker: goal.maker,
        keyId,
        client: goal.client,
        native: goal.native ? "1" : undefined
      }
    });
  } else if (key) {
    journey.play({
      model: goal.model,
      keyId: key.keyId,
      channel: key.assignments[targetMaker.value!]
    });
  } else void router.replace("/llm/playground");
}
function closeGoal() {
  if (goal && !delivered.value && !busy.value) resume();
}
const delivered = ref<PersonalKey>();
const visible = ref(false);
function clear() {
  secret.value = "";
  visible.value = false;
  delivered.value = undefined;
}
const name = ref(""),
  secret = ref(""),
  editing = ref(false),
  prior = ref<PersonalKey>(),
  assignment = ref<Record<string, string>>({});
const channelLabels = ref<Record<string, string>>({});
const owner = ref(llmIdentity.requireCurrent().userId),
  loaded = ref("");
const access = ref<z.infer<typeof grants>>(),
  remote = ref<z.infer<typeof approvals>>();
const form = ref({
  providerUserId: "",
  hostKey: "",
  apiProvider: "",
  definitionId: ""
});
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
const makers = computed(() =>
  [...new Set([...Object.keys(assignment.value), ...routesByMaker.value.keys()])].sort()
);
const allowed = (maker: string) => [...(routesByMaker.value.get(maker)?.keys() ?? [])];
const legal = (maker: string) => allowed(maker).filter((id) => permitted(maker, id));
const optionalMakers = computed(() =>
  makers.value.filter((m) => m !== targetMaker.value)
);
const makerName = (maker: string) =>
  identityLabel(session.catalog.value?.providerDisplayNames?.[maker], maker);
const channelName = (id: string) => identityLabel(choices.value[id]?.displayName, id);
function assign(maker: string, channel: string) {
  if (channel) assignment.value = { ...assignment.value, [maker]: channel };
  else delete assignment.value[maker];
}
// A group is a creation shortcut. Never pick a replacement for an ungranted
// channel or widen an explicit model, provider account or existing key.
const fromAccount = ref(false);
const replacing = ref(false);
const groups = computed(() => {
  if (!demo || fromAccount.value || targetMaker.value) return [];
  const ownerId = llmIdentity.current.value?.userId ?? "";
  const seen = demo.grantsFor(ownerId).groups ? undefined : new Set<string>();
  return demo
    .assignedGroups(ownerId)
    .flatMap(({ id, name, description, recommended, assignments }) => {
      const entries = Object.entries(assignments).filter(([maker, id]) =>
        routesByMaker.value.get(maker)?.has(id)
      );
      if (!entries.length) return [];
      const routes = Object.fromEntries(entries);
      if (goal && !coversRequest(requiredModels.value, choices.value, routes))
        return [];
      if (seen) {
        const signature = JSON.stringify(
          entries.sort(([a], [b]) => a.localeCompare(b))
        );
        if (seen.has(signature)) return [];
        seen.add(signature);
      }
      return [
        { id, name, description, recommended, routes, count: covered(routes).length }
      ];
    });
});
// Freeze the concrete assignments at selection time. A later refresh must
// never silently apply a different subset to the key being submitted.
const group = ref<{ id: string; name: string; routes: Record<string, string> }>();
function missingCount(key: PersonalKey) {
  return Object.entries(key.assignments).filter(
    ([maker, id]) => !models(maker, id).length
  ).length;
}
const selected = computed(
  () =>
    group.value?.routes ??
    Object.fromEntries(Object.entries(assignment.value).filter(([, v]) => v))
);
const destinations = computed(() => [...new Set(Object.values(selected.value))]);
function customize() {
  if (group.value) assignment.value = { ...group.value.routes };
  group.value = undefined;
}
const valid = computed(
  () =>
    name.value.trim() &&
    (!goal || coversRequest(requiredModels.value, choices.value, selected.value)) &&
    Object.keys(selected.value).length > 0 &&
    Object.keys(selected.value).length <= 100 &&
    (!!group.value ||
      Object.keys(selected.value).length === Object.keys(assignment.value).length) &&
    Object.entries(selected.value).every(([maker, id]) =>
      routesByMaker.value.get(maker)?.has(id)
    )
);
const models = (maker: string, id: string) =>
  routesByMaker.value.get(maker)?.get(id) ?? [];
const reviewLimit = 4;
const showModelIds = ref(false);
const reviewRows = computed(() =>
  Object.entries(selected.value).map(([maker, channel]) => ({
    maker,
    channel,
    ids: models(maker, channel)
  }))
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
const preferred = ref<string[]>([]);
function covered(assignments: Record<string, string>) {
  return Object.entries(assignments).flatMap(([m, id]) => models(m, id));
}
function trialModel(key: PersonalKey) {
  const offered = covered(key.assignments);
  if (key.keyId === delivered.value?.keyId && preferred.value.length) {
    const focus = new Set(preferred.value);
    offered.sort((a, b) => Number(focus.has(b)) - Number(focus.has(a)));
  }
  const ordinary = offered.find((m) =>
    session.catalog.value?.playgroundModels.includes(m)
  );
  return ordinary;
}
function play(key: PersonalKey) {
  const m = trialModel(key);
  if (!m || !mayLeave()) return;
  clear();
  journey.play({
    model: m,
    keyId: key.keyId,
    channel: key.assignments[session.catalog.value?.modelProviders?.[m] ?? ""]
  });
}
function mayLeave() {
  return !secret.value || window.confirm("已保存个人 Key？离开后无法再次查看明文。");
}
onBeforeRouteLeave(() => mayLeave());
onBeforeUnmount(clear);
function edit(key?: PersonalKey, account = false) {
  fromAccount.value = account;
  showModelIds.value = false;
  preferred.value = [];
  prior.value = key;
  replacing.value = false;
  group.value = key
    ? undefined
    : (groups.value.find((g) => g.recommended) ??
      (groups.value.length === 1 ? groups.value[0] : undefined));
  name.value = key?.name ?? "";
  assignment.value = { ...key?.assignments };
  editing.value = true;
  error.value = "";
}
function save() {
  if (!valid.value || busy.value) return;
  const pendingName = name.value.trim();
  const assignments = { ...selected.value };
  const key = prior.value;
  if (key) {
    const changes = [
      ...new Set([...Object.keys(key.assignments), ...Object.keys(selected.value)])
    ]
      .filter((m) => key.assignments[m] !== selected.value[m])
      .map(
        (m) =>
          m +
          " · " +
          (key.assignments[m] || "未分配") +
          " → " +
          (selected.value[m] || "移除") +
          "：" +
          models(m, selected.value[m]).join("、")
      );
    if (!confirm(["确认替换整份分配？后续请求将使用新渠道。", ...changes].join("\n")))
      return;
  }
  void run(async () => {
    if (goal || group.value) {
      const current = targetMaker.value;
      await Promise.all([load(), goal && session.load(true, true)]);
      if (
        pendingName !== name.value.trim() ||
        JSON.stringify(assignments) !== JSON.stringify(selected.value) ||
        session.availability.value !== "enabled" ||
        !valid.value ||
        current !== targetMaker.value ||
        keys.value.length >= 32
      ) {
        if (group.value) customize();
        error.value = "模型或渠道资格已变化，或已达 Key 上限。请核对分配后再签发。";
        return;
      }
    }
    const value = await request(key ? "/keys/" + key.keyId + "/configure" : "/keys", {
      name: pendingName,
      assignments,
      ...(key ? { revision: key.revision } : {})
    });
    if (key)
      keys.value = keys.value.map((k) =>
        k.keyId === key.keyId ? personal.parse(value) : k
      );
    else {
      const fresh = issued.parse(value);
      delivered.value = fresh.key;
      visible.value = false;
      secret.value = fresh.token;
      keys.value = [fresh.key, ...keys.value];
    }
    editing.value = false;
  });
}
function refresh() {
  void run(async () => {
    if (isKeys) return load();
    const dir = directorySchema.parse(await request("/supply/definitions"));
    channelLabels.value = Object.fromEntries(
      Object.entries(dir.apiProviders).map(([id, c]) => [id, c.displayName])
    );
    if (!isGrants) remote.value = approvals.parse(await request("/supply/approvals"));
  });
}
onMounted(() => {
  if (goal) {
    void run(async () => {
      await load();
      const maker = targetMaker.value;
      if (
        !requiredModels.value.some((m) =>
          allowed(m.maker).some((id) => choices.value[id].models[m.id] === m.maker)
        ) ||
        keys.value.length >= 32
      ) {
        error.value =
          keys.value.length >= 32
            ? "已达 32 把 Key 上限。请先检查已有 Key。"
            : "当前接入范围暂无可用渠道，请返回核对授权和用途。";
        return;
      }
      edit();
      if (maker) {
        const list = legal(maker);
        assignment.value = { [maker]: list.length === 1 ? list[0] : "" };
      }
      name.value = ((maker ? focus.value + " · " : "") + purpose.value).slice(0, 64);
    });
    return;
  }
  const seed = props.seed;
  if (!seed) {
    refresh();
    return;
  }
  emit("consumed");
  void run(async () => {
    await load();
    const proposed = requestedAssignments(seed, choices.value);
    if (!Object.keys(proposed).length || keys.value.length >= 32) {
      error.value = "暂无可用分配或已达 Key 上限，请刷新核对。";
      return;
    }
    edit(undefined, true);
    assignment.value = proposed;
    preferred.value = seed.models;
    name.value = choices.value[seed.channel].displayName.slice(0, 64);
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
    await request("/keys/" + key.keyId + "/revoke", { revision: key.revision });
    keys.value = keys.value.filter((k) => k.keyId !== key.keyId);
    clear();
    for (const c of session.conversations.value)
      if (c.keyId === key.keyId) {
        c.keyId = undefined;
        c.keyRevoked = true;
      }
  });
}
function grant(write = false) {
  if (!/^[1-9a-z][0-9a-z]{3,8}$/.test(owner.value)) {
    error.value = "用户 ID 须为 4 至 9 位小写字母或数字，首位不能是 0";
    return;
  }
  const user = owner.value;
  if (
    write &&
    (!access.value ||
      loaded.value !== user ||
      !confirm(
        "确认替换 " + user + " 的渠道授权？移除会阻止新调用，重新授权会恢复原分配。"
      ))
  )
    return;
  void run(async () => {
    const data = await request(
      "/consumption/grants/" + encodeURIComponent(user),
      write ? { ...access.value } : undefined
    );
    access.value = grants.parse(data);
    loaded.value = user;
  });
}
function approve(item?: typeof form.value) {
  if (!remote.value) return;
  if (
    !confirm(
      item
        ? "撤回后该路由不能再接收新的私有输入。继续吗？"
        : "请确认已核验该供给账号、Host 和本地渠道的真实去向。批准后请重新连接 Host。"
    )
  )
    return;
  void run(async () => {
    remote.value = approvals.parse(
      await request("/supply/approvals" + (item ? "/remove" : ""), {
        ...(item ?? form.value),
        revision: remote.value!.revision
      })
    );
  });
}
</script>
<template>
  <section class="consumer">
    <header>
      <div>
        <h2>
          {{ isKeys ? "我的消费 Key" : isGrants ? "按用户分配渠道" : "可信远程渠道" }}
        </h2>
        <p>
          {{
            isKeys
              ? demo
                ? "选择模型分组即可创建 Key，也可以自定义每个厂商的渠道。"
                : "每个厂商选一个渠道。同一渠道可以承接多个厂商。"
              : isGrants
                ? "授权限定个人 Key 的可选范围，模型访问权限与用途限制仍生效。"
                : "审批仅适用于通过 Provider 账号核验的远程 Host。请先核对实际部署。"
          }}
        </p>
      </div>
      <button :disabled="busy" aria-label="刷新" @click="refresh"><Refresh /></button>
      <button
        v-if="isKeys && !goal"
        class="primary"
        :disabled="
          busy || !!secret || !Object.keys(choices).length || keys.length >= 32
        "
        @click="edit()"
      >
        <Plus />创建 Key
      </button>
    </header>
    <p v-if="error && !editing" class="llm-warning" role="alert">{{ error }}</p>
    <template v-if="isKeys">
      <button v-if="goal && !secret && !editing" :disabled="busy" @click="resume()">
        返回 {{ goal.model || purpose }}
      </button>
      <section v-if="secret" class="one-time" role="status">
        <strong>请立即保存，明文只显示一次</strong>
        <p>仅用于模型调用和模型发现。妥善保管，遗失后请立即撤销。</p>
        <div class="delivery">
          <code>{{ visible ? secret : "xllm_••••••••••••••••••••••••••" }}</code>
          <button @click="visible = !visible">{{ visible ? "隐藏" : "显示" }}</button>
          <CopyValue :value="secret" label="个人 Key" /><button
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
          <button class="primary" @click="resume(delivered)">
            我已保存，{{
              goal.destination === "playground" ? "继续试用" : "继续配置客户端"
            }}
          </button>
        </footer>
        <footer v-else-if="delivered">
          <router-link
            :to="{
              path: '/llm/guide',
              query: {
                keyId: delivered.keyId,
                maker:
                  preferred.length && Object.keys(delivered.assignments).length === 1
                    ? Object.keys(delivered.assignments)[0]
                    : undefined
              }
            }"
            >配置客户端</router-link
          >
          <button v-if="trialModel(delivered)" @click="play(delivered)">
            进入 Playground
          </button>
        </footer>
      </section>
      <p v-if="!busy && !error && !Object.keys(choices).length" class="notice">
        暂无可分配渠道。请联系平台管理员为账号授权，并核对目录中模型的厂商和渠道映射。
      </p>
      <article v-for="key in goal ? [] : keys" :key="key.keyId">
        <header>
          <div>
            <h3>{{ key.name }}</h3>
            <p v-if="!busy && !error && missingCount(key)" class="llm-warning">
              {{
                missingCount(key) === Object.keys(key.assignments).length
                  ? "当前没有可用模型"
                  : "部分厂商不可用"
              }}
              · 请核对授权和渠道分配
            </p>
            <p>
              {{ Object.keys(key.assignments).length }} 个厂商 ·
              {{ new Set(Object.values(key.assignments)).size }} 个渠道 ·
              {{ covered(key.assignments).length }} 个当前可访问模型
            </p>
            <code>{{ key.keyId }}</code> <CopyValue :value="key.keyId" label="Key ID" />
          </div>
          <button :disabled="busy || !!secret" @click="edit(key)">编辑分配</button>
        </header>
        <div v-for="(id, maker) in key.assignments" :key="maker" class="relation">
          <strong>{{ makerName(maker) }}</strong>
          <span>→ {{ channelName(id) }}</span
          ><span>{{ models(maker, id).join(" · ") || "当前不可用" }}</span>
        </div>
        <footer>
          签发于 {{ new Date(key.createdAt).toLocaleString() }}
          <button v-if="trialModel(key)" @click="play(key)">进入 Playground</button
          ><router-link
            :to="{
              path: '/llm/guide',
              query: { keyId: key.keyId }
            }"
            >接入客户端</router-link
          >
          <button class="revoke" :disabled="busy || !!secret" @click="revoke(key)">
            永久撤销
          </button>
        </footer>
      </article>
      <p v-if="!keys.length && !busy">
        尚未创建个人 Key。可为不同客户端分配独立的渠道组合。
      </p>
      <aside>
        渠道忙时不会切换到其他渠道。厂商后续新增的模型在授权、上架且渠道支持时自动可用。每人最多
        32 把有效 Key。清空平台登录 Key 会暂停个人 Key，重新签发登录 Key 仅恢复未撤销的
        Key。
      </aside>
      <ElDrawer
        v-model="editing"
        size="min(580px,100%)"
        :title="prior ? '编辑分配' : '创建个人 API Key'"
        :close-on-click-modal="false"
        :show-close="!busy"
        :close-on-press-escape="!busy"
        @close="closeGoal"
      >
        <form
          id="key-assignment"
          class="consumer"
          @keydown.enter="
            ($event.target as HTMLElement).tagName === 'INPUT' &&
            $event.preventDefault()
          "
          @submit.prevent="save"
        >
          <label
            >名称<input
              v-model="name"
              :disabled="busy"
              required
              maxlength="64"
              placeholder="例如 My Coding Key"
          /></label>
          <div v-if="goal" class="review">
            <b>本次目标 · {{ focus }} · {{ purpose }}</b>
            <p v-if="goal.model">
              为 {{ targetMaker }} 选择一个支持该模型的渠道。也可以额外分配其他厂商。
            </p>
            <p v-else-if="groups.length">请选择覆盖当前接入范围的模型分组。</p>
            <p v-else>
              请选择{{
                targetMaker ? "该厂商的" : "一个或多个厂商的"
              }}渠道，至少覆盖一个符合当前接入条件的模型。
            </p>
          </div>
          <button
            v-if="prior && groups.length && !replacing"
            type="button"
            @click="replacing = true"
          >
            使用模型分组调整分配
          </button>
          <fieldset
            v-if="groups.length && (!prior || replacing)"
            class="groups"
            :disabled="busy"
          >
            <legend>模型分组</legend>
            <label
              v-for="g in groups"
              :key="g.id"
              class="group-option"
              :class="{ chosen: group?.id === g.id }"
            >
              <input
                type="radio"
                name="model-group"
                :value="g.name"
                :checked="group?.id === g.id"
                @change="group = g"
              />
              <span>
                <strong>{{ g.name }}</strong
                ><span v-if="g.recommended" class="recommended">推荐</span>
                <small>{{ Object.keys(g.routes).map(makerName).join(" · ") }}</small>
                <small v-if="g.description">{{ g.description }}</small>
              </span>
              <span class="model-count">{{ g.count }} 个模型</span>
            </label>
            <label class="group-option" :class="{ chosen: !group }">
              <input
                type="radio"
                name="model-group"
                value=""
                :checked="!group"
                @change="customize"
              />
              <span><strong>自定义分配</strong><small>自行选择厂商和渠道</small></span>
            </label>
          </fieldset>
          <template v-if="!group">
            <fieldset v-if="targetMaker" :disabled="busy">
              <legend>{{ makerName(targetMaker) }} · 选择一个渠道</legend>
              <p
                v-if="
                  assignment[targetMaker] &&
                  !models(targetMaker, assignment[targetMaker]).length
                "
                class="llm-warning"
              >
                原渠道 {{ assignment[targetMaker] }} 当前不可用，请更换渠道。
              </p>
              <label
                v-for="id in allowed(targetMaker)"
                :key="id"
                class="channel-choice"
                :class="{ chosen: assignment[targetMaker] === id }"
              >
                <input
                  v-model="assignment[targetMaker]"
                  type="radio"
                  :disabled="!permitted(targetMaker, id)"
                  :name="targetMaker"
                  :value="id"
                />
                <span
                  >{{ channelName(id)
                  }}<small
                    >{{ models(targetMaker, id).join(" · ") }}
                    {{
                      !permitted(targetMaker, id)
                        ? " · 不支持 " + (goal?.model || purpose)
                        : ""
                    }}</small
                  ></span
                >
              </label>
            </fieldset>
            <details
              v-if="optionalMakers.length"
              :open="!targetMaker"
              class="other-makers"
            >
              <summary>
                {{ targetMaker ? "添加其他模型厂商（可选）" : "厂商与渠道" }}
              </summary>
              <div class="maker-grid">
                <label v-for="maker in optionalMakers" :key="maker">
                  <span>{{ makerName(maker) }}</span>
                  <select
                    :aria-label="maker + ' 渠道'"
                    :disabled="busy"
                    :value="Object.hasOwn(assignment, maker) ? assignment[maker] : ''"
                    @change="assign(maker, ($event.target as HTMLSelectElement).value)"
                  >
                    <option value="">不分配</option>
                    <option
                      v-if="
                        Object.hasOwn(assignment, maker) &&
                        assignment[maker] &&
                        !models(maker, assignment[maker]).length
                      "
                      :value="assignment[maker]"
                      disabled
                    >
                      {{ assignment[maker] }} · 已失效
                    </option>
                    <option v-for="id in allowed(maker)" :key="id" :value="id">
                      {{ channelName(id) }} · {{ models(maker, id).length }} 个模型
                    </option>
                  </select>
                </label>
              </div>
              <p
                v-if="
                  optionalMakers.some(
                    (m) => Object.hasOwn(selected, m) && !models(m, selected[m]).length
                  )
                "
                class="llm-warning"
              >
                部分渠道已失效，请更换渠道或选择不分配。
              </p>
            </details>
          </template>
          <details v-if="editing" v-show="reviewRows.length" class="route-review" open>
            <summary>
              <strong>模型及渠道</strong>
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
                <span>{{ channelName(row.channel) }}</span>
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
              </template>
            </div>
            <label v-if="hasModelNames" class="id-toggle">
              <input v-model="showModelIds" type="checkbox" />显示模型 ID
            </label>
          </details>
          <small v-if="destinations.length" class="key-note">
            <template v-if="group">分组变更不会改写已签发 Key 的渠道。</template
            >可用模型随授权和目录变化。
          </small>
        </form>
        <template #footer
          ><p v-if="error" role="alert" class="llm-warning">{{ error }}</p>
          <p
            v-else-if="goal && !coversRequest(requiredModels, choices, selected)"
            role="status"
          >
            还需选择一个覆盖当前接入范围的渠道
          </p>
          <div class="consumer key-actions">
            <button type="button" :disabled="busy" @click="editing = false">取消</button
            ><button
              class="primary"
              type="submit"
              form="key-assignment"
              :disabled="busy || !valid"
            >
              {{ prior ? "确认修改" : "签发并显示一次" }}
            </button>
          </div></template
        ></ElDrawer
      >
    </template>
    <template v-else-if="isGrants">
      <form @submit.prevent="grant()">
        <label
          >平台用户 ID<input v-model.trim="owner" required :disabled="busy" /></label
        ><button :disabled="busy">读取授权</button>
      </form>
      <article v-if="access && loaded === owner">
        <h3>{{ loaded }} · {{ access.channels.length }} 个渠道</h3>
        <label v-for="(label, id) in channelLabels" :key="id" class="check"
          ><input v-model="access.channels" type="checkbox" :value="id" />{{ label }}
          <code>{{ id }}</code></label
        >
        <button class="primary" :disabled="busy" @click="grant(true)">保存授权</button>
      </article>
    </template>
    <template v-else>
      <form @submit.prevent="approve()">
        <label
          >Provider 用户 ID<input v-model.trim="form.providerUserId" required
        /></label>
        <label
          >Host Key<input v-model.trim="form.hostKey" required maxlength="128"
        /></label>
        <label>Host 局部渠道 ID<input v-model="form.apiProvider" required /></label>
        <label
          >全局 API 渠道<select v-model="form.definitionId" required>
            <option v-for="(label, id) in channelLabels" :key="id" :value="id">
              {{ label }} · {{ id }}
            </option>
          </select></label
        >
        <button
          class="primary"
          :disabled="!remote || busy || !validId(form.apiProvider)"
        >
          批准关联
        </button>
      </form>
      <article v-for="a in remote?.approvals" :key="JSON.stringify(a)">
        <header>
          <div>
            <h3>{{ a.hostKey }} / {{ a.apiProvider }} → {{ a.definitionId }}</h3>
            <code>{{ a.providerUserId }}</code>
          </div>
          <button :disabled="busy" @click="approve(a)">撤回</button>
        </header>
      </article>
      <p v-if="remote && !remote.approvals.length">尚未批准任何远程渠道。</p>
    </template>
  </section>
</template>
<style scoped>
.other-makers > summary {
  font-weight: 600;
  cursor: pointer;
}
.other-makers[open] > summary {
  margin-bottom: 12px;
}
.channel-choice:has(input:disabled) {
  color: var(--rv-text-secondary);
  cursor: not-allowed;
  background: var(--rv-bg);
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
.consumer {
  max-width: 1000px;
  display: grid;
  gap: 18px;
  overflow-wrap: anywhere;
  font-size: 14px;
}
.consumer header,
.consumer footer,
.consumer form:not(.consumer) {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.consumer header > div {
  flex: 1;
  min-width: min(240px, 100%);
}
.consumer h2,
.consumer h3,
.consumer p {
  margin: 0;
}
.consumer h3 {
  font-size: 16px;
}
.consumer p,
.consumer footer,
.consumer aside,
.consumer small {
  color: var(--rv-text-secondary);
  line-height: 1.7;
}
.consumer p,
.consumer code {
  margin-top: 6px;
}
.consumer article,
.one-time,
.consumer form:not(.consumer),
.notice {
  padding: 20px;
  border: 1px solid var(--rv-border);
  border-radius: 14px;
  background: var(--rv-surface);
}
.consumer form:not(.consumer) {
  align-items: end;
}
.consumer label {
  display: grid;
  gap: 8px;
  min-width: 0;
  flex: 1 1 160px;
}
.consumer .check {
  display: flex;
  align-items: center;
  margin: 18px 0;
}
.consumer button,
.consumer input:not([type="checkbox"], [type="radio"]),
.consumer select {
  box-sizing: border-box;
  border: 1px solid var(--rv-border);
  background: var(--rv-surface);
  color: inherit;
  border-radius: 8px;
  min-height: 38px;
  padding: 8px 12px;
  font: inherit;
  min-width: 0;
  max-width: 100%;
}
.consumer button {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
}
.consumer button:disabled {
  opacity: 0.5;
  cursor: default;
}
.consumer svg {
  width: 16px;
}
.consumer button.primary {
  color: white;
  background: #5047d7;
  border-color: #5047d7;
}
.consumer footer,
.relation {
  margin-top: 16px;
  padding-top: 16px;
  border-top: 1px solid var(--rv-border);
}
.relation {
  display: grid;
  grid-template-columns: 1fr 1.4fr 2fr;
  gap: 12px;
}
.consumer a {
  color: var(--el-color-primary);
}
.one-time {
  border-color: var(--el-color-primary);
}
.consumer code {
  font-size: 13px;
}
@media (max-width: 580px) {
  .relation {
    grid-template-columns: 1fr;
  }
  .consumer label {
    flex-basis: 100%;
  }
}
.groups {
  border: 0;
  padding: 0;
}
.groups legend {
  padding: 0;
  font-weight: 600;
}
.consumer .group-option {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 9px;
  padding: 12px 16px;
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  cursor: pointer;
}
.group-option > span:first-of-type {
  flex: 1;
  min-width: 0;
}
.group-option small {
  display: block;
  margin-top: 3px;
  font-size: 13px;
}
.group-option:hover {
  border-color: var(--rv-primary);
}
.group-option:focus-within {
  outline: 2px solid var(--rv-primary);
  outline-offset: 2px;
}
.recommended {
  color: var(--rv-primary);
  font-size: 12px;
  margin-left: 10px;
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
.maker-grid {
  display: grid;
  gap: 10px;
}
.maker-grid label {
  grid-template-columns: minmax(0, 1fr) minmax(0, 2fr);
  align-items: center;
}
.group-option.chosen,
.channel-choice.chosen {
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
  color: var(--rv-primary);
}
.channel-choice small {
  display: block;
}
fieldset {
  min-width: 0;
  margin: 0;
  border: 1px solid var(--rv-border);
  padding: 12px;
  border-radius: 12px;
}
.channel-choice:has(input:disabled) {
  opacity: 0.65;
  cursor: not-allowed;
}
.consumer .channel-choice {
  display: flex;
  align-items: center;
  padding: 11px;
  border: 1px solid var(--rv-border);
  border-radius: 9px;
  margin: 8px 0;
  cursor: pointer;
}
.consumer input[type="radio"] {
  accent-color: var(--rv-primary);
  width: 16px;
  height: 16px;
  margin: 0;
  flex: none;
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
summary {
  cursor: pointer;
}
</style>
