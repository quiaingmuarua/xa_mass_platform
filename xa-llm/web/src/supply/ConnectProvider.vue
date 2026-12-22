<script setup lang="ts">
import { nextTick, computed, ref, shallowRef, inject, watch } from "vue";
import { ElDrawer } from "element-plus";
import { useRouter } from "vue-router";
import { useJourney } from "../shared/journey";
import { coversService, type ModelGroup } from "../consumption/groups";
import { parsePolicy } from "../consumption/policy";
import { resourceLink } from "../pages";
import { llmIdentity } from "../identity";
import { demoKey } from "../preview/key";
import {
  useKeys,
  eligible,
  requestedAssignments,
  type KeySeed
} from "../consumption/keys";
import { presets } from "./references";
import { label, type Start } from "./onboarding";
import { prepareAccountChannel, sameMapping, type Directory } from "./definitions";
import { states, SupplyFailure, type Management, type EditSupply } from "./managed";
import type { Model } from "../shared/observations";
import RegisterService, { type ServiceDraft } from "./RegisterService.vue";
import Publication from "../reference/Publication.vue";
import SupplyEditor, { type AccountDraft } from "./SupplyEditor.vue";
const props = defineProps<{
  directory: Directory;
  view: Management;
  start: Start;
  base: string;
  catalog: Model[];
  personal: boolean;
}>();
const emit = defineEmits<{
  close: [];
  magpie: [];
  refresh: [];
  changed: [Directory];
  updated: [Management];
  issue: [KeySeed];
}>();
const router = useRouter();
const demo = inject(demoKey, null);
const { busy, error, keys, choices, request, load, run } = useKeys(props.base);
const stage = ref<"create" | "register" | "status" | "link" | "account">("account");
const firstChannel = !Object.values(props.directory.apiProviders).some(
  (c) => c.addressMode === "fixed"
);
const target = shallowRef<{ local?: string; definition?: string }>({});
const selected = ref("");
const installed = computed(() =>
  Object.entries(props.view.apiProviders).filter(
    ([, c]) => c.definitionId === selected.value
  )
);
const resume = shallowRef<{ channel?: string; definition?: string }>();
const drafts = new Map<string, ServiceDraft>();
const accounts = new Map<string, AccountDraft>();
const draftId = computed(() =>
  JSON.stringify([target.value.local, target.value.definition])
);
const action = shallowRef<EditSupply>();
const channel = ref("");
const id = ref("");
// A not-yet-installed channel has a provisional local ID, never an implicit Host write.
const localIds = new Map<string, string>();
const pending = shallowRef<{
  target: Management["apiProviders"][string];
  prepare: (signal: AbortSignal) => Promise<Management>;
}>();
const route = computed(
  () => pending.value?.target ?? props.view.apiProviders[channel.value]
);
const defId = computed(() => route.value?.definitionId);
const def = computed(() =>
  defId.value ? props.directory.apiProviders[defId.value] : undefined
);
const instance = computed(() => props.view.providers[id.value]);
const name = computed(() => def.value?.displayName || channel.value);
const candidates = computed(() =>
  Object.keys(route.value?.modelMapping ?? {}).filter(
    (m) => !props.personal || (def.value && Object.hasOwn(def.value.modelMapping, m))
  )
);
const service = computed(() =>
  presets.find(
    (p) => p.endpoint === route.value?.endpoint && p.auth === route.value.authentication
  )
);
const missing = computed(() =>
  props.personal
    ? candidates.value.filter((m) => !props.directory.actualModels[m]?.modelProvider)
    : []
);
const offered = computed(() =>
  !props.personal
    ? candidates.value
    : candidates.value.filter((m) => !!props.directory.actualModels[m]?.modelProvider)
);
const versionDiff = computed(
  () => !!def.value && route.value.definitionRevision !== def.value.definitionRevision
);
const seed = computed(() => ({
  channel: defId.value ?? "",
  models: instance.value?.models ?? []
}));
const canIssue = computed(
  () => Object.keys(requestedAssignments(seed.value, choices.value)).length > 0
);
const matches = computed(() =>
  keys.value.flatMap((key) => {
    const offered = seed.value.models.filter(
      (m) => eligible(key, choices.value, m) === defId.value
    );
    const byMaker = new Map<string, string>();
    for (const model of offered) {
      const maker = choices.value[defId.value!]?.models[model];
      if (maker && !byMaker.has(maker)) byMaker.set(maker, model);
    }
    return byMaker.size ? [{ key, byMaker }] : [];
  })
);
const journey = useJourney();
const models = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
const linkOptions = computed(() =>
  Object.entries(props.directory.apiProviders).filter(
    ([, d]) =>
      d.endpoint === route.value.endpoint &&
      d.authentication === route.value.authentication &&
      sameMapping(d.modelMapping, route.value.modelMapping)
  )
);
function pick() {
  stage.value = "account";
  pending.value = undefined;
  action.value = undefined;
  channel.value = "";
  target.value = {};
  selected.value = "";
  id.value = "";
}
function register(opts: typeof target.value) {
  target.value = opts;
  stage.value = "register";
}
function local(key: string) {
  pending.value = undefined;
  channel.value = key;
  const c = route.value;
  selected.value = c.definitionId ?? "";
  if (props.personal && !c.definitionId) {
    stage.value = "link";
    return;
  }
  stage.value = "account";
}
function global(id: string) {
  const definition = props.directory.apiProviders[id];
  if (!definition || definition.addressMode !== "fixed") return pick();
  pick();
  selected.value = id;
  if (installed.value.length === 1) return local(installed.value[0][0]);
  if (
    installed.value.length ||
    !definition.endpoint ||
    definition.authentication === "none"
  )
    return;
  const localId = localIds.get(id) ?? crypto.randomUUID();
  localIds.set(id, localId);
  const host = props.view;
  const revision = props.directory.revision;
  channel.value = localId;
  pending.value = {
    target: {
      definitionId: id,
      definitionRevision: definition.definitionRevision,
      endpoint: definition.endpoint,
      authentication: definition.authentication,
      modelMapping: definition.modelMapping
    },
    prepare(signal) {
      if (
        host.revision !== props.view.revision ||
        revision !== props.directory.revision ||
        Object.hasOwn(host.apiProviders, localId)
      )
        throw new SupplyFailure("revision_conflict");
      return prepareAccountChannel(
        props.base,
        signal,
        demo,
        host,
        localId,
        id,
        definition
      );
    }
  };
}
function selectChannel(id?: string) {
  if (id === undefined) return pick();
  if (id) return global(id);
  resume.value = {
    channel: pending.value ? undefined : channel.value,
    definition: target.value.definition || selected.value
  };
  stage.value = "create";
}
function cancelCreation() {
  if (firstChannel && !resume.value) return emit("close");
  const previous = resume.value;
  resume.value = undefined;
  if (previous?.channel) local(previous.channel);
  else if (previous?.definition) global(previous.definition);
  else pick();
}
async function created(id: string, subset: string[]) {
  // Use the acknowledged directory snapshot, including any new makers.
  await nextTick();
  resume.value = undefined;
  global(id);
  inherit(subset);
}
function inherit(subset: string[]) {
  if (channel.value)
    accounts.set(channel.value, {
      id: crypto.randomUUID(),
      count: 1,
      usage: service.value?.usage ?? "",
      models: subset.filter((m) => offered.value.includes(m))
    });
}
if (props.start.channel) local(props.start.channel);
else if (props.start.definition) {
  global(props.start.definition);
  if (props.start.models && pending.value) inherit(props.start.models);
} else if (firstChannel) stage.value = "create";
function saved(v: Management, key: string) {
  emit("updated", v);
  pending.value = undefined;
  id.value = key;
  action.value = undefined;
  stage.value = "status";
}
const verified = ref<boolean>();
function anotherAccount() {
  accounts.delete(channel.value);
  verified.value = undefined;
  id.value = "";
  local(channel.value);
}
const policyGroups = shallowRef<ModelGroup[]>([]);
const granted = ref<boolean>();
const suitableGroups = computed(() =>
  (demo?.keyGroups ?? policyGroups.value).filter((g) =>
    coversService(g, seed.value, props.directory)
  )
);
function prepareGroup(create: boolean) {
  const group =
    suitableGroups.value.length === 1 ? suitableGroups.value[0].id : undefined;
  journey.openGroups?.({
    create,
    group: create ? undefined : group,
    user: llmIdentity.requireCurrent().userId,
    returnKey: true,
    service: seed.value
  });
  emit("close");
}
function refresh() {
  granted.value = undefined;
  void run(async () => {
    await load();
    if (!demo && journey.openGroups)
      policyGroups.value = parsePolicy(await request("/consumption/groups")).groups;
    granted.value = canIssue.value;
  });
}
watch(
  stage,
  () => {
    if (stage.value === "status" && props.personal && defId.value) refresh();
  },
  { flush: "post" }
);
function details(tab: "instances" | "channels") {
  void router.push(
    resourceLink(tab, props.view.hostKey, tab === "channels" ? channel.value : id.value)
  );
  emit("close");
}
</script>
<template>
  <RegisterService
    v-if="stage === 'create'"
    key="new-channel"
    :base="base"
    :directory="directory"
    :model="start.model"
    :catalog="catalog"
    :personal="personal"
    @changed="emit('changed', $event)"
    @created="created"
    @close="cancelCreation"
    @magpie="emit('magpie')"
    @refresh="emit('refresh')"
  />
  <RegisterService
    v-else-if="stage === 'register'"
    :key="draftId"
    v-bind="target"
    :draft="drafts.get(draftId)"
    :base="base"
    :view="view"
    :directory="directory"
    :model="start.model"
    :catalog="catalog"
    :personal="personal"
    @changed="emit('changed', $event)"
    @saved="
      (v, key, local) => {
        channel = local;
        drafts.delete(draftId);
        saved(v, key);
      }
    "
    @back="
      (draft, selection) => {
        drafts.set(draftId, draft);
        selectChannel(selection);
      }
    "
    @close="emit('close')"
    @refresh="emit('refresh')"
  />
  <SupplyEditor
    v-else-if="action || stage === 'account'"
    :key="action?.action ?? 'create'"
    :base="base"
    :view="view"
    :directory="directory"
    :catalog="catalog"
    :edit="action ?? { action: 'create', channel }"
    :adding="
      action
        ? undefined
        : {
            name,
            definition: channel && !defId ? undefined : selected,
            model: start.model,
            draft: accounts.get(channel),
            candidates: offered,
            description: service?.description,
            usage: service?.usage,
            setup: pending
          }
    "
    :back="!action"
    guided
    :version-diff="versionDiff"
    :definition-link="
      defId ? resourceLink('api-providers', undefined, defId) : undefined
    "
    @saved="saved"
    @previous="
      (draft, selection) => {
        accounts.set(channel, draft);
        selectChannel(selection);
      }
    "
    @verified="verified = $event"
    @close="action ? (action = undefined) : emit('close')"
    @refresh="emit('refresh')"
  >
    <template v-if="!action" #selection>
      <button v-if="!channel" class="llm-text" type="button" @click="emit('magpie')">
        接入 Magpie · 发现可用渠道
      </button>
      <label v-if="selected && !channel && installed.length > 1">
        此 Host 有多份配置
        <select
          aria-label="选择本机配置"
          value=""
          @change="local(($event.target as HTMLSelectElement).value)"
        >
          <option disabled value="">请选择生效配置</option>
          <option v-for="[key, c] in installed" :key="key" :value="key">
            {{ key }} · v{{ c.definitionRevision }} ·
            {{ Object.keys(c.modelMapping).length }} 个模型
          </option>
        </select>
      </label>
      <div v-if="missing.length" class="connect-block">
        <small>{{ missing.join("、") }} 尚未登记厂商，暂不可选。</small>
        <button
          class="llm-text"
          type="button"
          @click="
            register({ local: pending ? undefined : channel, definition: selected })
          "
        >
          补齐模型厂商
        </button>
      </div>
      <small v-if="channel && !candidates.length" class="llm-warning"
        >当前 Host 与全局渠道没有共同支持的模型，请核对采用版本。</small
      >
    </template>
    <template v-if="!action" #setup>
      <small v-if="pending">保存账号时将在 {{ view.hostKey }} 采用此渠道。</small>
      <small v-if="service?.coding" class="llm-warning"
        >仅用于编码代理，请保留客户端会话并核对订阅范围。</small
      >
    </template>
  </SupplyEditor>
  <ElDrawer
    v-else
    :model-value="true"
    class="xa-detail"
    size="min(590px,100%)"
    :title="
      stage !== 'status'
        ? '核对渠道'
        : instance?.state === 'enabled'
          ? '账号已启用'
          : instance?.state === 'disabled'
            ? '已保存，等待启用'
            : '接入进度'
    "
    :before-close="() => emit('close')"
  >
    <div class="llm connect-form">
      <div class="connect-crumb">
        {{ demo ? "本地模拟 · " : "" }}{{ view.hostKey }} / {{ name }}
      </div>
      <template v-if="stage === 'link'">
        <p>
          此本机渠道尚未关联全局定义。个人 Key
          需要全局渠道资格，关联前请停用并排空相关实例。
        </p>
        <button
          v-for="[k, d] in linkOptions"
          :key="k"
          class="llm-button"
          @click="register({ local: channel, definition: k })"
        >
          核对并关联 {{ label(d.displayName, k) }}
        </button>
        <button class="llm-button" @click="selectChannel('')">添加 API 渠道</button>
        <button class="llm-text" @click="pick">返回渠道选择</button>
      </template>
      <template v-else-if="stage === 'status' && instance">
        <section class="connect-block">
          <strong>{{ name }} · {{ states[instance.state] }}</strong>
          <small
            >{{ instance.models.length }} 个模型 ·
            {{ instance.maxParallel }} 份共享并发</small
          >
          <span>✓ 已保存账号 · 已安装 {{ instance.installedWorkers }} 条执行路由</span>
          <details>
            <summary>查看目标、账号 ID 与验证状态</summary>
            <code>账号 ID · {{ id }}</code>
            <span
              >✓ 已引用 {{ defId || "本机渠道" }}
              <template v-if="versionDiff"> · 与全局定义版本不同</template></span
            >
            <code>{{ route.endpoint }}</code>
            <small
              >上游验证 ·
              {{
                verified == null ? "未在本次流程验证" : verified ? "通过" : "未通过"
              }}。安装路由无法证明当前空闲或真实请求已成功。</small
            >
          </details>
          <div v-if="instance.state === 'disabled'" class="connect-row">
            <button
              v-if="
                instance.models.some(
                  (m) => models.get(m)?.allowed && !models.get(m)?.codingOnly
                )
              "
              class="llm-button"
              @click="action = { action: 'verify', id }"
            >
              验证上游（可选，可能计费）
            </button>
            <button class="solid-action" @click="action = { action: 'enable', id }">
              启用实例
            </button>
          </div>
          <button class="llm-text" @click="details('instances')">
            查看实例与运行观察 →
          </button>
        </section>
        <p v-if="instance.state === 'failed'" class="llm-warning">
          执行路由安装失败，请查看实例状态并核对配置。
        </p>
        <p v-else-if="!instance.models.some((m) => models.has(m))">
          已保留供给。请在部署目录上架对应模型。
        </p>
        <p v-else-if="!instance.models.some((m) => models.get(m)?.allowed)">
          本人暂无这些模型的使用资格，请联系管理员。
        </p>
        <Publication
          v-if="!demo"
          :ids="instance.models.filter((m) => !models.has(m))"
          :coding="service?.coding || undefined"
        />
        <details :open="instance.state !== 'enabled'">
          <summary>模型服务与上架条件</summary>
          <div v-for="m in instance.models" :key="m" class="connect-row">
            <b>{{ m }}</b
            ><small
              >{{
                !models.has(m)
                  ? "未上架 · 核对部署目录并重启"
                  : !models.get(m)?.allowed
                    ? "本人未获准，联系管理员"
                    : !directory.actualModels[m]?.modelProvider && personal
                      ? "请在实际模型中补齐厂商"
                      : models.get(m)?.codingOnly
                        ? "仅编码 · 请使用编码客户端"
                        : "已上架 · 通用"
              }}{{
                def && !Object.hasOwn(def.modelMapping, m) ? " · 最新渠道已不支持" : ""
              }}</small
            >
          </div>
          <small
            v-if="
              !instance.models.some(
                (m) => models.get(m)?.allowed && !models.get(m)?.codingOnly
              )
            "
            >没有本人可验证的普通模型。仅编码模型需要通过合规编码客户端验收。</small
          >
        </details>
        <template
          v-if="
            personal &&
            defId &&
            instance.state === 'enabled' &&
            instance.models.some((m) => models.get(m)?.allowed)
          "
        >
          <h3>个人消费</h3>
          <p v-if="error" role="alert" class="llm-warning">
            {{ error }} <button class="llm-text" @click="refresh">刷新核对</button>
          </p>
          <small v-else-if="busy || granted === undefined">正在核对授权…</small>
          <template v-else-if="!granted && journey.openGroups">
            <span>本人尚未获准通过此渠道使用所选模型。</span>
            <button
              v-if="suitableGroups.length"
              class="solid-action"
              @click="prepareGroup(false)"
            >
              选择已有分组
            </button>
            <button
              :class="suitableGroups.length ? 'llm-button' : 'solid-action'"
              @click="prepareGroup(true)"
            >
              创建包含此渠道的分组
            </button>
            <small>授权覆盖所选分组的完整范围，保存前可核对。</small>
          </template>
          <span v-else-if="!granted">请联系平台管理员核对模型分组。</span>
          <template v-else>
            <span>✓ 本人可使用此渠道 · {{ matches.length }} 把 Key 可用于所选模型</span>
            <button
              v-if="
                journey.openGroups &&
                instance.models.some((m) => !choices[defId!]?.models[m])
              "
              class="llm-button"
              @click="prepareGroup(!suitableGroups.length)"
            >
              核对其他模型的分组授权
            </button>
            <template v-for="{ key, byMaker } in matches" :key="key.keyId">
              <div v-for="[maker, model] in byMaker" :key="maker" class="connect-row">
                <button
                  v-if="!models.get(model)?.codingOnly"
                  class="solid-action"
                  @click="journey.play({ model, keyId: key.keyId, channel: defId })"
                >
                  试用 {{ model }}
                </button>
                <router-link
                  :to="{
                    path: '/llm/guide',
                    query: {
                      keyId: key.keyId,
                      maker,
                      client: models.get(model)?.codingOnly ? 'claude' : undefined
                    }
                  }"
                  >{{ key.name }} · {{ maker }} → 接入指南</router-link
                >
              </div></template
            >
            <button
              v-if="canIssue"
              :class="matches.length ? 'llm-button' : 'solid-action'"
              @click="emit('issue', seed)"
            >
              为此服务创建个人 API Key
            </button>
            <small v-else>尚无可分配模型，请核对上架、厂商归属及模型授权。</small>
          </template>
        </template>
        <router-link v-if="instance.enabled" :to="{ path: '/llm/usage' }"
          >查看 Usage 核对实际调用 →</router-link
        >
      </template>
      <template v-else
        >当前引用与全局渠道没有共同支持的模型，请核对定义版本。<button
          class="llm-button"
          @click="details('channels')"
        >
          查看渠道
        </button></template
      >
    </div>
    <template v-if="stage === 'status' && instance?.state === 'enabled'" #footer>
      <div class="detail-actions">
        <button class="llm-button" :disabled="busy" @click="anotherAccount">
          继续添加账号
        </button>
        <button class="solid-action" @click="emit('close')">完成</button>
      </div>
    </template>
  </ElDrawer>
</template>
