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
import { initialChoices, requestedAssignments, type KeySeed } from "./keys";
import { computed, ref, onMounted, inject, onBeforeUnmount } from "vue";
import { ElDrawer } from "element-plus";
import { Plus, Refresh } from "@element-plus/icons-vue";
import {
  useKeys,
  issued,
  personal,
  approvals,
  channelReview,
  type PersonalKey
} from "./keys";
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
  resumeIssue?: boolean;
  intent?: ConnectionIntent;
  base: string;
  mode: "keys" | "remote-approvals";
}>();
const {
  keys,
  choices,
  error,
  busy,
  run,
  request,
  load,
  groupGap,
  defaults,
  authorization,
  membership: liveGroup
} = useKeys(props.base);
const isKeys = props.mode === "keys";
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
  prior = ref<PersonalKey>();
const channelLabels = ref<Record<string, string>>({});
const strict = inject("requireQualifiedChannels", ref(false));
const remote = ref<z.infer<typeof approvals>>();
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
const makerName = (maker: string) =>
  identityLabel(session.catalog.value?.providerDisplayNames?.[maker], maker);
const channelName = (id: string) => identityLabel(choices.value[id]?.displayName, id);
const currentUser = llmIdentity.current.value?.userId ?? "";
const membership = computed(() =>
  demo ? demo.groups.groupFor(currentUser) : liveGroup.value
);
const groupTitle = computed(() =>
  membership.value
    ? membership.value.name + (membership.value.enabled ? "" : " · 已停用")
    : "未分配"
);
const selected = ref<Record<string, string>>({});
let reviewedVersion = "";
const options = computed(() =>
  [...routesByMaker.value].sort((a, b) => b[1].size - a[1].size)
);
const conflicts = computed(() => options.value.filter(([, r]) => r.size > 1));
const singles = computed(() => options.value.filter(([, r]) => r.size === 1));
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
const changed = computed(
  () =>
    !!prior.value &&
    JSON.stringify(prior.value.assignments) !== JSON.stringify(selected.value)
);
const lost = computed(() =>
  prior.value
    ? covered(prior.value.assignments).filter(
        (m) => !covered(selected.value).includes(m)
      )
    : []
);
let editingVersion = 0;
const destinations = computed(() => [
  ...new Set(Object.values(selected.value).filter(Boolean))
]);
const valid = computed(
  () =>
    !!name.value.trim() &&
    ((!!prior.value && !changed.value) ||
      (!missing.value.length &&
        reviewRows.value.length > 0 &&
        reviewRows.value.length <= 100 &&
        (!goal || coversRequest(requiredModels.value, choices.value, selected.value))))
);
const models = (maker: string, id: string) =>
  routesByMaker.value.get(maker)?.get(id) ?? [];
const reviewLimit = 4;
const showModelIds = ref(false);
const reviewRows = computed(() =>
  Object.entries(selected.value)
    .filter(([, id]) => !!id)
    .map(([maker, channel]) => ({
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
function edit(key?: PersonalKey) {
  editingVersion = demo?.groups.version ?? 0;
  reviewedVersion = authorization.value;
  selected.value = key
    ? { ...key.assignments }
    : initialChoices(choices.value, defaults.value);
  showModelIds.value = false;
  preferred.value = [];
  prior.value = key;
  name.value = key?.name ?? "";
  editing.value = true;
  error.value = "";
}
function save() {
  if (!valid.value || busy.value) return;
  const pendingName = name.value.trim();
  const assignments = { ...selected.value };
  const key = prior.value;
  if (changed.value && key) {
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
    const current = targetMaker.value;
    await Promise.all([load(), goal && session.load(true, true)]);
    if (
      reviewedVersion !== authorization.value ||
      pendingName !== name.value.trim() ||
      JSON.stringify(assignments) !== JSON.stringify(selected.value) ||
      session.availability.value !== "enabled" ||
      !valid.value ||
      current !== targetMaker.value ||
      (!key && keys.value.length >= 32) ||
      (demo && demo.groups.version !== editingVersion)
    ) {
      reviewedVersion = authorization.value;
      editingVersion = demo?.groups.version ?? 0;
      error.value = "模型或渠道资格已变化，或已达 Key 上限。请核对分配后再签发。";
      return;
    }
    const value = await request(key ? "/keys/" + key.keyId + "/configure" : "/keys", {
      name: pendingName,
      ...(!key || changed.value ? { assignments, authorization: reviewedVersion } : {}),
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
    remote.value = approvals.parse(await request("/supply/approvals"));
  });
}
onMounted(() => {
  const seed = props.seed,
    returning = props.resumeIssue;
  if (seed || returning) emit("consumed");
  if (goal) {
    void run(async () => {
      await load();
      const maker = targetMaker.value;
      if (
        (maker ? !routesByMaker.value.has(maker) : !routesByMaker.value.size) ||
        keys.value.length >= 32
      ) {
        error.value =
          keys.value.length >= 32
            ? "已达 32 把 Key 上限。请先检查已有 Key。"
            : "当前接入范围暂无可用渠道，请返回核对授权和用途。";
        return;
      }
      edit();
      name.value = ((maker ? focus.value + " · " : "") + purpose.value).slice(0, 64);
    });
    return;
  }
  if (!seed) {
    if (returning) {
      void run(async () => {
        await load();
        if (
          !groupGap.value &&
          keys.value.length < 32 &&
          Object.keys(choices.value).length
        )
          edit();
      });
      return;
    }
    refresh();
    return;
  }
  void run(async () => {
    await load();
    const proposed = requestedAssignments(seed, choices.value);
    if (!Object.keys(proposed).length || keys.value.length >= 32) {
      error.value = "暂无可用分配或已达 Key 上限，请刷新核对。";
      return;
    }
    edit();
    Object.assign(selected.value, proposed);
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
const reviewData = ref<z.infer<typeof channelReview>>();
const reviewError = ref("");
const review = computed(() => reviewData.value?.apiProviders[form.value.apiProvider]);
function selectReview(key: string) {
  const target = reviewData.value?.apiProviders[key];
  form.value.hostKey = reviewData.value?.hostKey ?? "";
  form.value.apiProvider = key;
  form.value.definitionId = target?.definitionId ?? "";
}
async function readReview(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  reviewData.value = undefined;
  selectReview("");
  reviewError.value = "";
  try {
    if (!file || file.size > 4194304) throw new Error();
    reviewData.value = channelReview.parse(JSON.parse(await file.text()));
    selectReview(Object.keys(reviewData.value.apiProviders)[0] ?? "");
    if (!review.value) throw new Error();
  } catch {
    reviewError.value =
      "请使用新版 Host 的 --check --channel-review 输出（最多 4 MiB），仅接受已绑定渠道的 Provider 接入。";
  }
}
function sampleReview() {
  const definitionId = Object.keys(channelLabels.value)[0];
  const def = demo?.data.value.directory.apiProviders[definitionId];
  if (!def) return;
  reviewData.value = {
    schemaVersion: 1,
    authenticationMode: "provider",
    hostKey: "lab-demo",
    providers: {},
    apiProviders: {
      demo: {
        definitionId,
        definitionRevision: def.definitionRevision,
        authentication: def.authentication,
        addressMode: def.addressMode,
        modelMapping: def.modelMapping,
        endpointDigest: "1".repeat(64),
        fingerprint: "v1:" + "2".repeat(64)
      }
    }
  };
  form.value.providerUserId = "demo-supplier";
  reviewError.value = "";
  selectReview("demo");
}
function approve(item?: typeof form.value) {
  if (!remote.value || (strict.value && !item && !review.value)) return;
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
        ...(item
          ? {
              providerUserId: item.providerUserId,
              hostKey: item.hostKey,
              apiProvider: item.apiProvider,
              definitionId: item.definitionId
            }
          : { ...form.value, ...(strict.value ? { review: review.value } : {}) }),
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
          {{ isKeys ? "我的消费 Key" : "可信远程渠道" }}
        </h2>
        <p>
          {{
            isKeys
              ? "所属分组 · " +
                groupTitle +
                " · " +
                groupCount +
                " 个授权型号。各 Key 可独立选择渠道。"
              : "审批仅适用于通过 Provider 账号核验的远程 Host。请先核对实际部署。"
          }}
        </p>
      </div>
      <button :disabled="busy" aria-label="刷新" @click="refresh"><Refresh /></button>
      <button
        v-if="isKeys && !goal && !groupGap"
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
        已达 32 把 Key 上限，请先核对现有 Key。
      </p>
      <p v-else-if="!busy && !error && !Object.keys(choices).length" class="notice">
        当前分组没有可用模型。请联系管理员核对用户组与渠道映射。
      </p>
      <article v-for="key in goal ? [] : keys" :key="key.keyId">
        <header>
          <div>
            <h3>{{ key.name }}</h3>
            <p>
              {{ Object.keys(key.assignments).length }} 个厂商 ·
              {{ new Set(Object.values(key.assignments)).size }} 个渠道 ·
              {{ covered(key.assignments).length }} 个当前可访问模型
            </p>
            <code>{{ key.keyId }}</code> <CopyValue :value="key.keyId" label="Key ID" />
          </div>
          <button :disabled="busy || !!secret" @click="edit(key)">编辑</button>
        </header>
        <p v-for="maker in key.unavailable" :key="maker" class="llm-warning">
          {{ makerName(maker) }} 原渠道授权已移除，请编辑 Key 重新选择。
        </p>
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
      <p v-if="!keys.length && !busy && !groupGap">
        尚未创建个人 Key。可为不同客户端分别创建 Key。
      </p>
      <aside>
        渠道忙时不会切换到其他渠道。用户组增加厂商后，可编辑 Key
        补选。渠道改变时请新建客户端会话。每人最多 32 把有效 Key。清空平台登录 Key
        会暂停个人 Key，重新签发登录 Key 仅恢复未撤销的 Key。
      </aside>
      <ElDrawer
        v-model="editing"
        size="min(580px,100%)"
        :title="prior ? '编辑个人 API Key' : '创建个人 API Key'"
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
            <p>创建后返回原任务。请核对本次 Key 的模型和渠道。</p>
          </div>
          <div class="review">
            <strong>所属分组 · {{ groupTitle }}</strong>
            <p>
              用户组授权 {{ groupCount }} 个型号。每个厂商选择一个渠道。{{
                !destinations.length ? "当前没有可用模型。" : ""
              }}
            </p>
          </div>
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
                  ><b>{{ choices[id].displayName }}</b>
                  <small v-if="defaults[maker] === id">默认</small>
                  <small>{{
                    ids
                      .map(
                        (m) =>
                          modelLabel(m) +
                          (session.catalog.value?.playgroundModels.includes(m)
                            ? ""
                            : " · 仅编码")
                      )
                      .join("、")
                  }}</small>
                </span>
              </label>
            </template>
          </div>
          <details v-if="singles.length" class="single-routes" :open="!!prior">
            <summary>调整厂商范围 · {{ singles.length }} 个厂商只有一个渠道</summary>
            <label v-for="[maker, routes] in singles" :key="maker" class="key-choice">
              <input
                type="checkbox"
                :checked="Object.hasOwn(selected, maker)"
                @change="include(maker, ($event.target as HTMLInputElement).checked)"
              />
              <span
                >{{ makerName(maker) }} · {{ channelName([...routes.keys()][0]) }}</span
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
            渠道变更后，请在外部客户端中另开会话。
          </small>
        </form>
        <template #footer
          ><p v-if="error" role="alert" class="llm-warning">{{ error }}</p>
          <p
            v-else-if="goal && !coversRequest(requiredModels, choices, selected)"
            role="status"
          >
            请联系管理员核对目标模型的分组授权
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
    <template v-else>
      <form @submit.prevent="approve()">
        <label
          >Provider 用户 ID<input v-model.trim="form.providerUserId" required
        /></label>
        <div v-if="strict" class="review-card">
          <b>核对 Host 接入配置</b>
          <p>
            在资源机运行 <code>--check --channel-review</code>，只选择脱敏
            JSON。确认后仅提交所选渠道的映射与摘要，不包含地址或 Key。
          </p>
          <button v-if="demo" class="llm-button" type="button" @click="sampleReview">
            载入模拟核对摘要
          </button>
          <input
            v-else
            type="file"
            accept=".json"
            aria-label="接入核对摘要"
            @change="readReview"
          />
          <p v-if="reviewError" role="alert">{{ reviewError }}</p>
          <label v-if="reviewData"
            >本地渠道 · {{ reviewData.hostKey }}
            <select
              :value="form.apiProvider"
              @change="selectReview(($event.target as HTMLSelectElement).value)"
            >
              <option v-for="(_, id) in reviewData.apiProviders" :key="id" :value="id">
                {{ id }}
              </option>
            </select>
          </label>
          <template v-if="review">
            <p>
              {{ channelLabels[review.definitionId] || "未知全局渠道" }} ·
              {{ review.definitionId }} · v{{ review.definitionRevision }}
            </p>
            <p>
              {{ review.addressMode === "fixed" ? "固定地址" : "Host 指定地址" }} ·
              {{ review.authentication }}
            </p>
            <code v-for="(up, m) in review.modelMapping" :key="m"
              >{{ m }} → {{ up }}</code
            >
            <p>接入配置指纹</p>
            <code>{{ review.fingerprint }}</code>
            <small
              >请与供给方独立核对真实出口及指纹。批准后需重连，审批不能证明网关内部使用了哪个账号。</small
            >
          </template>
        </div>
        <template v-else>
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
        </template>
        <button
          class="primary"
          :disabled="
            !remote ||
            busy ||
            !validId(form.apiProvider) ||
            (strict && (!review || !channelLabels[form.definitionId]))
          "
        >
          批准关联
        </button>
      </form>
      <article v-for="a in remote?.approvals" :key="JSON.stringify(a)">
        <header>
          <div>
            <h3>{{ a.hostKey }} / {{ a.apiProvider }} → {{ a.definitionId }}</h3>
            <code>{{ a.providerUserId }}</code>
            <p v-if="strict && !a.review">旧审批未核验指纹，请撤回并重新批准</p>
            <details v-else-if="a.review" class="review-card">
              <summary>已批准 v{{ a.review.definitionRevision }} · 重连后核验</summary>
              <code>{{ a.review.fingerprint }}</code>
            </details>
          </div>
          <button :disabled="busy" @click="approve(a)">撤回</button>
        </header>
      </article>
      <p v-if="remote && !remote.approvals.length">尚未批准任何远程渠道。</p>
    </template>
  </section>
</template>
<style scoped>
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

.review-card {
  display: grid;
  gap: 8px;
  min-width: 0;
  grid-column: 1/-1;
  overflow-wrap: anywhere;
}
.review-card code {
  display: block;
  white-space: normal;
  overflow-wrap: anywhere;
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
summary {
  cursor: pointer;
}
</style>
