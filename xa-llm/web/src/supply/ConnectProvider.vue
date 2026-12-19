<script setup lang="ts">
import { computed, ref, shallowRef, inject, watch } from "vue";
import { ElDrawer } from "element-plus";
import { useRouter } from "vue-router";
import { resourceLink } from "../pages";
import { llmIdentity } from "../identity";
import { demoKey } from "../preview/key";
import {
  grants,
  useKeys,
  eligible,
  requestedAssignments,
  type KeySeed
} from "../consumption/keys";
import { presets, label, type Preset, type Start } from "./onboarding";
import { sameMapping, type Directory } from "./definitions";
import { states, type Management, type EditSupply } from "./managed";
import type { Model } from "../shared/observations";
import ServicePicker from "./ServicePicker.vue";
import RegisterService from "./RegisterService.vue";
import SupplyEditor from "./SupplyEditor.vue";
import "./connect.css";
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
  refresh: [];
  changed: [Directory];
  updated: [Management];
  issue: [KeySeed];
  file: [string];
}>();
const router = useRouter();
const demo = inject(demoKey, null);
const { busy, error, keys, choices, request, load, run } = useKeys(props.base);
const stage = ref<"pick" | "register" | "status" | "link" | "account">("pick");
const target = shallowRef<{ local?: string; definition?: string; preset?: Preset }>({});
const action = shallowRef<EditSupply>();
const channel = ref("");
const id = ref("");
const route = computed(() => props.view.apiProviders[channel.value]);
const defId = computed(() => route.value?.definitionId);
const def = computed(() =>
  defId.value ? props.directory.apiProviders[defId.value] : undefined
);
const instance = computed(() => props.view.providers[id.value]);
const name = computed(() => label(def.value?.displayName, channel.value));
const candidates = computed(() =>
  Object.keys(route.value.modelMapping).filter(
    (m) => !props.personal || (def.value && Object.hasOwn(def.value.modelMapping, m))
  )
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
    const model = seed.value.models.find(
      (m) => eligible(key, choices.value, m) === defId.value
    );
    return model ? [{ key, model }] : [];
  })
);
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
  stage.value = "pick";
  action.value = undefined;
  channel.value = "";
  target.value = {};
  id.value = "";
}
function register(opts: typeof target.value) {
  target.value = opts;
  stage.value = "register";
}
function local(key: string) {
  channel.value = key;
  const c = route.value;
  if (props.personal && !c.definitionId) {
    stage.value = "link";
    return;
  }
  if (
    props.personal &&
    c.definitionId &&
    def.value &&
    candidates.value.some((m) => !props.directory.actualModels[m]?.modelProvider)
  ) {
    register({ local: key, definition: c.definitionId });
    return;
  }
  stage.value = "account";
}
function global(id: string) {
  const installed = Object.entries(props.view.apiProviders).filter(
    ([, c]) => c.definitionId === id
  );
  if (installed.length === 1) local(installed[0][0]);
  else if (!installed.length) register({ definition: id });
  else pick();
}
if (props.start.channel) local(props.start.channel);
else if (props.start.definition) global(props.start.definition);
function saved(v: Management, key: string, kind: string) {
  emit("updated", v);
  if (kind === "channels") {
    channel.value = key;
    stage.value = "account";
    return;
  }
  id.value = key;
  action.value = undefined;
  stage.value = "status";
}
const verified = ref<boolean>();
const grantPath =
  "/consumption/grants/" + encodeURIComponent(llmIdentity.requireCurrent().userId);
const granted = ref<boolean>();
function refresh() {
  granted.value = undefined;
  void run(async () => {
    const current = grants.parse(await request(grantPath));
    await load();
    granted.value = current.channels.includes(defId.value!);
  });
}
watch(
  stage,
  () => {
    if (stage.value === "status" && props.personal && defId.value) refresh();
  },
  { flush: "post" }
);
function grant() {
  void run(async () => {
    const current = grants.parse(await request(grantPath));
    const key = defId.value!;
    if (!current.channels.includes(key)) {
      if (
        !confirm(
          [
            "为本人 " + llmIdentity.requireCurrent().userId + " 新增渠道授权？",
            "已授权：" + (current.channels.join("、") || "无"),
            "新增：" + label(def.value?.displayName, key),
            "覆盖该渠道下本人获准使用的全部模型，已有 Key 的对应分配也可能重新生效。"
          ].join("\n")
        )
      )
        return;
      grants.parse(
        await request(grantPath, {
          revision: current.revision,
          channels: [...current.channels, key]
        })
      );
    }
    await load();
    granted.value = true;
  });
}
function details(tab: "instances" | "channels") {
  void router.push(
    resourceLink(tab, props.view.hostKey, tab === "channels" ? channel.value : id.value)
  );
  emit("close");
}
</script>
<template>
  <ServicePicker
    v-if="stage === 'pick'"
    :view="view"
    :directory="directory"
    :model="start.model"
    @create="register({ preset: $event })"
    @local="local"
    @global="global"
    @file="emit('file', $event)"
    @close="emit('close')"
  />
  <RegisterService
    v-else-if="stage === 'register'"
    v-bind="target"
    :base="base"
    :view="view"
    :directory="directory"
    :model="start.model"
    :catalog="catalog"
    :personal="personal"
    @changed="emit('changed', $event)"
    @ready="(v, key) => saved(v, key, 'channels')"
    @back="pick"
    @close="emit('close')"
    @refresh="emit('refresh')"
  />
  <SupplyEditor
    v-else-if="action || (stage === 'account' && candidates.length)"
    :key="action?.action ?? 'create'"
    :base="base"
    :view="view"
    :catalog="catalog"
    :edit="action ?? { action: 'create', channel }"
    :adding="
      action
        ? undefined
        : {
            name,
            model: start.model,
            candidates,
            usage: presets.find(
              (p) => p.endpoint === route.endpoint && p.auth === route.authentication
            )?.usage
          }
    "
    :back="!action"
    :version-diff="versionDiff"
    @saved="saved"
    @previous="pick"
    @verified="verified = $event"
    @close="action ? (action = undefined) : emit('close')"
    @refresh="emit('refresh')"
  />
  <ElDrawer
    v-else
    :model-value="true"
    class="xa-detail"
    size="min(590px,100%)"
    :title="stage === 'status' ? '接入进度' : '核对渠道'"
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
        <button class="solid-action" @click="register({ local: channel })">
          登记为新全局渠道并关联
        </button>
        <button class="llm-text" @click="pick">返回服务选择</button>
      </template>
      <template v-else-if="stage === 'status' && instance">
        <section class="connect-block">
          <strong>{{ id }} · {{ states[instance.state] }}</strong>
          <span
            >✓ 已保存账号 · 共享预算 {{ instance.maxParallel }} · 已安装
            {{ instance.installedWorkers }} 条执行路由</span
          >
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
              验证上游
            </button>
            <button class="solid-action" @click="action = { action: 'enable', id }">
              启用实例
            </button>
          </div>
          <button class="llm-text" @click="details('instances')">
            查看实例与运行观察 →
          </button>
        </section>
        <h3>模型服务</h3>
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
                      ? "仅编码 · 请使用 Claude Code"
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
        <template v-if="personal && defId">
          <h3>个人消费</h3>
          <p v-if="error" role="alert" class="llm-warning">
            {{ error }} <button class="llm-text" @click="refresh">刷新核对</button>
          </p>
          <small v-else-if="busy || granted === undefined">正在核对授权…</small>
          <template v-else-if="!granted">
            <span>本人尚未获得 {{ defId }} 的渠道授权。</span
            ><button class="llm-button" @click="grant">为本人授权</button>
          </template>
          <template v-else>
            <span>✓ 本人已获渠道授权 · {{ matches.length }} 把 Key 可用于所选模型</span>
            <router-link
              v-for="{ key, model } in matches"
              :key="key.keyId"
              :to="{
                path: '/llm/guide',
                query: {
                  keyId: key.keyId,
                  model,
                  client: models.get(model)?.codingOnly ? 'claude' : undefined
                }
              }"
              >{{ key.name }} · {{ model }} → 接入指南</router-link
            >
            <button v-if="canIssue" class="solid-action" @click="emit('issue', seed)">
              为此服务创建个人 API Key
            </button>
            <small v-else>尚无可分配模型，请核对上架、厂商归属及模型授权。</small>
          </template>
        </template>
        <router-link :to="{ path: '/llm/usage' }"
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
  </ElDrawer>
</template>
