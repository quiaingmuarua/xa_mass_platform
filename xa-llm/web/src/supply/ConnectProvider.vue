<script setup lang="ts">
import { nextTick, computed, ref, shallowRef, inject } from "vue";
import { ElDrawer } from "element-plus";
import { useRouter } from "vue-router";
import { resourceLink } from "../pages";
import { useWorkspaceApi } from "../shared/api";
import { previewModeKey } from "../shared/context";
import { presets } from "./references";
import {
  modelIds,
  mappings,
  routeEntries,
  nativeName,
  type Routes
} from "../shared/protocols";
import AccountTargets from "./AccountTargets.vue";
import { inspect, label, type Start, type Pair } from "./onboarding";
import {
  compare,
  hostAddress,
  localTarget,
  modelLibrary,
  prepareAccountChannel,
  sameMapping,
  type Directory
} from "./definitions";
import {
  declared,
  accountScope,
  accountTargets,
  hostTargetIssue,
  states,
  SupplyFailure,
  type Management,
  type EditSupply
} from "./managed";
import type { Model } from "../shared/observations";
import ChannelEditor from "./ChannelEditor.vue";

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
  registered: [];
  magpie: [];
  refresh: [];
  changed: [Directory];
  updated: [Management];
}>();
const router = useRouter();
const { transport } = useWorkspaceApi();
const isPreview = inject(previewModeKey, false);

const stage = ref<"create" | "register" | "status" | "link" | "account">("account");
const firstChannel =
  !!props.start.preset || !Object.keys(props.directory.apiProviders).length;
const hostInputs = ref<Routes<string>>({});
const localProtocols = computed(() =>
  pending.value?.target
    ? routeEntries(pending.value.target)
        .filter(([, r]) => r.addressMode === "host")
        .map(([p]) => p)
    : []
);
const endpoints = computed(() =>
  Object.fromEntries(
    localProtocols.value.map((p) => [p, hostAddress(p, hostInputs.value[p])])
  )
);
const targetIssue = computed(() =>
  localProtocols.value
    .map((p) => hostTargetIssue(props.view, endpoints.value[p]))
    .find(Boolean)
);
const selected = ref("");
const installed = computed(() =>
  Object.entries(props.view.apiProviders).filter(
    ([, c]) => c.definitionId === selected.value
  )
);
const resume = shallowRef<{ channel?: string; definition?: string }>();
const accounts = new Map<string, AccountDraft>();
const action = shallowRef<EditSupply>();
const channel = ref("");
const id = ref("");
// A not-yet-installed channel has a provisional local ID, never an implicit Host write.
const localIds = new Map<string, string>();
const pending = shallowRef<{
  target: Management["apiProviders"][string];
  revision: number;
  hostRevision: number;
}>();
const route = computed(() => {
  if (pending.value) {
    const definition = props.directory.apiProviders[selected.value];
    return definition
      ? localTarget(selected.value, definition, endpoints.value)
      : pending.value.target;
  }
  return props.view.apiProviders[channel.value];
});
const binding = ref<{
  definition: string;
  revision: number;
  hostRevision: number;
  rows: Pair[];
}>();
const defId = computed(() => binding.value?.definition ?? route.value?.definitionId);
const def = computed(() =>
  defId.value ? props.directory.apiProviders[defId.value] : undefined
);
const instance = computed(() => props.view.providers[id.value]);
const name = computed(() => def.value?.displayName || channel.value);
const candidates = computed(() => {
  const current = route.value;
  if (!current) return [];
  if (!props.personal) return modelIds(current);
  const permitted = mappings(def.value);
  return [
    ...new Set(
      mappings(current)
        .filter((row) =>
          permitted.some(
            (m) =>
              m.id === row.id &&
              row.protocol === m.protocol &&
              m.upstream === row.upstream
          )
        )
        .map((m) => m.id)
    )
  ];
});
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
  !props.personal || binding.value
    ? candidates.value
    : candidates.value.filter((m) => !!props.directory.actualModels[m]?.modelProvider)
);
const versionDiff = computed(
  () => !!def.value && route.value.definitionRevision !== def.value.definitionRevision
);
const models = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
const linkOptions = computed(() =>
  Object.entries(props.directory.apiProviders).filter(
    ([, d]) =>
      !route.value.protocols &&
      !d.protocols &&
      d.endpoint === route.value.endpoint &&
      d.authentication === route.value.authentication &&
      sameMapping(d.modelMapping, route.value.modelMapping)
  )
);
function pick() {
  hostInputs.value = {};
  stage.value = "account";
  pending.value = undefined;
  action.value = undefined;
  channel.value = "";
  binding.value = undefined;
  selected.value = "";
  id.value = "";
}
// Only missing maker assignments or an explicit link need this review.
function register(definition: string) {
  selected.value = definition;
  const def = props.directory.apiProviders[definition];
  const rows = Object.entries(route.value.modelMapping)
    .filter(([actual]) => Object.hasOwn(def.modelMapping, actual))
    .map(([actual, upstream]) => ({
      actual,
      upstream,
      maker:
        props.directory.actualModels[actual]?.modelProvider ||
        models.value.get(actual)?.modelProvider ||
        "",
      makerName: ""
    }));
  binding.value = {
    definition,
    revision: props.directory.revision,
    hostRevision: props.view.revision,
    rows
  };
  stage.value = "register";
}
const registration = computed(
  () =>
    binding.value &&
    inspect(binding.value.rows, props.directory, props.catalog, props.personal)
);
const bindingProblem = computed(() => {
  const b = binding.value;
  if (!b) return "";
  if (
    !def.value ||
    b.revision !== props.directory.revision ||
    b.hostRevision !== props.view.revision
  )
    return "配置已更新，请刷新后重新选择。";
  const prior = props.view.apiProviders[channel.value];
  if (prior && !prior.definitionId) {
    const { issues, instances } = compare(
      declared(props.view),
      channel.value,
      b.definition,
      def.value,
      props.view
    );
    if (issues.length) return issues[0];
    if (
      instances.some(([id]) => {
        const p = props.view.providers[id];
        return (
          p.state !== "disabled" ||
          p.enabled ||
          p.verifying ||
          p.activeExecutions ||
          p.installedWorkers
        );
      })
    )
      return "请先停用相关实例，等待排空和验证结束。";
  }
  return registration.value?.problems[0] ?? "";
});
const completed = ref<string[]>([]);
const setup = computed(() => {
  const task = binding.value ?? pending.value;
  if (!task) return;
  const host = props.view,
    localId = channel.value,
    key = defId.value!,
    definition = def.value;
  const target = route.value;
  const prior = host.apiProviders[localId],
    plan = registration.value;
  return {
    target,
    issue: targetIssue.value,
    configure: !!binding.value,
    dirty: !!binding.value,
    async prepare(signal: AbortSignal) {
      if (
        !definition ||
        task.revision !== props.directory.revision ||
        task.hostRevision !== props.view.revision ||
        bindingProblem.value ||
        (pending.value && prior)
      )
        throw new SupplyFailure("revision_conflict");
      if (plan) {
        const before = props.directory;
        const next = await modelLibrary(props.base, signal, transport).register(
          before,
          plan.makers,
          plan.models.values(),
          definition.protocol === "seedance"
        );
        if (next !== before) {
          completed.value.push("已登记 " + plan.models.size + " 个型号");
          emit("changed", next);
        }
      }
      if (signal.aborted) throw new SupplyFailure("expired");
      if (prior?.definitionId) return host;
      return prepareAccountChannel(
        props.base,
        signal,
        transport,
        host,
        localId,
        key,
        definition,
        prior,
        endpoints.value
      );
    }
  };
});
function local(key: string) {
  pending.value = undefined;
  binding.value = undefined;
  channel.value = key;
  const c = route.value;
  selected.value = c.definitionId ?? "";
  if ((props.personal || props.view.requireQualifiedChannels) && !c.definitionId) {
    stage.value = "link";
    return;
  }
  stage.value = "account";
}
function global(id: string, fresh = false) {
  const definition = props.directory.apiProviders[id];
  if (!definition) return pick();
  pick();
  selected.value = id;
  if (!fresh && installed.value.length === 1) return local(installed.value[0][0]);
  if (
    (!fresh && installed.value.length) ||
    (definition.addressMode === "fixed" && !definition.endpoint)
  )
    return;
  const localId = localIds.get(id) ?? crypto.randomUUID();
  localIds.set(id, localId);
  channel.value = localId;
  pending.value = {
    target: localTarget(id, definition, {}),
    revision: props.directory.revision,
    hostRevision: props.view.revision
  };
}
const extendId = ref("");
function selectChannel(id?: string) {
  if (id === undefined) return pick();
  if (id) return global(id);
  resume.value = {
    channel: pending.value ? undefined : channel.value,
    definition: selected.value
  };
  stage.value = "create";
}
function cancelCreation() {
  extendId.value = "";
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
  if (extendId.value) return cancelCreation();
  resume.value = undefined;
  global(id);
  inherit(subset);
  if (subset.some((m) => !models.value.has(m))) emit("registered");
}
function inherit(subset: string[]) {
  if (channel.value)
    accounts.set(channel.value, {
      id: "",
      count: 1,
      usage: service.value?.usage ?? "",
      models: subset.filter((m) => offered.value.includes(m))
    });
}
if (props.start.channel) {
  local(props.start.channel);
  const old = props.start.predecessor && props.view.providers[props.start.predecessor];
  if (old)
    accounts.set(channel.value, {
      id: "",
      count: old.maxParallel,
      usage: old.usageType ?? "",
      modelsByProtocol: old.modelsByProtocol,
      models: [...old.models]
    });
} else if (props.start.definition) {
  global(props.start.definition);
  if (props.start.models && pending.value) inherit(props.start.models);
} else if (firstChannel) stage.value = "create";
async function prepared(v: Management, draft: AccountDraft) {
  const localId = channel.value;
  accounts.set(localId, draft);
  emit("updated", v);
  await nextTick();
  local(localId);
}
function saved(v: Management, key: string) {
  emit("updated", v);
  pending.value = undefined;
  binding.value = undefined;
  id.value = key;
  action.value = undefined;
  stage.value = "status";
}
const verified = ref<Record<string, string>>({});
function anotherAccount() {
  const previous = instance.value;
  if (previous)
    accounts.set(channel.value, {
      id: "",
      modelsByProtocol: previous.modelsByProtocol,
      models: [...previous.models],
      count: previous.maxParallel,
      usage: previous.usageType ?? ""
    });
  else accounts.delete(channel.value);
  verified.value = {};
  id.value = "";
  local(channel.value);
}
function details(tab: "instances" | "channels") {
  void router.push(
    resourceLink(tab, props.view.hostKey, tab === "channels" ? channel.value : id.value)
  );
  emit("close");
}
</script>
<template>
  <ChannelEditor
    v-if="stage === 'create'"
    :definition="extendId || undefined"
    :initial-preset="start.preset"
    :base="base"
    :directory="directory"
    :model="start.model"
    :catalog="catalog"
    :personal="personal"
    @changed="emit('changed', $event)"
    @saved="created"
    @close="cancelCreation"
    @magpie="emit('magpie')"
  />
  <SupplyEditor
    v-else-if="action || stage === 'account'"
    :key="action?.action ?? (setup ? 'setup' : 'create')"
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
            setup,
            planned: binding
              ? Object.fromEntries(binding.rows.map((m) => [m.actual, m]))
              : undefined
          }
    "
    :back="!action"
    guided
    :version-diff="versionDiff"
    @extend="
      (draft) => {
        accounts.set(channel, draft);
        extendId = selected;
        selectChannel('');
      }
    "
    @saved="saved"
    @previous="
      (draft, selection) => {
        accounts.set(channel, draft);
        if (binding && selection === undefined) stage = 'register';
        else selectChannel(selection);
      }
    "
    @prepared="prepared"
    @verified="(pair, result) => (verified[pair] = result)"
    @close="action ? (action = undefined) : emit('close')"
    @refresh="emit('refresh')"
  >
    <template v-if="!action" #selection>
      <label v-for="p in localProtocols" :key="p">
        {{ nativeName(p) }} 服务地址 · {{ view.hostKey }}
        <input
          v-model.trim="hostInputs[p]"
          :aria-label="
            localProtocols.length === 1 ? '服务地址' : nativeName(p) + ' 服务地址'
          "
          autocomplete="off"
          maxlength="2048"
          :placeholder="
            p === 'openai_responses'
              ? 'http://127.0.0.1:8080/v1/responses'
              : 'http://127.0.0.1:8080/v1/messages'
          "
        />
        <small>由执行 Host 访问。容器里的 localhost 指向容器自身。</small>
      </label>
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
            {{ key }} · v{{ c.definitionRevision }} · {{ modelIds(c).length }} 个模型
          </option>
        </select>
      </label>
      <div v-if="!binding && missing.length" class="connect-block">
        <small>{{ missing.join("、") }} 尚未登记厂商，暂不可选。</small>
        <button class="llm-text" type="button" @click="register(selected)">
          补齐模型厂商
        </button>
      </div>
      <small v-if="channel && !candidates.length" class="llm-warning"
        >当前 Host 与全局渠道没有共同支持的模型，请核对采用版本。</small
      >
    </template>
    <template v-if="!action" #setup>
      <small v-if="start.predecessor"
        >替代 {{ start.predecessor }} ·
        请单独准备凭据。若共用同一订阅，请勿重叠启用。</small
      >
      <button
        v-if="
          view.requireQualifiedChannels &&
          selected &&
          !pending &&
          (versionDiff ||
            !channel ||
            (def && routeEntries(def).some(([, r]) => r.addressMode === 'host')))
        "
        type="button"
        class="llm-text"
        @click="global(selected, true)"
      >
        为新账号使用最新定义 · 新建本机配置
      </button>
      <small v-if="pending">在 {{ view.hostKey }} 采用此渠道后，再填写账号凭据。</small>
      <small v-else-if="binding && !route.definitionId"
        >确认后将关联 {{ name }}。</small
      >
      <small v-if="registration?.models.size" class="llm-warning"
        >确认后将补齐
        {{ registration.models.size }} 个模型的厂商归属。归属会锁定，已有个人 Key
        的适用范围可能变化。</small
      >
      <small v-for="step in completed" :key="step">已完成 · {{ step }}</small>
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
        {{ isPreview ? "本地模拟 · " : "" }}{{ view.hostKey }} / {{ name }}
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
          @click="register(k)"
        >
          核对并关联 {{ label(d.displayName, k) }}
        </button>
        <button class="llm-button" @click="selectChannel('')">添加 API 渠道</button>
        <button class="llm-text" @click="pick">返回渠道选择</button>
      </template>
      <template v-else-if="stage === 'register' && binding">
        <b>{{ name }}</b
        ><code>{{ route.endpoint }}</code>
        <p>核对渠道映射。保存账号时才会写入以下配置，已采用的版本保持不变。</p>
        <datalist id="bind-makers">
          <option
            v-for="(info, maker) in directory.modelProviders"
            :key="maker"
            :value="maker"
          >
            {{ info.displayName }}
          </option>
        </datalist>
        <div v-for="row in binding.rows" :key="row.actual" class="connect-block">
          <span>{{ row.actual }} → {{ row.upstream }}</span>
          <small v-if="directory.actualModels[row.actual]?.modelProvider">{{
            row.maker
          }}</small>
          <template v-else>
            <label
              >所属厂商<input
                v-model.trim="row.maker"
                list="bind-makers"
                maxlength="64"
                required
            /></label>
            <label v-if="row.maker && !directory.modelProviders[row.maker]"
              >厂商显示名（可选）<input
                v-model.trim="row.makerName"
                :placeholder="row.maker"
                maxlength="128"
            /></label>
          </template>
        </div>
        <p v-if="bindingProblem" role="alert">{{ bindingProblem }}</p>
        <div class="detail-actions">
          <button class="llm-text" @click="pick">返回渠道选择</button>
          <button
            class="solid-action"
            :disabled="!!bindingProblem"
            @click="stage = 'account'"
          >
            继续添加账号
          </button>
        </div>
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
            <AccountTargets
              :targets="accountTargets(route, accountScope(route, instance))"
            />
            <small>安装路由无法证明当前空闲或真实请求已成功。</small>
          </details>
          <small v-for="(result, pair) in verified" :key="pair"
            >{{ pair }} · {{ result }}</small
          >
          <div v-if="instance.state === 'disabled'" class="connect-row">
            <button
              v-if="instance.models.some((m) => directory.actualModels[m])"
              class="llm-button"
              @click="action = { action: 'verify', id }"
            >
              {{
                instance.video ? "检查视频连接（只读）" : "验证上游（可选，可能计费）"
              }}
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
        <p v-else-if="!instance.models.some((m) => directory.actualModels[m])">
          账号已保存，请刷新模型库和渠道映射。
        </p>
        <p v-else-if="!instance.models.some((m) => models.get(m)?.allowed)">
          账号已保存。要用个人 Key 调用这些模型，请核对 用户组的渠道授权。
        </p>

        <details :open="instance.state !== 'enabled'">
          <summary>模型与使用条件</summary>
          <div v-for="m in instance.models" :key="m" class="connect-row">
            <b>{{ m }}</b
            ><small
              >{{
                !directory.actualModels[m]
                  ? "请刷新目录并核对渠道映射"
                  : !models.get(m)?.allowed
                    ? "本人未获准，联系管理员"
                    : instance.video
                      ? "视频 · Seedance Native"
                      : !directory.actualModels[m]?.modelProvider && personal
                        ? "请在实际模型中补齐厂商"
                        : "已登记"
              }}{{
                def && !modelIds(def).includes(m) ? " · 最新渠道已不支持" : ""
              }}</small
            >
          </div>
          <small v-if="!instance.models.some((m) => models.get(m)?.allowed)"
            >没有本人可验证的已授权模型。</small
          >
        </details>
        <slot
          v-if="personal && defId && instance.state === 'enabled'"
          name="access"
          :service="{
            channel: defId,
            models: instance.models,
            modelsByProtocol: accountScope(route, instance)
          }"
        />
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
    <template
      v-if="
        stage === 'status' &&
        instance &&
        ['disabled', 'enabled'].includes(instance.state)
      "
      #footer
    >
      <div class="detail-actions">
        <button class="llm-button" @click="anotherAccount">继续添加账号</button>
        <button class="solid-action" @click="emit('close')">完成</button>
      </div>
    </template>
  </ElDrawer>
</template>
